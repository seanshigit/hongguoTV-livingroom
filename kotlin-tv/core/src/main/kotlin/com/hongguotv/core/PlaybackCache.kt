// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Small range cache for decrypted playback bytes.
 *
 * Each response is kept as an immutable range file, indexed in memory so
 * contiguous-prefix checks and range planning never scan the directory or wait
 * behind 512 KB flash disk writes.
 */
class PlaybackCache(directory: File, initialMaxBytes: Long = DEFAULT_MAX_BYTES) {
    companion object {
        const val DEFAULT_MAX_BYTES = 256L * 1024 * 1024
        const val MAX_CONFIGURED_BYTES = 2L * 1024 * 1024 * 1024
        private const val MAX_PENDING_BYTES = 8L * 1024 * 1024
        private val tempCounter = AtomicLong()

        fun megabytes(value: Long): Long = value / (1024 * 1024)
    }

    data class Stats(val files: Int, val bytes: Long, val maxBytes: Long)

    private data class SegmentEntry(
        val name: String,
        val hash: String,
        val start: Long,
        val end: Long,
        val sizeBytes: Long,
        val file: File,
        var accessOrder: Long,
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
    @Volatile private var limit = initialMaxBytes.coerceIn(0, MAX_CONFIGURED_BYTES)
    private val byName = HashMap<String, SegmentEntry>()
    private val byHash = HashMap<String, MutableList<SegmentEntry>>()
    private val pendingByName = LinkedHashMap<String, PendingSegment>()
    private val pendingByHash = HashMap<String, MutableList<PendingSegment>>()
    private var pendingBytes = 0L
    private var totalBytes = 0L
    private var accessClock = 0L
    private var generation = 0L
    private var seeded = false
    private val hashCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 64
    }
    private val writeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-cache-writer").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    init {
        root.mkdirs()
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
            }
            evicted = initEvicted + collectEvictionsLocked()
        }
        evicted.forEach { it.delete() }
    }

    fun read(key: String, start: Long, length: Int): ByteArray? {
        require(start >= 0 && length > 0)
        val requestedEnd = start + length
        if (requestedEnd < start) return null
        val hash = keyHash(key)
        val plan = ArrayList<ReadSlice>(4)

        var initEvicted: List<File> = emptyList()
        synchronized(lock) {
            initEvicted = ensureSeededLocked()
            val pending = pendingByHash[hash]
            val segments = byHash[hash]
            if (pending.isNullOrEmpty() && segments.isNullOrEmpty()) {
                initEvicted.forEach { it.delete() }
                return null
            }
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
                    if (chunk <= 0 || chunk > Int.MAX_VALUE) return null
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
                    val chosen = bestDisk ?: return null
                    val chunk = minOf(requestedEnd, chosen.end) - cursor
                    if (chunk <= 0 || chunk > Int.MAX_VALUE || chosen.end - chosen.start > chosen.sizeBytes) return null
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
            for (i in plan.indices) {
                plan[i].entry?.accessOrder = ++accessClock
            }
        }
        initEvicted.forEach { it.delete() }

        val result = ByteArray(length)
        for (i in plan.indices) {
            val slice = plan[i]
            val mem = slice.pendingBytes
            if (mem != null) {
                val srcOffset = slice.fileOffset.toInt()
                mem.copyInto(result, slice.outputOffset, srcOffset, srcOffset + slice.byteCount)
                continue
            }
            val entry = slice.entry ?: return null
            val ok = runCatching {
                if (entry.file.length() < entry.end - entry.start) return null
                RandomAccessFile(entry.file, "r").use { raf ->
                    raf.seek(slice.fileOffset)
                    raf.readFully(result, slice.outputOffset, slice.byteCount)
                }
                true
            }.getOrDefault(false)
            if (!ok) {
                // Drop stale index entry if external storage cleanup removed or truncated the file.
                synchronized(lock) { removeEntryLocked(entry.name) }
                return null
            }
        }
        return result
    }

    /**
     * Non-blocking cache write for the playback read path: stages bytes in an in-memory hot buffer
     * (immediately readable via [read] and [contiguousEnd]) and persists to flash asynchronously.
     */
    fun writeAsync(key: String, start: Long, bytes: ByteArray) {
        if (bytes.isEmpty() || start < 0 || start > Long.MAX_VALUE - bytes.size) return
        if (limit == 0L) return
        val hash = keyHash(key)
        val targetName = "$hash-$start-${bytes.size}.seg"
        val pending: PendingSegment
        synchronized(lock) {
            if (limit == 0L) return
            removePendingLocked(targetName)
            while (pendingBytes + bytes.size > MAX_PENDING_BYTES && pendingByName.isNotEmpty()) {
                val oldestKey = pendingByName.keys.first()
                removePendingLocked(oldestKey)
            }
            pending = PendingSegment(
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
        }
        runCatching {
            writeExecutor.execute {
                persistSegment(pending.hash, pending.start, pending.bytes, pending.expectedGen, pending)
            }
        }.onFailure {
            synchronized(lock) {
                if (pendingByName[targetName] === pending) removePendingLocked(targetName)
            }
        }
    }

    fun write(key: String, start: Long, bytes: ByteArray) {
        if (bytes.isEmpty() || start < 0 || start > Long.MAX_VALUE - bytes.size) return
        if (limit == 0L) return
        val hash = keyHash(key)
        val expectedGen = synchronized(lock) {
            if (limit == 0L) return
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
            if (limit == 0L || generation != expectedGen) return@synchronized false
            initEvicted = ensureSeededLocked()
            root.mkdirs()
            true
        }
        initEvicted.forEach { it.delete() }
        val targetName = "$hash-$start-${bytes.size}.seg"
        if (!active) {
            if (staged != null) synchronized(lock) { if (pendingByName[targetName] === staged) removePendingLocked(targetName) }
            return
        }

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
            if (staged != null && pendingByName[targetName] === staged) {
                removePendingLocked(targetName)
            }
            if (limit == 0L || generation != expectedGen) {
                discardTemp = true
            } else {
                root.mkdirs()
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
                        accessOrder = ++accessClock,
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

    private fun seedIndexLocked() {
        byName.clear()
        byHash.clear()
        totalBytes = 0L
        val files = root.listFiles() ?: return
        val existing = files.filter { it.isFile }
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (file in existing) {
            if (file.name.endsWith(".tmp")) {
                file.delete()
                continue
            }
            val parsed = parseDiskFile(file) ?: continue
            byName[parsed.name] = parsed
            byHash.getOrPut(parsed.hash) { ArrayList(8) }.add(parsed)
            totalBytes += parsed.sizeBytes
        }
    }

    private fun parseDiskFile(file: File): SegmentEntry? {
        val name = file.name
        if (!name.endsWith(".seg")) return null
        val stem = name.removeSuffix(".seg")
        val parts = stem.split('-')
        if (parts.size != 3) return null
        val hash = parts[0]
        if (hash.length != 64) return null
        val start = parts[1].toLongOrNull() ?: return null
        val length = parts[2].toLongOrNull() ?: return null
        if (start < 0 || length <= 0 || start > Long.MAX_VALUE - length) return null
        val actualBytes = file.length()
        if (actualBytes < length) return null
        return SegmentEntry(
            name = name,
            hash = hash,
            start = start,
            end = start + length,
            sizeBytes = actualBytes,
            file = file,
            accessOrder = ++accessClock,
        )
    }

    private fun removeEntryLocked(name: String): SegmentEntry? {
        val old = byName.remove(name) ?: return null
        totalBytes = (totalBytes - old.sizeBytes).coerceAtLeast(0L)
        val bucket = byHash[old.hash]
        if (bucket != null) {
            bucket.remove(old)
            if (bucket.isEmpty()) byHash.remove(old.hash)
        }
        return old
    }

    private fun collectEvictionsLocked(): List<File> {
        if (totalBytes <= limit || byName.isEmpty()) return emptyList()
        val ordered = byName.values.sortedWith(compareBy<SegmentEntry> { it.accessOrder }.thenBy { it.name })
        val evicted = ArrayList<File>()
        for (entry in ordered) {
            if (totalBytes <= limit) break
            if (removeEntryLocked(entry.name) != null) {
                evicted += entry.file
            }
        }
        return evicted
    }

    private fun keyHash(value: String): String = synchronized(hashCache) {
        hashCache[value] ?: digest("SHA-256", value.toByteArray(Charsets.UTF_8)).hex().also { hashCache[value] = it }
    }
}
