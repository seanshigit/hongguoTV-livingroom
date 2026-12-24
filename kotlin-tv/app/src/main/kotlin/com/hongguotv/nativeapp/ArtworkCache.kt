// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * Public artwork disk cache, bounded to 24 MiB / 100 files and 7-day TTL.
 * Uses an in-memory LRU index and lookup-table hex keys so neither get() nor put()
 * ever scans the directory or holds the lock across flash I/O.
 */
class ArtworkCache(private val directory: File) {
    companion object {
        private const val MAX_ENTRY_BYTES = 4L * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 24L * 1024 * 1024
        private const val MAX_FILES = 100
        private const val TTL_MS = 7L * 24 * 60 * 60 * 1000L
        private val HEX = "0123456789abcdef".toCharArray()
        private val tempCounter = AtomicLong()

        private fun sha256Hex(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX[v ushr 4]
                out[i * 2 + 1] = HEX[v and 0x0F]
            }
            return String(out)
        }
    }

    private class Entry(
        val name: String,
        val file: File,
        val sizeBytes: Long,
        val lastModified: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(128, 0.75f, true)
    private val activeTemps = mutableSetOf<String>()
    private val keyCache = object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 128
    }
    private var totalBytes = 0L
    private var seeded = false

    private fun keyName(url: String): String = synchronized(keyCache) {
        keyCache[url] ?: sha256Hex(url).also { keyCache[url] = it }
    }

    private fun ensureSeededLocked(): List<File> {
        if (seeded) return emptyList()
        seeded = true
        entries.clear()
        totalBytes = 0L
        val files = directory.listFiles() ?: return emptyList()
        val stale = ArrayList<File>()
        val now = System.currentTimeMillis()
        val existing = files.filter { it.isFile }.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (file in existing) {
            val name = file.name
            if (name.endsWith(".tmp")) {
                if (name !in activeTemps) stale += file
                continue
            }
            val len = file.length()
            val mod = file.lastModified()
            if (len !in 1..MAX_ENTRY_BYTES || now - mod > TTL_MS) {
                stale += file
                continue
            }
            val entry = Entry(name, file, len, mod)
            entries[name] = entry
            totalBytes += len
        }
        stale += collectEvictionsLocked()
        return stale
    }

    private fun collectEvictionsLocked(): List<File> {
        if (totalBytes <= MAX_TOTAL_BYTES && entries.size <= MAX_FILES) return emptyList()
        val evicted = ArrayList<File>()
        val iter = entries.values.iterator()
        while ((totalBytes > MAX_TOTAL_BYTES || entries.size > MAX_FILES) && iter.hasNext()) {
            val entry = iter.next()
            iter.remove()
            totalBytes = (totalBytes - entry.sizeBytes).coerceAtLeast(0L)
            evicted += entry.file
        }
        return evicted
    }

    fun get(url: String): ByteArray? = runCatching {
        val name = keyName(url)
        val now = System.currentTimeMillis()
        var stale: List<File> = emptyList()
        val entry: Entry? = synchronized(lock) {
            stale = ensureSeededLocked()
            val found = entries[name] ?: return@synchronized null
            if (now - found.lastModified > TTL_MS) {
                entries.remove(name)
                totalBytes = (totalBytes - found.sizeBytes).coerceAtLeast(0L)
                stale = stale + found.file
                return@synchronized null
            }
            found
        }
        stale.forEach { it.delete() }
        if (entry == null) return null
        val target = entry.file
        val bytes = runCatching {
            if (!target.isFile || target.length() !in 1..MAX_ENTRY_BYTES) null else target.readBytes()
        }.getOrNull()
        if (bytes == null) {
            synchronized(lock) {
                if (entries[name] === entry) {
                    entries.remove(name)
                    totalBytes = (totalBytes - entry.sizeBytes).coerceAtLeast(0L)
                }
            }
        }
        bytes
    }.getOrNull()

    fun put(url: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > MAX_ENTRY_BYTES) return
        runCatching {
            val name = keyName(url)
            directory.mkdirs()
            val dest = File(directory, name)
            val tempName = ".$name.${Thread.currentThread().id}.${tempCounter.incrementAndGet()}.tmp"
            val temp = File(directory, tempName)
            synchronized(lock) { activeTemps += tempName }
            var evicted: List<File> = emptyList()
            var discardTemp = false
            try {
                temp.writeBytes(bytes)
                val now = System.currentTimeMillis()
                synchronized(lock) {
                    val initStale = ensureSeededLocked()
                    val published = if (temp.renameTo(dest)) true else runCatching {
                        temp.copyTo(dest, overwrite = true)
                        temp.delete()
                        true
                    }.getOrDefault(false)
                    if (!published) {
                        discardTemp = true
                        evicted = initStale
                    } else {
                        entries.remove(name)?.let { totalBytes = (totalBytes - it.sizeBytes).coerceAtLeast(0L) }
                        val entry = Entry(name, dest, bytes.size.toLong(), now)
                        entries[name] = entry
                        totalBytes += entry.sizeBytes
                        evicted = initStale + collectEvictionsLocked()
                    }
                }
            } catch (t: Throwable) {
                discardTemp = true
                throw t
            } finally {
                if (discardTemp) runCatching { temp.delete() }
                synchronized(lock) { activeTemps -= tempName }
            }
            evicted.forEach { it.delete() }
        }
    }
}
