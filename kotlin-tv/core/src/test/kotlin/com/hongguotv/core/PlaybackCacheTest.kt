package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PlaybackCacheTest {
    @Test fun cacheSizeSettingRoundTripsAndNormalizesUnsupportedValues() {
        val source = BackupData(emptyList(), emptyList(), emptySet(), emptyList(), BackupSettings(playbackCacheMb = 512))
        val decoded = LibraryBackup.decode(LibraryBackup.encode(source))
        assertEquals(512L, decoded.settings.playbackCacheMb)
        assertEquals(256L, BackupSettings().playbackCacheMb)
        assertEquals(64L, PlaybackCacheSize.normalize(1))
        assertEquals(1024L, PlaybackCacheSize.normalize(9_999))
    }

    @Test fun rangeCacheReusesBytesBoundsDiskAndSupportsManagement() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache").toFile()
        try {
            val cache = PlaybackCache(directory, 16)
            val first = ByteArray(8) { it.toByte() }
            val second = ByteArray(8) { (it + 20).toByte() }

            cache.write("episode:720", 0, first)
            cache.write("episode:720", 8, second)
            assertArrayEquals(first + second, cache.read("episode:720", 0, 16))
            assertEquals(16L, cache.stats().bytes)
            assertEquals(16L, cache.contiguousEnd("episode:720"))

            cache.setMaxBytes(8)
            assertTrue(cache.stats().bytes <= 8)
            assertNull(cache.read("episode:720", 0, 16))

            cache.clear()
            assertEquals(0L, cache.stats().bytes)
            assertNull(cache.read("episode:720", 0, 8))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun overlappingRangesOnlyServeCompleteRequests() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache").toFile()
        try {
            val cache = PlaybackCache(directory, 128)
            cache.write("episode:1080", 10, ByteArray(10) { (it + 10).toByte() })
            assertNull(cache.read("episode:1080", 0, 5))
            assertArrayEquals(ByteArray(5) { (it + 15).toByte() }, cache.read("episode:1080", 15, 5))
            assertEquals(0L, cache.contiguousEnd("episode:1080"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun lazyDiskReloadPreservesChronologicalLruAndCleansTempFiles() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-reload").toFile()
        try {
            val first = ByteArray(8) { (it + 1).toByte() }
            val second = ByteArray(8) { (it + 31).toByte() }
            val cache1 = PlaybackCache(directory, 32)
            cache1.write("episode:720", 0, first)
            Thread.sleep(15)
            cache1.write("episode:720", 8, second)
            java.io.File(directory, ".orphan.tmp").writeBytes(byteArrayOf(1, 2, 3))

            val reloaded = PlaybackCache(directory, 32)
            assertEquals(16L, reloaded.contiguousEnd("episode:720"))
            assertArrayEquals(first + second, reloaded.read("episode:720", 0, 16))
            assertFalse(java.io.File(directory, ".orphan.tmp").exists())

            // Touch first segment so second becomes oldest, then shrink limit to 8 bytes.
            assertArrayEquals(first, reloaded.read("episode:720", 0, 8))
            reloaded.setMaxBytes(8)
            assertArrayEquals(first, reloaded.read("episode:720", 0, 8))
            assertNull(reloaded.read("episode:720", 8, 8))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun libraryIndexHeadSaveFastPathPreservesOrderAndHexEncodingRoundTrips() {
        val raw = byteArrayOf(0x00, 0x0f, 0x10, 0x7f, 0x80.toByte(), 0xff.toByte())
        assertEquals("000f107f80ff", raw.hex())
        assertArrayEquals(raw, hex(raw.hex()))

        val s1 = Series("100001", "第一部", "", "", "10集")
        val s2 = Series("100002", "第二部", "", "", "10集")
        val idx = LibraryIndex(BackupData(emptyList(), emptyList(), emptySet(), emptyList(), BackupSettings()))
        assertTrue(idx.save(BackupProgress(s1, "200001", 0, 1_000, 60_000, false, 100L)))
        assertTrue(idx.save(BackupProgress(s2, "300001", 0, 2_000, 60_000, false, 200L)))
        // Active series s2 is already at head (index 0) — exercises O(1) head-update fast path.
        assertTrue(idx.save(BackupProgress(s2, "300001", 0, 17_000, 60_000, false, 300L)))
        // Identical checkpoint with newer timestamp is still deduplicated.
        assertFalse(idx.save(BackupProgress(s2, "300001", 0, 17_000, 60_000, false, 400L)))
        assertEquals(listOf("100002", "100001"), idx.history().map { it.series.id })
        assertEquals(17_000L, idx.progress("100002")?.position)
    }

    @Test fun writeAsyncIsImmediatelyReadableAndPersistsToDisk() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-async").toFile()
        try {
            val cache = PlaybackCache(directory, 1024)
            val first = ByteArray(16) { (it + 3).toByte() }
            val second = ByteArray(16) { (it + 40).toByte() }
            cache.writeAsync("episode:1080", 0, first)
            cache.writeAsync("episode:1080", 16, second)
            // Must be immediately visible before the background writer finishes.
            assertEquals(32L, cache.contiguousEnd("episode:1080"))
            assertArrayEquals(first + second, cache.read("episode:1080", 0, 32))

            // Wait briefly for daemon writer to flush to disk and verify reload persistence.
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline && cache.stats().bytes < 32L) {
                Thread.sleep(15)
            }
            assertEquals(32L, cache.stats().bytes)
            val reloaded = PlaybackCache(directory, 1024)
            assertArrayEquals(first + second, reloaded.read("episode:1080", 0, 32))
        } finally {
            directory.deleteRecursively()
        }
    }
}
