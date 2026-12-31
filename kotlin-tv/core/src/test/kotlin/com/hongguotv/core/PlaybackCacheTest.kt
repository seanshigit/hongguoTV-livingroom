package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

    @Test fun externallyDeletedOrTruncatedSegmentIsEvictedFromIndexAndContiguousEnd() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-evict-stale").toFile()
        val cache = PlaybackCache(directory, 1024)
        try {
            val payload = ByteArray(16) { (it + 10).toByte() }
            cache.write("episode:720", 0, payload)
            assertEquals(16L, cache.contiguousEnd("episode:720"))
            assertEquals(16L, cache.stats().bytes)

            val segFile = directory.listFiles()!!.single { it.name.endsWith(".seg") }
            assertTrue(segFile.delete())
            assertNull(cache.read("episode:720", 0, 16))
            assertEquals(0L, cache.contiguousEnd("episode:720"))
            assertEquals(0L, cache.stats().bytes)
            assertEquals(0, cache.stats().files)

            cache.write("episode:720", 0, payload)
            assertEquals(16L, cache.contiguousEnd("episode:720"))
            val segFile2 = directory.listFiles()!!.single { it.name.endsWith(".seg") }
            segFile2.writeBytes(ByteArray(4))
            assertNull(cache.read("episode:720", 0, 16))
            assertEquals(0L, cache.contiguousEnd("episode:720"))
            assertEquals(0L, cache.stats().bytes)
            assertEquals(0, cache.stats().files)
        } finally {
            cache.close()
            directory.deleteRecursively()
        }
    }

    @Test fun readFailureDoesNotEvictConcurrentlyReplacedSegment() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-identity").toFile()
        val original = ByteArray(16) { (it + 1).toByte() }
        val replacement = ByteArray(16) { (it + 80).toByte() }
        val replaced = AtomicBoolean(false)
        val cacheRef = AtomicReference<PlaybackCache>()
        val executor = Executors.newSingleThreadExecutor()
        val cache = PlaybackCache(
            directory = directory,
            initialMaxBytes = 1024,
            writeExecutor = executor,
            readSliceFile = { file, fileOffset, dest, destOffset, byteCount, expectedSize ->
                if (replaced.compareAndSet(false, true)) {
                    // Simulate another writer publishing a fresh segment while this stale read fails.
                    cacheRef.get().write("episode:1080", 0, replacement)
                    false
                } else {
                    if (file.length() < expectedSize) false
                    else {
                        RandomAccessFile(file, "r").use { raf ->
                            raf.seek(fileOffset)
                            raf.readFully(dest, destOffset, byteCount)
                        }
                        true
                    }
                }
            },
        )
        cacheRef.set(cache)
        try {
            cache.write("episode:1080", 0, original)
            assertNull(cache.read("episode:1080", 0, 16))
            assertEquals(16L, cache.stats().bytes)
            assertEquals(1, cache.stats().files)
            assertEquals(16L, cache.contiguousEnd("episode:1080"))
            assertArrayEquals(replacement, cache.read("episode:1080", 0, 16))
        } finally {
            cache.close()
            directory.deleteRecursively()
        }
    }

    @Test fun writeAsyncBackpressureStrictlyCapsPendingBytesAndNeverPersistsDroppedEntries() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-backpressure").toFile()
        val writerPaused = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-cache-writer").apply { isDaemon = true }
        }
        executor.execute {
            writerPaused.countDown()
            releaseWriter.await(10, TimeUnit.SECONDS)
        }
        assertTrue(writerPaused.await(5, TimeUnit.SECONDS))
        val cache = PlaybackCache(directory, 32L * 1024 * 1024, executor)
        try {
            val oneMb = 1024 * 1024
            for (i in 0 until 10) {
                cache.writeAsync("episode:1080", i.toLong() * oneMb, ByteArray(oneMb) { i.toByte() })
            }
            // Segments 0 and 1 must be evicted from pending to enforce the 8 MB cap.
            assertNull(cache.read("episode:1080", 0, 16))
            assertNull(cache.read("episode:1080", oneMb.toLong(), 16))
            assertArrayEquals(ByteArray(16) { 2.toByte() }, cache.read("episode:1080", 2L * oneMb, 16))
            assertArrayEquals(ByteArray(16) { 9.toByte() }, cache.read("episode:1080", 9L * oneMb, 16))

            // Resume writer and wait for drainPending() to complete via an executor barrier.
            releaseWriter.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(8, cache.stats().files)
            assertEquals(8L * oneMb, cache.stats().bytes)
            assertNull(cache.read("episode:1080", 0, 16))
            assertNull(cache.read("episode:1080", oneMb.toLong(), 16))
            for (i in 2 until 10) {
                assertArrayEquals(ByteArray(16) { i.toByte() }, cache.read("episode:1080", i.toLong() * oneMb, 16))
            }
            val reloaded = PlaybackCache(directory, 32L * 1024 * 1024)
            try {
                assertEquals(8, reloaded.stats().files)
                assertNull(reloaded.read("episode:1080", 0, 16))
                assertNull(reloaded.read("episode:1080", oneMb.toLong(), 16))
            } finally {
                reloaded.close()
            }
        } finally {
            releaseWriter.countDown()
            cache.close()
            assertTrue(executor.isShutdown)
            directory.deleteRecursively()
        }

        // Verify close() on default PlaybackCache shuts down writer cleanly and drops future writes.
        val defaultDir = Files.createTempDirectory("hongguotv-playback-cache-close").toFile()
        val defaultCache = PlaybackCache(defaultDir, 1024)
        try {
            defaultCache.writeAsync("ep", 0, ByteArray(8) { 1 })
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline && defaultCache.stats().bytes < 8L) {
                Thread.sleep(10)
            }
            defaultCache.close()
            defaultCache.writeAsync("ep2", 0, ByteArray(8) { 2 })
            defaultCache.write("ep3", 0, ByteArray(8) { 3 })
            assertNull(defaultCache.read("ep2", 0, 8))
            assertNull(defaultCache.read("ep3", 0, 8))
        } finally {
            defaultCache.close()
            defaultDir.deleteRecursively()
        }
    }

    @Test fun linkedHashMapLruPreservesAccessOrderEviction() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-lru").toFile()
        val cache = PlaybackCache(directory, 24)
        try {
            val a = ByteArray(8) { 1 }
            val b = ByteArray(8) { 2 }
            val c = ByteArray(8) { 3 }
            val d = ByteArray(8) { 4 }
            cache.write("ep", 0, a)
            cache.write("ep", 8, b)
            cache.write("ep", 16, c)
            // Touch A -> order becomes B, C, A.
            assertArrayEquals(a, cache.read("ep", 0, 8))
            // Write D -> evicts oldest (B).
            cache.write("ep", 24, d)
            assertNull(cache.read("ep", 8, 8))
            assertArrayEquals(a, cache.read("ep", 0, 8))
            assertArrayEquals(c, cache.read("ep", 16, 8))
            assertArrayEquals(d, cache.read("ep", 24, 8))
            // Touch C -> order becomes A, D, C; shrinking to 16 evicts A.
            assertArrayEquals(c, cache.read("ep", 16, 8))
            cache.setMaxBytes(16)
            assertNull(cache.read("ep", 0, 8))
            assertArrayEquals(d, cache.read("ep", 24, 8))
            assertArrayEquals(c, cache.read("ep", 16, 8))
            assertEquals(16L, cache.stats().bytes)
        } finally {
            cache.close()
            directory.deleteRecursively()
        }
    }

    @Test fun coldSeedUnlinksTruncatedSegmentsAndPreservesChronologicalLruOrder() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-seed-trunc").toFile()
        val hash = digest("SHA-256", "episode:seed".toByteArray(Charsets.UTF_8)).hex()
        try {
            val segOld = java.io.File(directory, "$hash-0-8.seg").apply {
                writeBytes(ByteArray(8) { 1 })
                setLastModified(1_700_000_001_000L)
            }
            val segNew = java.io.File(directory, "$hash-8-8.seg").apply {
                writeBytes(ByteArray(8) { 2 })
                setLastModified(1_700_000_005_000L)
            }
            val truncated = java.io.File(directory, "$hash-16-64.seg").apply {
                writeBytes(ByteArray(12) { 9 })
            }
            val orphanTmp = java.io.File(directory, ".leftover.tmp").apply {
                writeBytes(ByteArray(4))
            }

            val cache = PlaybackCache(directory, 64)
            try {
                assertEquals(2, cache.stats().files)
                assertEquals(16L, cache.stats().bytes)
                assertFalse("Truncated .seg must be unlinked during cold seed", truncated.exists())
                assertFalse("Orphan .tmp must be unlinked during cold seed", orphanTmp.exists())
                assertTrue(segOld.exists())
                assertTrue(segNew.exists())

                // Shrinking to 8 bytes must evict segOld (older mtime) and keep segNew.
                cache.setMaxBytes(8)
                assertNull(cache.read("episode:seed", 0, 8))
                assertArrayEquals(ByteArray(8) { 2 }, cache.read("episode:seed", 8, 8))
            } finally {
                cache.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun readPrefixReturnsContiguousCachedHeadWithoutFailingOnTrailingGap() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-prefix").toFile()
        val cache = PlaybackCache(directory, 1024 * 1024)
        try {
            val part1 = ByteArray(16) { (it + 1).toByte() }
            val part2 = ByteArray(16) { (it + 21).toByte() }
            val isolated = ByteArray(16) { (it + 61).toByte() }

            cache.write("ep:prefix", 100, part1)
            cache.writeAsync("ep:prefix", 116, part2)
            cache.write("ep:prefix", 200, isolated)

            // Missing start byte returns null.
            assertNull(cache.readPrefix("ep:prefix", 0, 64))
            assertNull(cache.readPrefix("ep:prefix", 99, 64))

            // Requesting 64 bytes at offset 100 returns the contiguous 32-byte prefix [100..132) despite gap at 132..200.
            assertNull(cache.read("ep:prefix", 100, 64))
            assertArrayEquals(part1 + part2, cache.readPrefix("ep:prefix", 100, 64))
            // Mid-segment start clamps to contiguous head.
            assertArrayEquals(part1.copyOfRange(4, 16) + part2, cache.readPrefix("ep:prefix", 104, 64))
            // Full match within cached region returns exact maxLength.
            assertArrayEquals(part1.copyOfRange(0, 10), cache.readPrefix("ep:prefix", 100, 10))
        } finally {
            cache.close()
            directory.deleteRecursively()
        }
    }

    @Test fun oversizedWriteAndWriteAsyncAreRejectedWithoutEvictingValidEntries() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-oversized").toFile()
        val cache = PlaybackCache(directory, 16)
        try {
            val valid = ByteArray(8) { (it + 7).toByte() }
            cache.write("ep:keep", 0, valid)
            assertArrayEquals(valid, cache.read("ep:keep", 0, 8))

            // Both sync write and async writeAsync > limit must be rejected without thrashing existing valid entries.
            cache.write("ep:too-big-sync", 0, ByteArray(24) { 1 })
            cache.writeAsync("ep:too-big-async", 0, ByteArray(24) { 2 })
            assertNull(cache.read("ep:too-big-sync", 0, 24))
            assertNull(cache.read("ep:too-big-async", 0, 24))
            assertArrayEquals("Oversized writes must never evict existing cached entries", valid, cache.read("ep:keep", 0, 8))
            assertEquals(8L, cache.stats().bytes)
        } finally {
            cache.close()
            directory.deleteRecursively()
        }
    }

    @Test fun readPrefixIntoCopiesDirectlyAtTargetOffsetAcrossDiskPendingAndEvictsStaleFile() {
        val directory = Files.createTempDirectory("hongguotv-playback-cache-prefix-into").toFile()
        val cache = PlaybackCache(directory, 1024 * 1024)
        try {
            val diskPart = ByteArray(16) { (it + 10).toByte() }
            val pendingPart = ByteArray(16) { (it + 40).toByte() }
            cache.write("ep:into", 100, diskPart)
            cache.writeAsync("ep:into", 116, pendingPart)

            val dst = ByteArray(64) { 0x7E }
            // Cache miss returns 0 without mutating target.
            assertEquals(0, cache.readPrefixInto("ep:into", 0, dst, 8, 32))
            assertTrue(dst.all { it == 0x7E.toByte() })

            // Spans disk segment [100..116) + pending segment [116..132) directly into dst[8..40).
            val read = cache.readPrefixInto("ep:into", 100, dst, 8, 48)
            assertEquals(32, read)
            assertArrayEquals(diskPart + pendingPart, dst.copyOfRange(8, 40))
            assertTrue("Canary prefix untouched", (0 until 8).all { dst[it] == 0x7E.toByte() })
            assertTrue("Canary suffix untouched", (40 until 64).all { dst[it] == 0x7E.toByte() })

            // Externally deleting the disk segment returns 0 and evicts stale index entry.
            val seg = directory.listFiles()!!.first { it.name.endsWith("-100-16.seg") }
            assertTrue(seg.delete())
            assertEquals(0, cache.readPrefixInto("ep:into", 100, dst, 0, 16))
            assertNull(cache.read("ep:into", 100, 16))
        } finally {
            cache.close()
            directory.deleteRecursively()
        }
    }
}
