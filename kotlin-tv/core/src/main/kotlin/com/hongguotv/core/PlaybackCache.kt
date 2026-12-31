// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Small range cache for decrypted playback bytes.
 *
 * Each response is kept as an immutable range file, indexed in memory so
 * contiguous-prefix checks and range planning never scan the directory or wait
 * behind 512 KB flash disk writes.
 */
class PlaybackCache internal constructor(
    directory: File,
    initialMaxBytes: Long = DEFAULT_MAX_BYTES,
    private val writeExecutor: ExecutorService,
    private val readSliceFile: (File, Long, ByteArray, Int, Int, Long) -> Boolean = ::defaultReadSliceFile,
) : Closeable {
    constructor(directory: File, initialMaxBytes: Long = DEFAULT_MAX_BYTES) :
        this(directory, initialMaxBytes, defaultWriteExecutor(), ::defaultReadSliceFile)

    companion object {
        const val DEFAULT_MAX_BYTES = 256L * 1024 * 1024
        const val MAX_CONFIGURED_BYTES = 2L * 1024 * 1024 * 1024
        private const val MAX_PENDING_BYTES = 8L * 1024 * 1024
        private val tempCounter = AtomicLong()

        fun megabytes(value: Long): Long = value / (1024 * 1024)

        private fun defaultWriteExecutor(): ExecutorService =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "hongguotv-cache-writer").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }

        private fun defaultReadSliceFile(
            file: File,
            fileOffset: Long,
            dest: ByteArray,
            destOffset: Int,
            byteCount: Int,
            expectedSize: Long,
        ): Boolean = runCatching {
            if (file.length() < expectedSize) return@runCatching false
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(fileOffset)
                raf.readFully(dest, destOffset, byteCount)
            }
            true
        }.getOrDefault(false)
    }

    data class Stats(val files: Int, val bytes: Long, val maxBytes: Long)

    private data class SegmentEntry(
        val name: String,
        val hash: String,
        val start: Long,
        val end: Long,
        val sizeBytes: Long,
        val file: File,
    )

    private data class PendingSegment(
        val name: String,
        val hash: String,
        val start: Long,
        val end: Long,
        val bytes: ByteArray,
        val expectedGen: Long,
    )

    private data class ReadSlice(
        val entry: SegmentEntry?,
        val pendingBytes: ByteArray?,
        val fileOffset: Long,
        val outputOffset: Int,
        val byteCount: Int,
    )

    private val root = directory
    private val lock = Any()
    @Volatile private var closed = false
    @Volatile private var limit = initialMaxBytes.coerceIn(0, MAX_CONFIGURED_BYTES)
    private val byName = LinkedHashMap<String, SegmentEntry>(64, 0.75f, true)
    private val byHash = HashMap<String, MutableList<SegmentEntry>>()
    private val pendingByName = LinkedHashMap<String, PendingSegment>()
    private val pendingByHash = HashMap<String, MutableList<PendingSegment>>()
    private var pendingBytes = 0L
    private var totalBytes = 0L
    private var generation = 0L
    private var seeded = false
    private var drainScheduled = false
    private val hashCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 64
    }

    init {
        root.mkdirs()
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            generation++
            clearPendingLocked()
        }
        writeExecutor.shutdownNow()
    }

    private fun ensureSeededLocked(): List<File> {
        if (seeded) return emptyList()
        seeded = true
        root.mkdirs()
        seedIndexLocked()
        return collectEvictionsLocked()
    }

    fun maxBytes(): Long = limit

    fun setMaxBytes(value: Long) {
        val evicted: List<File>
        synchronized(lock) {
            val initEvicted = ensureSeededLocked()
            limit = value.coerceIn(0, MAX_CONFIGURED_BYTES)
            if (limit == 0L) {
                generation++
                clearPendingLocked()
            } else if (pendingByName.isNotEmpty()) {
                val oversized = pendingByName.values.filter { it.bytes.size.toLong() > limit }.map { it.name }
                for (name in oversized) removePendingLocked(name)
            }
            evicted = initEvicted + collectEvictionsLocked()
        }
        evicted.forEach { it.delete() }
    }

    fun read(key: String, start: Long, length: Int): ByteArray? =
        readRange(key, start, length, allowPartial = false)

    /**
     * Reads the longest contiguous cached prefix starting at [start] up to [maxLength] bytes,
     * returning null if byte [start] itself is not cached or cannot be read.
     */
    fun readPrefix(key: String, start: Long, maxLength: Int): ByteArray? =
        readRange(key, start, maxLength, allowPartial = true)

    /**
     * Zero-allocation variant of [readPrefix]: reads up to [maxLength] contiguous cached bytes
     * directly into [target] starting at [targetOffset]. Returns `0` on cache miss.
     */
    fun readPrefixInto(
        key: String,
        start: Long,
        target: ByteArray,
        targetOffset: Int,
        maxLength: Int,
    ): Int {
        require(start >= 0 && targetOffset >= 0 && maxLength >= 0 && targetOffset <= target.size - maxLength)
        if (maxLength == 0) return 0
        val planned = planRange(key, start, maxLength, allowPartial = true) ?: return 0
        val (plan, plannedLength) = planned
        for (i in plan.indices) {
            val slice = plan[i]
            val dstOff = targetOffset + slice.outputOffset
            val mem = slice.pendingBytes
            if (mem != null) {
                val srcOffset = slice.fileOffset.toInt()
                mem.copyInto(target, dstOff, srcOffset, srcOffset + slice.byteCount)
                continue
            }
            val entry = slice.entry ?: return slice.outputOffset
            val ok = readSliceFile(
                entry.file,
                slice.fileOffset,
                target,
                dstOff,
                slice.byteCount,
                entry.end - entry.start,
            )
            if (!ok) {
                synchronized(lock) { removeEntryLocked(entry.name, expected = entry) }
                return slice.outputOffset
            }
        }
        return plannedLength
    }

    private fun planRange(
        key: String,
        start: Long,
        length: Int,
        allowPartial: Boolean,
    ): Pair<ArrayList<ReadSlice>, Int>? {
        require(start >= 0 && length > 0)
        if (!allowPartial && start > Long.MAX_VALUE - length) return null
        val requestedEnd = if (start > Long.MAX_VALUE - length) Long.MAX_VALUE else start + length
        val hash = keyHash(key)
        val plan = ArrayList<ReadSlice>(4)
        var plannedLength = 0

        var initEvicted: List<File> = emptyList()
        try {
            synchronized(lock) {
                initEvicted = ensureSeededLocked()
                val pending = pendingByHash[hash]
                val segments = byHash[hash]
                if (pending.isNullOrEmpty() && segments.isNullOrEmpty()) return null
                var cursor = start
                var outputOffset = 0
                while (cursor < requestedEnd) {
                    var bestPending: PendingSegment? = null
                    if (pending != null) {
                        for (i in pending.indices) {
                            val candidate = pending[i]
                            if (candidate.start <= cursor && candidate.end > cursor) {
                                if (bestPending == null || candidate.end > bestPending.end) bestPending = candidate
                            }
                        }
                    }
                    var bestDisk: SegmentEntry? = null
                    if (segments != null) {
                        for (i in segments.indices) {
                            val candidate = segments[i]
                            if (candidate.start <= cursor && candidate.end > cursor) {
                                if (bestDisk == null || candidate.end > bestDisk.end) bestDisk = candidate
                            }
                        }
                    }
                    if (bestPending != null && (bestDisk == null || bestPending.end >= bestDisk.end)) {
                        val chunk = minOf(requestedEnd, bestPending.end) - cursor
                        if (chunk <= 0 || chunk > Int.MAX_VALUE) {
                            if (allowPartial && outputOffset > 0) break else return null
                        }
                        plan += ReadSlice(
                            entry = null,
                            pendingBytes = bestPending.bytes,
                            fileOffset = cursor - bestPending.start,
                            outputOffset = outputOffset,
                            byteCount = chunk.toInt(),
                        )
                        cursor += chunk
                        outputOffset += chunk.toInt()
                    } else {
                        val chosen = bestDisk
                        if (chosen == null) {
                            if (allowPartial && outputOffset > 0) break else return null
                        }
                        val chunk = minOf(requestedEnd, chosen.end) - cursor
                        if (chunk <= 0 || chunk > Int.MAX_VALUE || chosen.end - chosen.start > chosen.sizeBytes) {
                            if (allowPartial && outputOffset > 0) break else return null
                        }
                        plan += ReadSlice(
                            entry = chosen,
                            pendingBytes = null,
                            fileOffset = cursor - chosen.start,
                            outputOffset = outputOffset,
                            byteCount = chunk.toInt(),
                        )
                        cursor += chunk
                        outputOffset += chunk.toInt()
                    }
                }
                if (outputOffset <= 0) return null
                plannedLength = outputOffset
                for (i in plan.indices) {
                    plan[i].entry?.let { byName[it.name] }
                }
            }
        } finally {
            initEvicted.forEach { it.delete() }
        }
        return plan to plannedLength
    }

    private fun readRange(key: String, start: Long, length: Int, allowPartial: Boolean): ByteArray? {
        val (plan, plannedLength) = planRange(key, start, length, allowPartial) ?: return null
        val result = ByteArray(plannedLength)
        for (i in plan.indices) {
            val slice = plan[i]
            val mem = slice.pendingBytes
            if (mem != null) {
                val srcOffset = slice.fileOffset.toInt()
                mem.copyInto(result, slice.outputOffset, srcOffset, srcOffset + slice.byteCount)
                continue
            }
            val entry = slice.entry ?: return null
            val ok = readSliceFile(
                entry.file,
                slice.fileOffset,
                result,
                slice.outputOffset,
                slice.byteCount,
                entry.end - entry.start,
            )
            if (!ok) {
                // Drop stale index entry if external storage cleanup removed or truncated the file.
                synchronized(lock) { removeEntryLocked(entry.name, expected = entry) }
                return if (allowPartial && slice.outputOffset > 0) result.copyOf(slice.outputOffset) else null
            }
        }
        return result
    }

    /**
     * Non-blocking cache write for the playback read path: stages bytes in an in-memory hot buffer
     * (immediately readable via [read] and [contiguousEnd]) and persists to flash asynchronously.
     */
    fun writeAsync(key: String, start: Long, bytes: ByteArray) {
        if (closed || bytes.isEmpty() || start < 0 || start > Long.MAX_VALUE - bytes.size) return
        val maxAllowed = limit
        if (maxAllowed <= 0L || bytes.size.toLong() > maxAllowed || bytes.size > MAX_PENDING_BYTES) return
        val hash = keyHash(key)
        val targetName = "$hash-$start-${bytes.size}.seg"
        var shouldSchedule = false
        synchronized(lock) {
            if (closed || limit <= 0L || bytes.size.toLong() > limit) return
            removePendingLocked(targetName)
            while (pendingBytes + bytes.size > MAX_PENDING_BYTES && pendingByName.isNotEmpty()) {
                val oldestKey = pendingByName.keys.first()
                removePendingLocked(oldestKey)
            }
            val pending = PendingSegment(
                name = targetName,
                hash = hash,
                start = start,
                end = start + bytes.size,
                bytes = bytes,
                expectedGen = generation,
            )
            pendingByName[targetName] = pending
            pendingByHash.getOrPut(hash) { ArrayList(4) }.add(pending)
            pendingBytes += bytes.size
            if (!drainScheduled) {
                drainScheduled = true
                shouldSchedule = true
            }
        }
        if (shouldSchedule) {
            runCatching {
                writeExecutor.execute(::drainPending)
            }.onFailure {
                synchronized(lock) {
                    drainScheduled = false
                }
            }
        }
    }

    private fun drainPending() {
        var finished = false
        try {
            while (true) {
                val next = synchronized(lock) {
                    if (closed || pendingByName.isEmpty()) {
                        drainScheduled = false
                        finished = true
                        return
                    }
                    pendingByName.values.first()
                }
                persistSegment(next.hash, next.start, next.bytes, next.expectedGen, next)
            }
        } finally {
            if (!finished) {
                synchronized(lock) {
                    drainScheduled = false
                }
            }
        }
    }

    fun write(key: String, start: Long, bytes: ByteArray) {
        if (closed || bytes.isEmpty() || start < 0 || start > Long.MAX_VALUE - bytes.size) return
        val maxAllowed = limit
        if (maxAllowed <= 0L || bytes.size.toLong() > maxAllowed) return
        val hash = keyHash(key)
        val expectedGen = synchronized(lock) {
            if (closed || limit <= 0L || bytes.size.toLong() > limit) return
            generation
        }
        persistSegment(hash, start, bytes, expectedGen, staged = null)
    }

    private fun persistSegment(
        hash: String,
        start: Long,
        bytes: ByteArray,
        expectedGen: Long,
        staged: PendingSegment?,
    ) {
        var initEvicted: List<File> = emptyList()
        val active = synchronized(lock) {
            if (closed || limit <= 0L || bytes.size.toLong() > limit || generation != expectedGen) return@synchronized false
            initEvicted = ensureSeededLocked()
            true
        }
        initEvicted.forEach { it.delete() }
        val targetName = "$hash-$start-${bytes.size}.seg"
        if (!active) {
            if (staged != null) synchronized(lock) { if (pendingByName[targetName] === staged) removePendingLocked(targetName) }
            return
        }

        if (!root.exists()) root.mkdirs()
        val target = File(root, targetName)
        val temp = File(root, ".$targetName.${Thread.currentThread().id}.${tempCounter.incrementAndGet()}.tmp")
        val written = runCatching {
            temp.outputStream().use { it.write(bytes) }
            true
        }.getOrDefault(false)
        if (!written) {
            temp.delete()
            if (staged != null) synchronized(lock) { if (pendingByName[targetName] === staged) removePendingLocked(targetName) }
            return
        }

        var evicted: List<File> = emptyList()
        var discardTemp = false
        synchronized(lock) {
            val stillStaged = staged == null || pendingByName[targetName] === staged
            if (staged != null && pendingByName[targetName] === staged) {
                removePendingLocked(targetName)
            }
            if (closed || limit <= 0L || bytes.size.toLong() > limit || generation != expectedGen || !stillStaged) {
                discardTemp = true
            } else {
                val published = runCatching {
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                    true
                }.getOrDefault(false)
                if (!published) {
                    discardTemp = true
                } else {
                    removeEntryLocked(targetName)
                    val entry = SegmentEntry(
                        name = targetName,
                        hash = hash,
                        start = start,
                        end = start + bytes.size,
                        sizeBytes = bytes.size.toLong(),
                        file = target,
                    )
                    byName[targetName] = entry
                    byHash.getOrPut(hash) { ArrayList(8) }.add(entry)
                    totalBytes += entry.sizeBytes
                    evicted = collectEvictionsLocked()
                }
            }
        }
        if (discardTemp) temp.delete()
        evicted.forEach { it.delete() }
    }

    /** Largest contiguous cached prefix from byte zero for a stream key (pure in-memory lookup). */
    fun contiguousEnd(key: String): Long {
        val hash = keyHash(key)
        var initEvicted: List<File> = emptyList()
        val result = synchronized(lock) {
            initEvicted = ensureSeededLocked()
            val pending = pendingByHash[hash]
            val segments = byHash[hash]
            if (pending.isNullOrEmpty() && segments.isNullOrEmpty()) return@synchronized 0L
            val intervals = ArrayList<Pair<Long, Long>>((pending?.size ?: 0) + (segments?.size ?: 0))
            pending?.forEach { intervals += it.start to it.end }
            segments?.forEach { intervals += it.start to it.end }
            intervals.sortWith(compareBy<Pair<Long, Long>> { it.first }.thenByDescending { it.second })
            var cursor = 0L
            for (i in intervals.indices) {
                val (s, e) = intervals[i]
                if (s > cursor) return@synchronized cursor
                if (e > cursor) cursor = e
            }
            cursor
        }
        initEvicted.forEach { it.delete() }
        return result
    }

    fun stats(): Stats {
        var initEvicted: List<File> = emptyList()
        val s = synchronized(lock) {
            initEvicted = ensureSeededLocked()
            Stats(byName.size, totalBytes, limit)
        }
        initEvicted.forEach { it.delete() }
        return s
    }

    fun clear() {
        synchronized(lock) {
            seeded = true
            generation++
            clearPendingLocked()
            byName.clear()
            byHash.clear()
            totalBytes = 0L
            if (root.exists()) root.deleteRecursively()
            root.mkdirs()
        }
    }

    private fun removePendingLocked(name: String) {
        val old = pendingByName.remove(name) ?: return
        pendingBytes = (pendingBytes - old.bytes.size).coerceAtLeast(0L)
        val bucket = pendingByHash[old.hash]
        if (bucket != null) {
            bucket.remove(old)
            if (bucket.isEmpty()) pendingByHash.remove(old.hash)
        }
    }

    private fun clearPendingLocked() {
        pendingByName.clear()
        pendingByHash.clear()
        pendingBytes = 0L
    }

    private class LoadedSegment(val mtime: Long, val entry: SegmentEntry)

    private fun parseNonNegLong(value: String, start: Int, end: Int): Long {
        if (start >= end || end - start > 19) return -1L
        var acc = 0L
        for (i in start until end) {
            val d = value[i] - '0'
            if (d !in 0..9) return -1L
            if (acc > (Long.MAX_VALUE - d) / 10L) return -1L
            acc = acc * 10L + d
        }
        return acc
    }

    private fun seedIndexLocked() {
        byName.clear()
        byHash.clear()
        totalBytes = 0L
        val names = root.list() ?: return
        val loaded = ArrayList<LoadedSegment>(names.size)
        var lastHash = ""
        for (i in names.indices) {
            val name = names[i]
            if (name.endsWith(".tmp")) {
                File(root, name).delete()
                continue
            }
            // Format: "<64-hex-hash>-<start>-<length>.seg" — parse before any filesystem stat().
            if (name.length <= 70 || !name.endsWith(".seg") || name[64] != '-') continue
            val dash2 = name.indexOf('-', 65)
            val stemEnd = name.length - 4
            if (dash2 <= 65 || dash2 + 1 >= stemEnd) continue
            val start = parseNonNegLong(name, 65, dash2)
            val length = parseNonNegLong(name, dash2 + 1, stemEnd)
            if (start < 0L || length <= 0L || start > Long.MAX_VALUE - length) continue

            val file = File(root, name)
            val attrs = try {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            } catch (_: Exception) {
                continue
            }
            if (!attrs.isRegularFile) continue
            val actualBytes = attrs.size()
            if (actualBytes < length) {
                file.delete()
                continue
            }
            val mtime = attrs.lastModifiedTime().toMillis()
            val hash = if (lastHash.length == 64 && name.regionMatches(0, lastHash, 0, 64)) {
                lastHash
            } else {
                name.substring(0, 64).also { lastHash = it }
            }
            loaded += LoadedSegment(
                mtime = mtime,
                entry = SegmentEntry(
                    name = name,
                    hash = hash,
                    start = start,
                    end = start + length,
                    sizeBytes = actualBytes,
                    file = file,
                ),
            )
        }
        loaded.sortWith { a, b ->
            val cmp = a.mtime.compareTo(b.mtime)
            if (cmp != 0) cmp else a.entry.name.compareTo(b.entry.name)
        }
        for (i in loaded.indices) {
            val entry = loaded[i].entry
            byName[entry.name] = entry
            byHash.getOrPut(entry.hash) { ArrayList(8) }.add(entry)
            totalBytes += entry.sizeBytes
        }
    }

    private fun removeEntryLocked(name: String, expected: SegmentEntry? = null): SegmentEntry? {
        val current = byName[name] ?: return null
        if (expected != null && current !== expected) return null
        byName.remove(name)
        totalBytes = (totalBytes - current.sizeBytes).coerceAtLeast(0L)
        val bucket = byHash[current.hash]
        if (bucket != null) {
            bucket.remove(current)
            if (bucket.isEmpty()) byHash.remove(current.hash)
        }
        return current
    }

    private fun collectEvictionsLocked(): List<File> {
        if (totalBytes <= limit || byName.isEmpty()) return emptyList()
        val evicted = ArrayList<File>()
        val iter = byName.values.iterator()
        while (totalBytes > limit && iter.hasNext()) {
            val entry = iter.next()
            iter.remove()
            totalBytes = (totalBytes - entry.sizeBytes).coerceAtLeast(0L)
            val bucket = byHash[entry.hash]
            if (bucket != null) {
                bucket.remove(entry)
                if (bucket.isEmpty()) byHash.remove(entry.hash)
            }
            evicted += entry.file
        }
        return evicted
    }

    private fun keyHash(value: String): String = synchronized(hashCache) {
        hashCache[value] ?: digest("SHA-256", value.toByteArray(Charsets.UTF_8)).hex().also { hashCache[value] = it }
    }
}
