// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.io.RandomAccessFile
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

    private data class ReadSlice(
        val entry: SegmentEntry,
        val fileOffset: Long,
        val outputOffset: Int,
        val byteCount: Int,
    )

    private val root = directory
    private val lock = Any()
    @Volatile private var limit = initialMaxBytes.coerceIn(0, MAX_CONFIGURED_BYTES)
    private val byName = HashMap<String, SegmentEntry>()
    private val byHash = HashMap<String, MutableList<SegmentEntry>>()
    private var totalBytes = 0L
    private var accessClock = 0L
    private var generation = 0L
    private var seeded = false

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
            val segments = byHash[hash]
            if (segments == null) {
                initEvicted.forEach { it.delete() }
                return null
            }
            var cursor = start
            var outputOffset = 0
            while (cursor < requestedEnd) {
                var best: SegmentEntry? = null
                for (i in segments.indices) {
                    val candidate = segments[i]
                    if (candidate.start <= cursor && candidate.end > cursor) {
                        if (best == null || candidate.end > best.end) best = candidate
                    }
                }
                val chosen = best ?: return null
                val chunk = minOf(requestedEnd, chosen.end) - cursor
                if (chunk <= 0 || chunk > Int.MAX_VALUE || chosen.end - chosen.start > chosen.sizeBytes) return null
                plan += ReadSlice(
                    entry = chosen,
                    fileOffset = cursor - chosen.start,
                    outputOffset = outputOffset,
                    byteCount = chunk.toInt(),
                )
                cursor += chunk
                outputOffset += chunk.toInt()
            }
            for (i in plan.indices) {
                plan[i].entry.accessOrder = ++accessClock
            }
        }
        initEvicted.forEach { it.delete() }

        val result = ByteArray(length)
        for (i in plan.indices) {
            val slice = plan[i]
            val ok = runCatching {
                if (slice.entry.file.length() < slice.entry.end - slice.entry.start) return null
                RandomAccessFile(slice.entry.file, "r").use { raf ->
                    raf.seek(slice.fileOffset)
                    raf.readFully(result, slice.outputOffset, slice.byteCount)
                }
                true
            }.getOrDefault(false)
            if (!ok) {
                // Drop stale index entry if external storage cleanup removed or truncated the file.
                synchronized(lock) { removeEntryLocked(slice.entry.name) }
                return null
            }
        }
        return result
    }

    fun write(key: String, start: Long, bytes: ByteArray) {
        if (bytes.isEmpty() || start < 0 || start > Long.MAX_VALUE - bytes.size) return
        if (limit == 0L) return
        val hash = keyHash(key)
        var initEvicted: List<File> = emptyList()
        val expectedGen = synchronized(lock) {
            if (limit == 0L) return
            initEvicted = ensureSeededLocked()
            root.mkdirs()
            generation
        }
        initEvicted.forEach { it.delete() }

        val targetName = "$hash-$start-${bytes.size}.seg"
        val target = File(root, targetName)
        val temp = File(root, ".$targetName.${Thread.currentThread().id}.${tempCounter.incrementAndGet()}.tmp")
        val written = runCatching {
            temp.outputStream().use { it.write(bytes) }
            true
        }.getOrDefault(false)
        if (!written) {
            temp.delete()
            return
        }

        var evicted: List<File> = emptyList()
        var discardTemp = false
        synchronized(lock) {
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
            val segments = byHash[hash] ?: return@synchronized 0L
            if (segments.isEmpty()) return@synchronized 0L
            val sorted = segments.sortedWith(compareBy<SegmentEntry> { it.start }.thenByDescending { it.end })
            var cursor = 0L
            for (i in sorted.indices) {
                val seg = sorted[i]
                if (seg.start > cursor) return@synchronized cursor
                if (seg.end > cursor) cursor = seg.end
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
            byName.clear()
            byHash.clear()
            totalBytes = 0L
            if (root.exists()) root.deleteRecursively()
            root.mkdirs()
        }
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

    private fun keyHash(value: String): String = digest("SHA-256", value.toByteArray(Charsets.UTF_8)).hex()
}
