// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RemoteVideoResourceTest {
    // These real AVC MP4s have identical sizes and moov indexes, but different
    // video samples. A legal trailing free box exercises reads beyond warm-up.
    private fun video(name: String): ByteArray {
        val mp4 = requireNotNull(javaClass.getResourceAsStream("/media/$name.mp4")).use { it.readBytes() }
        val padding = ByteArray(768 * 1024) { (it % 239).toByte() }
        return mp4 + be32(padding.size + 8) + "free".toByteArray() + padding
    }

    private fun client(bytes: (Request) -> ByteArray, fail: (Request, Int) -> Boolean = { _, _ -> false },
                       reads: MutableList<String> = mutableListOf()): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = requireNotNull(request.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            reads += "${request.url.encodedPath}:${range[0]}"
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
            if (fail(request, range[0])) response.code(502).body(byteArrayOf().toResponseBody()).build()
            else {
                val data = bytes(request)
                val end = minOf(range[1], data.lastIndex)
                response.code(206).header("Content-Range", "bytes ${range[0]}-$end/${data.size}")
                    .body(data.copyOfRange(range[0], end + 1).toResponseBody()).build()
            }
        }.build()

    @Test fun sameEpisodeAndQualityDoNotReuseAnotherMp4sCachedBytes() {
        val red = video("red")
        val blue = video("blue")
        assertEquals(red.size, blue.size)
        val headerEnd = MediaCrypto.headerEnd(red, red.size.toLong())
        assertArrayEquals(red.copyOf(headerEnd), blue.copyOf(headerEnd))
        assertFalse(red.contentEquals(blue))
        val directory = Files.createTempDirectory("hongguotv-resource-cache").toFile()
        try {
            val cache = PlaybackCache(directory)
            val http = client({ if (it.url.encodedPath == "/red") red else blue })
            RemoteVideo(http, StreamInfo("https://example.test/red", null, "720P"), cache, "episode:720").use {
                it.prepare()
                assertArrayEquals(red.copyOf(4096), it.read(0, 4096))
            }
            RemoteVideo(http, StreamInfo("https://example.test/blue", null, "720P"), cache, "episode:720").use {
                it.prepare()
                assertArrayEquals(blue.copyOf(4096), it.read(0, 4096))
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun theSameMp4StillReusesItsCacheAfterASignedUrlChanges() {
        val bytes = video("red")
        val reads = mutableListOf<String>()
        val http = client({ bytes }, reads = reads)
        val directory = Files.createTempDirectory("hongguotv-resource-cache").toFile()
        try {
            val cache = PlaybackCache(directory)
            for (token in listOf("old", "new")) {
                RemoteVideo(http, StreamInfo("https://example.test/video?token=$token", null, "720P"), cache, "episode:720").use {
                    it.prepare()
                    assertArrayEquals(bytes.copyOfRange(600000, 600128), it.read(600000, 128))
                }
            }
            assertEquals(1, reads.count { it == "/video:600000" })
        } finally { directory.deleteRecursively() }
    }

    @Test fun prefetchProgressAndLegacyCacheCannotCrossResourceBoundaries() {
        val red = video("red")
        val blue = video("blue")
        val http = client({ if (it.url.encodedPath == "/red") red else blue })
        val directory = Files.createTempDirectory("hongguotv-resource-cache").toFile()
        try {
            val cache = PlaybackCache(directory)
            cache.write("episode:720", 0, ByteArray(4096) { 77 })
            RemoteVideo(http, StreamInfo("https://example.test/red", null, "720P"), cache, "episode:720").use {
                it.prepare()
                assertEquals(0L, it.cachedPrefixEnd())
                assertArrayEquals(red.copyOf(4096), it.read(0, 4096))
                assertEquals(4096L, it.cachedPrefixEnd())
            }
            RemoteVideo(http, StreamInfo("https://example.test/blue", null, "720P"), cache, "episode:720").use {
                it.prepare()
                assertEquals(0L, it.cachedPrefixEnd())
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun aDifferentMp4CannotReplaceTheResourceAtAnExistingByteOffset() {
        val red = video("red")
        val blue = video("blue")
        val http = client({ if (it.url.encodedPath == "/primary") red else blue },
            fail = { request, start -> request.url.encodedPath == "/primary" && start > 0 })
        val stream = StreamInfo("https://example.test/primary", null, "720P",
            listOf(StreamCandidate("https://example.test/different", null, "720P")))
        RemoteVideo(http, stream).use {
            it.prepare()
            assertArrayEquals(red.copyOf(4096), it.read(0, 4096))
            assertThrows(IOException::class.java) { it.read(600000, 128) }
            // Failure cannot leave the replacement prepared and usable on a retry.
            assertThrows(IOException::class.java) { it.read(600000, 128) }
        }
    }

    @Test fun anIdenticalBackupCanRecoverAfterAnIncompatibleVariantIsSkipped() {
        val red = video("red")
        val blue = video("blue")
        val http = client({ if (it.url.encodedPath == "/different") blue else red },
            fail = { request, start -> request.url.encodedPath == "/primary" && start > 0 })
        val stream = StreamInfo("https://example.test/primary", null, "720P", listOf(
            StreamCandidate("https://example.test/different", null, "720P"),
            StreamCandidate("https://example.test/backup", null, "720P")))
        RemoteVideo(http, stream).use {
            it.prepare()
            assertArrayEquals(red.copyOfRange(600000, 600128), it.read(600000, 128))
            assertTrue(it.info.url.endsWith("/backup"))
        }
    }

    @Test fun expired403UrlRefreshesStreamSeamlesslyForSameMp4() {
        val red = video("red")
        var refreshes = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = requireNotNull(request.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
            if (request.url.encodedPath == "/expired" && range[0] > 0) {
                response.code(403).body(byteArrayOf().toResponseBody()).build()
            } else {
                val end = minOf(range[1], red.lastIndex)
                response.code(206).header("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                    .body(red.copyOfRange(range[0], end + 1).toResponseBody()).build()
            }
        }.build()
        RemoteVideo(
            http,
            StreamInfo("https://example.test/expired", null, "1080P"),
            refreshStream = {
                refreshes++
                StreamInfo("https://example.test/fresh", null, "1080P")
            },
        ).use {
            it.prepare()
            assertArrayEquals(red.copyOf(4096), it.read(0, 4096))
            assertArrayEquals(red.copyOfRange(600000, 600128), it.read(600000, 128))
            assertEquals(1, refreshes)
            assertTrue(it.info.url.endsWith("/fresh"))
        }
    }

    @Test fun expired403WithBackupAndLowerQualityCandidatesRefreshesSeamlessly() {
        val red = video("red")
        val blue = video("blue")
        var refreshes = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = requireNotNull(request.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
            when {
                request.url.encodedPath == "/expired-1080-main" && range[0] > 0 ->
                    response.code(403).body(byteArrayOf().toResponseBody()).build()
                request.url.encodedPath == "/expired-1080-backup" ->
                    response.code(403).body(byteArrayOf().toResponseBody()).build()
                request.url.encodedPath == "/different-720" -> {
                    val end = minOf(range[1], blue.lastIndex)
                    response.code(206).header("Content-Range", "bytes ${range[0]}-$end/${blue.size}")
                        .body(blue.copyOfRange(range[0], end + 1).toResponseBody()).build()
                }
                else -> {
                    val end = minOf(range[1], red.lastIndex)
                    response.code(206).header("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                        .body(red.copyOfRange(range[0], end + 1).toResponseBody()).build()
                }
            }
        }.build()
        val stream = StreamInfo(
            "https://example.test/expired-1080-main",
            null,
            "1080P",
            listOf(
                StreamCandidate("https://example.test/expired-1080-backup", null, "1080P"),
                StreamCandidate("https://example.test/different-720", null, "720P"),
            ),
        )
        RemoteVideo(
            http,
            stream,
            refreshStream = {
                refreshes++
                StreamInfo("https://example.test/fresh-1080", null, "1080P")
            },
        ).use {
            it.prepare()
            assertArrayEquals(red.copyOf(4096), it.read(0, 4096))
            assertArrayEquals(red.copyOfRange(600000, 600128), it.read(600000, 128))
            assertEquals(1, refreshes)
            assertTrue(it.info.url.endsWith("/fresh-1080"))
        }
    }

    @Test fun warmAheadRejectsMismatchedContentRangeWithoutPoisoningCache() {
        val red = video("red")
        val http = client({ red })
        val badWarmHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = requireNotNull(request.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            val len = range[1] - range[0] + 1
            // Shift Content-Range by +64 bytes while still returning 206 with poisoned bytes.
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(206)
                .message("shifted")
                .header("Content-Range", "bytes ${range[0] + 64}-${range[1] + 64}/${red.size}")
                .body(ByteArray(len) { 0x55 }.toResponseBody())
                .build()
        }.build()
        val directory = Files.createTempDirectory("hongguotv-warm-range-test").toFile()
        val cache = PlaybackCache(directory)
        try {
            RemoteVideo(http, StreamInfo("https://example.test/red", null, "1080P"), cache, "ep:1080").use {
                it.prepare()
                assertThrows(IOException::class.java) {
                    it.warmAhead(badWarmHttp, maxBytes = 64 * 1024L, paceMs = 0L)
                }
                assertEquals(0L, it.cachedPrefixEnd())
                assertEquals(0L, cache.stats().bytes)
                assertEquals(0, cache.stats().files)
            }
        } finally {
            cache.close()
            directory.deleteRecursively()
        }
    }

    @Test fun closeAbortsInFlightWarmAheadAndPrepareStopsOnCancelledScope() {
        val red = video("red")
        val warmEntered = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var requestCount = 0
        server.createContext("/video") { exchange ->
            val count = synchronized(server) { ++requestCount }
            val range = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map(String::toInt)
            if (count == 1) {
                val end = minOf(range[1], red.lastIndex)
                val body = red.copyOfRange(range[0], end + 1)
                exchange.responseHeaders.add("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                exchange.sendResponseHeaders(206, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } else {
                warmEntered.countDown()
                releaseServer.await(5, TimeUnit.SECONDS)
                runCatching { exchange.close() }
            }
        }
        server.start()
        val http = OkHttpClient()
        val directory = Files.createTempDirectory("hongguotv-warm-abort-test").toFile()
        val cache = PlaybackCache(directory)
        try {
            val remote = RemoteVideo(
                http,
                StreamInfo("http://127.0.0.1:${server.address.port}/video", null, "1080P"),
                cache,
                "ep:1080",
            )
            remote.prepare()
            val error = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    remote.warmAhead(http, maxBytes = 512 * 1024L, paceMs = 0L)
                } catch (t: Throwable) {
                    error.set(t)
                }
            }
            worker.start()
            assertTrue(warmEntered.await(5, TimeUnit.SECONDS))
            remote.close()
            worker.join(3_000L)
            assertFalse("warmAhead worker should abort promptly on close()", worker.isAlive)
            assertTrue("Expected IOException from cancelled warmAhead, got ${error.get()}", error.get() is IOException)
            assertEquals(0L, cache.stats().bytes)
        } finally {
            releaseServer.countDown()
            cache.close()
            directory.deleteRecursively()
            server.stop(0)
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdownNow()
        }

        // prepare() must stop immediately at candidate 0 when RequestScope is cancelled.
        val scope = RequestScope()
        val requestedPaths = mutableListOf<String>()
        val scopeHttp = OkHttpClient.Builder().addInterceptor { chain ->
            requestedPaths += chain.request().url.encodedPath
            scope.cancel()
            throw IOException("cancelled")
        }.build()
        val multiStream = StreamInfo(
            "https://example.test/cand0",
            null,
            "1080P",
            listOf(StreamCandidate("https://example.test/cand1", null, "720P")),
        )
        RemoteVideo(scopeHttp, multiStream).use { video ->
            assertThrows(IOException::class.java) {
                scope.run { video.prepare() }
            }
            assertEquals(listOf("/cand0"), requestedPaths)
        }
    }

    private fun largeVideo(name: String, totalBytes: Int = 2_500_000): ByteArray {
        val mp4 = requireNotNull(javaClass.getResourceAsStream("/media/$name.mp4")).use { it.readBytes() }
        val padLen = (totalBytes - mp4.size - 8).coerceAtLeast(1024)
        val padding = ByteArray(padLen) { ((it * 37 + 11) % 251).toByte() }
        return mp4 + be32(padLen + 8) + "free".toByteArray() + padding
    }

    private fun encryptedLargeMp4(
        moovExtraPadding: Int = 0,
        totalSize: Int = 2 * 1024 * 1024,
        sampleCount: Int = 64,
    ): Triple<ByteArray, ByteArray, ByteArray> {
        fun mp4Box(type: String, body: ByteArray) = be32(body.size + 8) + type.toByteArray() + body
        val key = hex("2b7e151628aed2a6abf7158809cf4f3c")
        val iv = hex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        val ftyp = mp4Box("ftyp", "isom0000".toByteArray())
        val sampleSize = 24 * 1024 // 24 KB encrypted payload per sample
        val auxData = ByteArray(sampleCount * 8) { iv[it % 8] }
        val entry = mp4Box("encv", ByteArray(78) + mp4Box("sinf", mp4Box("frma", "avc1".toByteArray())))
        val stsd = mp4Box("stsd", ByteArray(4) + be32(1) + entry)
        val stsz = mp4Box("stsz", ByteArray(4) + be32(sampleSize) + be32(sampleCount))
        val stsc = mp4Box("stsc", ByteArray(4) + be32(1) + be32(1) + be32(sampleCount) + be32(1))
        val saiz = mp4Box("saiz", ByteArray(4) + byteArrayOf(8) + be32(sampleCount))
        val moovPad = if (moovExtraPadding > 0) mp4Box("free", ByteArray(moovExtraPadding) { 0x33 }) else byteArrayOf()
        val auxBox = mp4Box("free", auxData)
        fun buildHeader(sampleOffset: Int, auxOffset: Int): ByteArray {
            val stco = mp4Box("stco", ByteArray(4) + be32(1) + be32(sampleOffset))
            val saio = mp4Box("saio", ByteArray(4) + be32(1) + be32(auxOffset))
            val moov = mp4Box("moov", mp4Box("trak", mp4Box("mdia", mp4Box("minf", mp4Box("stbl", stsd + stsz + stsc + stco + saiz + saio)))) + moovPad + auxBox)
            return ftyp + moov
        }
        val probe = buildHeader(0, 0)
        val headerSize = probe.size
        val mdatStart = headerSize + 8
        val header = buildHeader(mdatStart, headerSize - auxData.size)
        val plainSamples = ByteArray(sampleCount * sampleSize) { ((it * 19 + 5) and 0xFF).toByte() }
        val encSamples = ByteArray(plainSamples.size)
        val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        val secretKey = javax.crypto.spec.SecretKeySpec(key, "AES")
        val sampleIv = ByteArray(16).also { iv.copyInto(it, 0, 0, 8) }
        for (i in 0 until sampleCount) {
            val off = i * sampleSize
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, secretKey, javax.crypto.spec.IvParameterSpec(sampleIv))
            cipher.doFinal(plainSamples, off, sampleSize, encSamples, off)
        }
        val trailingPadLen = (totalSize - header.size - 8 - encSamples.size).coerceAtLeast(0)
        val mdat = be32(encSamples.size + trailingPadLen + 8) + "mdat".toByteArray() + encSamples + ByteArray(trailingPadLen) { 0x44 }
        val fullEncrypted = header + mdat
        val prepared = MediaCrypto.prepare(header, key)
        val fullPlain = prepared.header + (be32(encSamples.size + trailingPadLen + 8) + "mdat".toByteArray() + plainSamples + ByteArray(trailingPadLen) { 0x44 })
        return Triple(fullEncrypted, fullPlain, key)
    }

    @Test fun warmUsesSingleRttMatchesPrepareFingerprintAndZeroDecryptReads() {
        val (encrypted, expectedPlain, key) = encryptedLargeMp4(moovExtraPadding = 0, totalSize = 3 * 1024 * 1024)
        val warmRanges = mutableListOf<String>()
        val mainRanges = mutableListOf<String>()
        val warmHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            warmRanges += "${range[0]}-${range[1]}"
            val end = minOf(range[1], encrypted.lastIndex)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                .header("Content-Range", "bytes ${range[0]}-$end/${encrypted.size}")
                .body(encrypted.copyOfRange(range[0], end + 1).toResponseBody()).build()
        }.build()
        val mainHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            mainRanges += "${range[0]}-${range[1]}"
            val end = minOf(range[1], encrypted.lastIndex)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                .header("Content-Range", "bytes ${range[0]}-$end/${encrypted.size}")
                .body(encrypted.copyOfRange(range[0], end + 1).toResponseBody()).build()
        }.build()

        val dir = Files.createTempDirectory("hongguotv-warm-parity").toFile()
        val cache = PlaybackCache(dir, 16 * 1024 * 1024)
        try {
            // 1. warm(warmHttp) takes exactly 1 RTT on warmHttp (0 on mainHttp), stages 2048 KB into cache,
            // and serves initial 512 KB + 1 MB reads from RAM with 0 RTT and 0 extra decrypt.
            RemoteVideo(mainHttp, StreamInfo("https://example.test/enc-a", key, "1080P"), cache, "ep:enc").use { warmed ->
                warmed.warm(warmHttp)
                assertEquals(listOf("0-2097151"), warmRanges)
                assertTrue(mainRanges.isEmpty())
                assertEquals(2048L * 1024L, warmed.cachedPrefixEnd())

                val t0 = System.nanoTime()
                val first512k = warmed.read(0, 512 * 1024)
                val next1m = warmed.read(512 * 1024L, 1024 * 1024)
                val readMs = (System.nanoTime() - t0) / 1_000_000.0
                assertArrayEquals(expectedPlain.copyOfRange(0, 512 * 1024), first512k)
                assertArrayEquals(expectedPlain.copyOfRange(512 * 1024, 1536 * 1024), next1m)
                assertTrue("Expected 0 HTTP reads on mainHttp for warmed 2048 KB prefix", mainRanges.isEmpty())
                assertEquals(1, warmRanges.size)
                println("BENCH|zero-pause|warm_1rtt_0decrypt_read_2048kb|warmRtts=${warmRanges.size}|readMs=${String.format(java.util.Locale.US, "%.3f", readMs)}")

                // Active reads beyond warmed prefix use mainHttp (repository.http), not warmHttp.
                val tail = warmed.read(2048 * 1024L, 64 * 1024)
                assertArrayEquals(expectedPlain.copyOfRange(2048 * 1024, 2048 * 1024 + 64 * 1024), tail)
                assertEquals(listOf("2097152-2162687"), mainRanges)
                assertEquals(1, warmRanges.size)
            }

            // 2. prepare() on the same MP4 (different signed URL) computes the EXACT SAME 256 KB fingerprint/cacheKey
            // and hits the warm()-staged PlaybackCache with 0 extra network bytes beyond prepare()!
            mainRanges.clear()
            RemoteVideo(mainHttp, StreamInfo("https://example.test/enc-b?token=2", key, "1080P"), cache, "ep:enc").use { prepared ->
                prepared.prepare()
                assertEquals(listOf("0-524287"), mainRanges)
                // Fingerprint parity proven: cachedPrefixEnd() immediately sees the full 2048 KB + 64 KB staged by warm()!
                assertEquals(2048L * 1024L + 64 * 1024L, prepared.cachedPrefixEnd())
                assertArrayEquals(expectedPlain.copyOfRange(1024 * 1024, 1024 * 1024 + 65536), prepared.read(1024 * 1024L, 65536))
                assertEquals(1, mainRanges.size)
            }
        } finally {
            cache.close()
            dir.deleteRecursively()
        }
    }

    @Test fun moovOver256KbRetainsHeaderBytesAndFrontierReadPrefixSavesHalfBytes() {
        // 1. moov > 512 KB (~640 KB header): prepare() retains all header bytes in RAM with 0 redundant fetches.
        val (encryptedBigMoov, plainBigMoov, key) = encryptedLargeMp4(moovExtraPadding = 640 * 1024, totalSize = 3_000_000)
        val headerEnd = MediaCrypto.headerEnd(encryptedBigMoov, encryptedBigMoov.size.toLong())
        assertTrue("Expected moov > 512 KB, got $headerEnd", headerEnd > 640 * 1024)
        var bytesFetched = 0L
        val bigMoovHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            val end = minOf(range[1], encryptedBigMoov.lastIndex)
            val slice = encryptedBigMoov.copyOfRange(range[0], end + 1)
            bytesFetched += slice.size
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                .header("Content-Range", "bytes ${range[0]}-$end/${encryptedBigMoov.size}")
                .body(slice.toResponseBody()).build()
        }.build()
        RemoteVideo(bigMoovHttp, StreamInfo("https://example.test/big-moov", key, "1080P")).use { video ->
            video.prepare()
            val afterPrepareBytes = bytesFetched
            assertEquals(headerEnd.toLong(), afterPrepareBytes)
            // Reading the bytes between 512 KB and headerEnd must fetch 0 redundant bytes!
            val extraLen = headerEnd - 512 * 1024
            assertArrayEquals(plainBigMoov.copyOfRange(512 * 1024, headerEnd), video.read(512 * 1024L, extraLen))
            assertEquals("moov > 512 KB must incur 0 redundant HTTP bytes", afterPrepareBytes, bytesFetched)
            println("BENCH|zero-pause|moov_gt_512kb|headerEnd=$headerEnd|redundantBytes=${bytesFetched - afterPrepareBytes}")
        }

        // 2. Partial cache frontier: 512 KB cached at [2048 KB, 2560 KB), then read(2048 KB, 1 MB) fetches only 512 KB (-50%).
        val data = largeVideo("red", totalBytes = 4 * 1024 * 1024)
        val frontierRanges = mutableListOf<String>()
        var frontierHttpBytes = 0L
        val frontierHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            val end = minOf(range[1], data.lastIndex)
            val slice = data.copyOfRange(range[0], end + 1)
            frontierRanges += "${range[0]}-$end"
            frontierHttpBytes += slice.size
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                .header("Content-Range", "bytes ${range[0]}-$end/${data.size}")
                .body(slice.toResponseBody()).build()
        }.build()
        val dir = Files.createTempDirectory("hongguotv-frontier-test").toFile()
        val cache = PlaybackCache(dir, 16 * 1024 * 1024)
        try {
            RemoteVideo(frontierHttp, StreamInfo("https://example.test/frontier", null, "1080P"), cache, "ep:frontier").use { video ->
                video.warm()
                // Seed a 512 KB partial frontier right after the 2048 KB warm prefix via warmAhead(maxBytes = 512 KB).
                video.warmAhead(frontierHttp, maxBytes = 512 * 1024L, paceMs = 0L)
                assertEquals(2048L * 1024L + 512L * 1024L, video.cachedPrefixEnd())

                frontierHttpBytes = 0L
                frontierRanges.clear()
                val chunk = video.read(2048L * 1024L, 1024 * 1024)
                assertArrayEquals(data.copyOfRange(2048 * 1024, 2048 * 1024 + 1024 * 1024), chunk)
                assertEquals(512L * 1024L, frontierHttpBytes)
                assertEquals(listOf("${2048 * 1024 + 512 * 1024}-${2048 * 1024 + 1024 * 1024 - 1}"), frontierRanges)
                println("BENCH|zero-pause|frontier_read_1mb|fetchedBytes=$frontierHttpBytes|savedPct=50.0")
            }
        } finally {
            cache.close()
            dir.deleteRecursively()
        }
    }

    @Test fun closeAsyncReturnsSubMillisecondAndCancelsInFlight403Refresh() {
        val red = video("red")
        val refreshStarted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/refresh") { exchange ->
            refreshStarted.countDown()
            releaseServer.await(5, TimeUnit.SECONDS)
            runCatching { exchange.close() }
        }
        server.start()
        val refreshClient = OkHttpClient()
        val mediaHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            val resp = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("test")
            if (range[0] > 0) {
                resp.code(403).body(byteArrayOf().toResponseBody()).build()
            } else {
                val end = minOf(range[1], red.lastIndex)
                resp.code(206).header("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                    .body(red.copyOfRange(range[0], end + 1).toResponseBody()).build()
            }
        }.build()
        val closeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val remote = RemoteVideo(
                mediaHttp,
                StreamInfo("https://example.test/expired", null, "1080P"),
                refreshStream = {
                    val req = Request.Builder().url("http://127.0.0.1:${server.address.port}/refresh").build()
                    RequestScope.execute(refreshClient.newCall(req)) {
                        StreamInfo("https://example.test/never", null, "1080P")
                    }
                },
            )
            remote.prepare()
            val readError = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    remote.read(600_000, 128)
                } catch (t: Throwable) {
                    readError.set(t)
                }
            }
            worker.start()
            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            remote.closeAsync(closeExecutor)
            val closeReturnMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("closeAsync() must return non-blocking (< 5ms, target < 1ms), took ${closeReturnMs}ms", closeReturnMs < 5.0)
            println("BENCH|zero-pause|close_async_return|returnMs=${String.format(java.util.Locale.US, "%.3f", closeReturnMs)}")

            worker.join(3_000L)
            assertFalse("In-flight 403 refreshStream must abort promptly on closeAsync()", worker.isAlive)
            assertTrue("Expected IOException from cancelled refresh, got ${readError.get()}", readError.get() is IOException)

            // Verify ContentRepository default OkHttp pool & dispatcher config for concurrent switching.
            val repo = ContentRepository()
            assertEquals(64, repo.http.dispatcher.maxRequests)
            assertEquals(12, repo.http.dispatcher.maxRequestsPerHost)
        } finally {
            releaseServer.countDown()
            closeExecutor.shutdownNow()
            server.stop(0)
            refreshClient.connectionPool.evictAll()
            refreshClient.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun initialPreparePreservesFirst403AcrossCandidateFailureToTriggerStreamRefresh() {
        val red = video("red")
        var refreshes = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = requireNotNull(request.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
            when (request.url.encodedPath) {
                "/expired-cand0" -> response.code(403).body(byteArrayOf().toResponseBody()).build()
                "/broken-cand1" -> response.code(502).body(byteArrayOf().toResponseBody()).build()
                else -> {
                    val end = minOf(range[1], red.lastIndex)
                    response.code(206).header("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                        .body(red.copyOfRange(range[0], end + 1).toResponseBody()).build()
                }
            }
        }.build()
        val stream = StreamInfo(
            "https://example.test/expired-cand0",
            null,
            "1080P",
            listOf(StreamCandidate("https://example.test/broken-cand1", null, "720P")),
        )
        RemoteVideo(
            http,
            stream,
            refreshStream = {
                refreshes++
                StreamInfo("https://example.test/refreshed-1080", null, "1080P")
            },
        ).use { remote ->
            val bytes = remote.read(0, 4096)
            assertArrayEquals(red.copyOf(4096), bytes)
            assertEquals("Sticky 403 from cand0 must trigger refreshStream despite cand1 502", 1, refreshes)
            assertTrue(remote.info.url.endsWith("/refreshed-1080"))
        }
    }

    @Test fun closeDuringPreparePreventsPrefixResurrectionAndPostCloseCacheStaging() {
        val red = video("red")
        val rangeEntered = CountDownLatch(1)
        val releaseRange = CountDownLatch(1)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val range = requireNotNull(request.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            rangeEntered.countDown()
            releaseRange.await(5, TimeUnit.SECONDS)
            val end = minOf(range[1], red.lastIndex)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                .header("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                .body(red.copyOfRange(range[0], end + 1).toResponseBody()).build()
        }.build()
        val dir = Files.createTempDirectory("hongguotv-close-prefix-test").toFile()
        val cache = PlaybackCache(dir, 16 * 1024 * 1024)
        val remote = RemoteVideo(http, StreamInfo("https://example.test/red", null, "1080P"), cache, "ep:close")
        val outcome = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                remote.warm()
            } catch (t: Throwable) {
                outcome.set(t)
            }
        }
        try {
            worker.start()
            assertTrue(rangeEntered.await(3, TimeUnit.SECONDS))
            remote.close()
            releaseRange.countDown()
            worker.join(3_000L)
            assertFalse(worker.isAlive)
            assertTrue("Expected IOException when closed during warm(), got ${outcome.get()}", outcome.get() is IOException)
            assertEquals(0L, remote.cachedPrefixEnd())
            assertEquals(0L, cache.stats().bytes)
        } finally {
            releaseRange.countDown()
            remote.close()
            cache.close()
            dir.deleteRecursively()
        }
    }

    @Test fun fastBackupSwitchSkipsRetrySleepPrepareWarmRefreshOn403AndWarmAheadVerifiesBackupFingerprint() {
        val red = video("red")
        val blue = video("blue")

        // 1. Primary 502 with backup candidate switches after 1 attempt (0 NetworkRetry sleep).
        val hits = mutableListOf<String>()
        val switchHttp = client(
            bytes = { red },
            fail = { req, _ -> req.url.encodedPath == "/primary" },
            reads = hits,
        )
        val fastStream = StreamInfo(
            "https://example.test/primary",
            null,
            "720P",
            listOf(StreamCandidate("https://example.test/backup", null, "720P", codec = "h265", bitrate = 1_500_000, width = 720, height = 1280, size = red.size.toLong())),
            codec = "h265",
            bitrate = 1_500_000,
        )
        val t0 = System.nanoTime()
        RemoteVideo(switchHttp, fastStream).use { rv ->
            rv.prepare()
            assertEquals("Primary must fail over after 1 attempt when backup exists", 1, hits.count { it.startsWith("/primary:") })
            assertTrue(rv.info.url.endsWith("/backup"))
            assertEquals("h265", rv.info.codec)
            assertEquals(1_500_000, rv.info.bitrate)
        }
        val switchMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue("Backup CDN switch must skip multi-second NetworkRetry backoff, took ${switchMs}ms", switchMs < 300.0)

        // 2. Direct prepare() and direct warm() both trigger 403 refreshStream cleanly.
        for (useWarm in listOf(false, true)) {
            var refreshes = 0
            val expiredHttp = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
                val resp = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("test")
                if (req.url.encodedPath == "/expired") {
                    resp.code(403).body(byteArrayOf().toResponseBody()).build()
                } else {
                    val end = minOf(range[1], red.lastIndex)
                    resp.code(206).header("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                        .body(red.copyOfRange(range[0], end + 1).toResponseBody()).build()
                }
            }.build()
            RemoteVideo(
                expiredHttp,
                StreamInfo("https://example.test/expired", null, "1080P"),
                refreshStream = {
                    refreshes++
                    StreamInfo("https://example.test/fresh", null, "1080P")
                },
            ).use { rv ->
                if (useWarm) rv.warm() else rv.prepare()
                assertEquals(1, refreshes)
                assertTrue(rv.info.url.endsWith("/fresh"))
                assertArrayEquals(red.copyOf(4096), rv.read(0, 4096))
            }
        }

        // 3. warmAhead() skips a failing primary (502) and a different-MP4 backup (blue),
        //    verifies fingerprint on identical-MP4 backup (red), and caches clean bytes without poisoning.
        val dir = Files.createTempDirectory("hongguotv-warm-ahead-failover").toFile()
        val cache = PlaybackCache(dir, 16 * 1024 * 1024)
        try {
            val prepHttp = client({ red })
            val warmHttp = client(
                bytes = { req -> if (req.url.encodedPath == "/wrong-mp4") blue else red },
                fail = { req, _ -> req.url.encodedPath == "/primary" },
            )
            val stream = StreamInfo(
                "https://example.test/primary",
                null,
                "720P",
                listOf(
                    StreamCandidate("https://example.test/wrong-mp4", null, "720P"),
                    StreamCandidate("https://example.test/good-backup", null, "720P"),
                ),
            )
            RemoteVideo(prepHttp, stream, cache, "ep:warm-failover").use { rv ->
                rv.prepare()
                assertTrue(rv.warmAhead(warmHttp, maxBytes = red.size.toLong(), paceMs = 0L))
                assertEquals(red.size.toLong(), rv.cachedPrefixEnd())
                assertArrayEquals(red.copyOfRange(600_000, 600_256), rv.read(600_000, 256))
            }
        } finally {
            cache.close()
            dir.deleteRecursively()
        }
    }

    @Test fun midStreamFailoverPreservesPreparedPrefixReconnectsOnceAndSkipsDifferentResolution() {
        val red = largeVideo("red", totalBytes = 3 * 1024 * 1024)
        val blue = largeVideo("blue", totalBytes = 3 * 1024 * 1024)

        // 1. Mid-stream transport drop (GOAWAY/EOF) reconnects once on active candidate with 0 mirror switch & intact RAM prefix.
        var tailAttempts = 0
        val goawayHits = mutableListOf<String>()
        val goawayHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            goawayHits += "${req.url.encodedPath}:${range[0]}-${range[1]}"
            if (req.url.encodedPath == "/primary" && range[0] >= 2 * 1024 * 1024 && ++tailAttempts == 1) {
                throw java.io.EOFException("HTTP/2 GOAWAY")
            }
            val end = minOf(range[1], red.lastIndex)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                .header("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                .body(red.copyOfRange(range[0], end + 1).toResponseBody()).build()
        }.build()
        val mirrorStream = StreamInfo(
            "https://example.test/primary",
            null,
            "1080P",
            listOf(StreamCandidate("https://example.test/backup", null, "1080P")),
        )
        RemoteVideo(goawayHttp, mirrorStream).use { rv ->
            rv.warm()
            val dst = ByteArray(64 * 1024)
            var got = 0
            while (got < dst.size) {
                val n = rv.readInto(2 * 1024 * 1024L + got, dst, got, dst.size - got)
                assertTrue(n > 0)
                got += n
            }
            assertArrayEquals(red.copyOfRange(2 * 1024 * 1024, 2 * 1024 * 1024 + dst.size), dst)
            assertTrue("Single transport drop must reconnect on active candidate without switching mirror", rv.info.url.endsWith("/primary"))
            assertTrue("Backup CDN must never be touched after successful active reconnect", goawayHits.none { it.startsWith("/backup:") })
            // RAM prefix (2 MB) remains intact -> 0 extra HTTP requests when reading from offset 1 MB.
            val hitsBeforeRam = goawayHits.size
            val ramDst = ByteArray(4096)
            assertEquals(4096, rv.readInto(1024 * 1024L, ramDst, 0, ramDst.size))
            assertArrayEquals(red.copyOfRange(1024 * 1024, 1024 * 1024 + 4096), ramDst)
            assertEquals(hitsBeforeRam, goawayHits.size)
        }

        // 2. HTTP 502 mid-stream skips lower-resolution 720P candidate completely, verifies 1080P mirror
        //    via 256 KB fingerprint WITHOUT wiping warmed 2 MB decryptedPrefix, and serves tail cleanly.
        val switchHits = mutableListOf<String>()
        val switchHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            switchHits += "${req.url.encodedPath}:${range[0]}-${range[1]}"
            when {
                req.url.encodedPath == "/primary" && range[0] >= 2 * 1024 * 1024 ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(502).message("502").body(byteArrayOf().toResponseBody()).build()
                req.url.encodedPath == "/lower720" -> {
                    val end = minOf(range[1], blue.lastIndex)
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                        .header("Content-Range", "bytes ${range[0]}-$end/${blue.size}")
                        .body(blue.copyOfRange(range[0], end + 1).toResponseBody()).build()
                }
                else -> {
                    val end = minOf(range[1], red.lastIndex)
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                        .header("Content-Range", "bytes ${range[0]}-$end/${red.size}")
                        .body(red.copyOfRange(range[0], end + 1).toResponseBody()).build()
                }
            }
        }.build()
        val mixedStream = StreamInfo(
            "https://example.test/primary",
            null,
            "1080P",
            listOf(
                StreamCandidate("https://example.test/lower720", null, "720P"),
                StreamCandidate("https://example.test/backup1080", null, "1080P"),
            ),
        )
        RemoteVideo(switchHttp, mixedStream).use { rv ->
            rv.warm()
            val tailBuf = ByteArray(64 * 1024)
            var got = 0
            while (got < tailBuf.size) {
                val n = rv.readInto(2 * 1024 * 1024L + got, tailBuf, got, tailBuf.size - got)
                assertTrue(n > 0)
                got += n
            }
            assertArrayEquals(red.copyOfRange(2 * 1024 * 1024, 2 * 1024 * 1024 + tailBuf.size), tailBuf)
            assertTrue(rv.info.url.endsWith("/backup1080"))
            assertTrue("Mid-stream mirror scan must never probe different-resolution 720P candidate", switchHits.none { it.startsWith("/lower720:") })
            assertTrue("Mirror fingerprint probe must use 256 KB range", switchHits.any { it == "/backup1080:0-262143" })
            // Warmed 2 MB RAM decryptedPrefix must STILL be intact (0 HTTP calls)!
            val hitsBeforeRam = switchHits.size
            val ramBuf = ByteArray(8192)
            assertEquals(8192, rv.readInto(1_500_000L, ramBuf, 0, ramBuf.size))
            assertArrayEquals(red.copyOfRange(1_500_000, 1_508_192), ramBuf)
            assertEquals("Mid-stream mirror switch must never wipe warmed decryptedPrefix", hitsBeforeRam, switchHits.size)
        }
    }

    @Test fun readIntoStreams4MbInOneRttCoalesces512KbCacheRecoversIdleEofAndCancelsOnCloseAsync() {
        val (encrypted, expectedPlain, key) = encryptedLargeMp4(moovExtraPadding = 0, totalSize = 6 * 1024 * 1024, sampleCount = 220)
        val ranges = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            ranges += "${range[0]}-${range[1]}"
            val end = minOf(range[1], encrypted.lastIndex)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                .header("Content-Range", "bytes ${range[0]}-$end/${encrypted.size}")
                .body(encrypted.copyOfRange(range[0], end + 1).toResponseBody()).build()
        }.build()

        val dir = Files.createTempDirectory("hongguotv-readinto-stream").toFile()
        val cache = PlaybackCache(dir, 32 * 1024 * 1024)
        try {
            RemoteVideo(http, StreamInfo("https://example.test/enc6m", key, "1080P"), cache, "ep:enc6m").use { rv ->
                rv.warm()
                assertEquals(listOf("0-2097151"), ranges)

                // 1. First 2 MB read in 64 KB chunks via readInto() -> 0 extra HTTP RTTs!
                val chunk = ByteArray(64 * 1024)
                var pos = 0L
                while (pos < 2L * 1024 * 1024) {
                    val n = rv.readInto(pos, chunk, 0, chunk.size)
                    assertTrue(n > 0)
                    assertArrayEquals(expectedPlain.copyOfRange(pos.toInt(), pos.toInt() + n), chunk.copyOf(n))
                    pos += n
                }
                assertEquals("Warmed 2 MB readInto() must incur 0 extra HTTP RTTs", 1, ranges.size)

                // 2. Next 3 MB (48 x 64 KB = [2 MB..5 MB)) streams in EXACTLY ONE 4 MB Range RTT!
                val targetEnd = 5L * 1024 * 1024
                while (pos < targetEnd) {
                    val want = minOf(chunk.size.toLong(), targetEnd - pos).toInt()
                    val n = rv.readInto(pos, chunk, 0, want)
                    assertTrue(n > 0)
                    assertArrayEquals(expectedPlain.copyOfRange(pos.toInt(), pos.toInt() + n), chunk.copyOf(n))
                    pos += n
                }
                assertEquals("48 x 64 KB reads past 2 MB must open exactly 1 bounded 4 MB Range", 2, ranges.size)
                assertEquals("2097152-6291455", ranges[1])
                // 3 MB coalesced into 512 KB cache chunks -> contiguous prefix reaches 5 MB!
                assertEquals(5L * 1024 * 1024, rv.cachedPrefixEnd())
                // End-of-file returns -1 cleanly.
                assertEquals(-1, rv.readInto(encrypted.size.toLong(), chunk, 0, 16))
            }
            // Wait briefly for async cache writer to flush and verify coalesced segment count (1 warm + 6 x 512 KB = 7, NOT 49!).
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline && cache.stats().bytes < 5L * 1024 * 1024) {
                Thread.sleep(15)
            }
            assertEquals("Expected 1 warm segment + 6 coalesced 512 KB segments", 7, cache.stats().files)
        } finally {
            cache.close()
            dir.deleteRecursively()
        }

        // 3. Mid-window idle socket EOF recovery + closeAsync() cancels active stream immediately.
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var tailReqCount = 0
        val stallEntered = CountDownLatch(1)
        val releaseStall = CountDownLatch(1)
        server.createContext("/eof-recovery") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map(String::toInt)
            val end = minOf(range[1], encrypted.lastIndex)
            val slice = encrypted.copyOfRange(range[0], end + 1)
            exchange.responseHeaders.add("Content-Range", "bytes ${range[0]}-$end/${encrypted.size}")
            exchange.sendResponseHeaders(206, slice.size.toLong())
            if (range[0] >= 2 * 1024 * 1024 && ++tailReqCount == 1) {
                // Write only 128 KB then drop socket abruptly (simulates idle CDN socket drop mid-window).
                runCatching { exchange.responseBody.use { it.write(slice, 0, 128 * 1024) } }
            } else {
                runCatching { exchange.responseBody.use { it.write(slice) } }
            }
            exchange.close()
        }
        server.createContext("/stall") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map(String::toInt)
            val end = minOf(range[1], encrypted.lastIndex)
            val slice = encrypted.copyOfRange(range[0], end + 1)
            exchange.responseHeaders.add("Content-Range", "bytes ${range[0]}-$end/${encrypted.size}")
            if (range[0] == 0) {
                exchange.sendResponseHeaders(206, slice.size.toLong())
                runCatching { exchange.responseBody.use { it.write(slice) } }
            } else {
                exchange.sendResponseHeaders(206, slice.size.toLong())
                // Flush 64 KB then stall indefinitely until client closes socket via closeAsync().
                runCatching {
                    exchange.responseBody.write(slice, 0, 64 * 1024)
                    exchange.responseBody.flush()
                    stallEntered.countDown()
                    releaseStall.await(5, TimeUnit.SECONDS)
                }
            }
            exchange.close()
        }
        server.start()
        val netHttp = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val closeExec = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            // 3a. Mid-window truncated socket recovers silently on next readInto() call!
            RemoteVideo(netHttp, StreamInfo("http://127.0.0.1:${server.address.port}/eof-recovery", key, "1080P")).use { rv ->
                rv.warm()
                val buf = ByteArray(64 * 1024)
                var off = 2 * 1024 * 1024L
                val stop = off + 256 * 1024L
                while (off < stop) {
                    val n = rv.readInto(off, buf, 0, minOf(buf.size.toLong(), stop - off).toInt())
                    assertTrue(n > 0)
                    assertArrayEquals(expectedPlain.copyOfRange(off.toInt(), off.toInt() + n), buf.copyOf(n))
                    off += n
                }
                assertEquals("Mid-window socket drop must silently reconnect once", 2, tailReqCount)
            }

            // 3b. closeAsync() cancels active blocked streaming readInto() cleanly & returns < 5ms.
            val stalled = RemoteVideo(netHttp, StreamInfo("http://127.0.0.1:${server.address.port}/stall", key, "1080P"))
            stalled.warm()
            val buf = ByteArray(64 * 1024)
            var got = 0
            while (got < 64 * 1024) {
                val n = stalled.readInto(2 * 1024 * 1024L + got, buf, got, 64 * 1024 - got)
                assertTrue(n > 0)
                got += n
            }
            assertTrue(stallEntered.await(3, TimeUnit.SECONDS))
            val readErr = AtomicReference<Throwable?>()
            val blockedWorker = Thread {
                try {
                    stalled.readInto(2 * 1024 * 1024L + 64 * 1024, buf, 0, buf.size)
                } catch (t: Throwable) {
                    readErr.set(t)
                }
            }
            blockedWorker.start()
            Thread.sleep(40)
            val t0 = System.nanoTime()
            stalled.closeAsync(closeExec)
            val closeMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("closeAsync() must return non-blocking (< 5ms), took ${closeMs}ms", closeMs < 5.0)
            blockedWorker.join(3_000L)
            assertFalse("Blocked active stream readInto() must abort promptly on closeAsync()", blockedWorker.isAlive)
            assertTrue("Expected IOException from cancelled active stream, got ${readErr.get()}", readErr.get() is IOException)
        } finally {
            releaseStall.countDown()
            closeExec.shutdownNow()
            server.stop(0)
            netHttp.connectionPool.evictAll()
            netHttp.dispatcher.executorService.shutdownNow()
        }
    }

    @Test fun coldPrepareReadIntoStagesSinglePrefixFileDetachStreamReusesZeroPrepareAndTrimRamPrefixServesFromCache() {
        val (encrypted, expectedPlain, key) = encryptedLargeMp4(moovExtraPadding = 0, totalSize = 3 * 1024 * 1024, sampleCount = 100)
        val ranges = java.util.Collections.synchronizedList(mutableListOf<String>())
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val range = requireNotNull(req.header("Range")).removePrefix("bytes=").split('-').map(String::toInt)
            ranges += "${range[0]}-${range[1]}"
            val end = minOf(range[1], encrypted.lastIndex)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("ok")
                .header("Content-Range", "bytes ${range[0]}-$end/${encrypted.size}")
                .body(encrypted.copyOfRange(range[0], end + 1).toResponseBody()).build()
        }.build()

        // 1. Cold prepare() + 64 x 8 KB readInto() produces <= 1 prefix .seg file (zero tiny-.seg flood!).
        val dir1 = Files.createTempDirectory("hongguotv-single-prefix-seg").toFile()
        val cache1 = PlaybackCache(dir1, 16 * 1024 * 1024)
        try {
            RemoteVideo(http, StreamInfo("https://example.test/cold", key, "1080P"), cache1, "ep:cold").use { rv ->
                assertFalse(rv.isReusable())
                rv.prepare()
                assertTrue(rv.isReusable())
                val buf = ByteArray(8 * 1024)
                for (i in 0 until 64) {
                    val off = i * 8 * 1024L
                    val n = rv.readInto(off, buf, 0, buf.size)
                    assertEquals(buf.size, n)
                    assertArrayEquals(expectedPlain.copyOfRange(off.toInt(), off.toInt() + n), buf)
                }
                assertEquals(512L * 1024L, rv.cachedPrefixEnd())
            }
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline && cache1.stats().bytes < 512L * 1024L) {
                Thread.sleep(15)
            }
            assertEquals("Cold prepare() + 64x8KB readInto() must stage exactly 1 prefix .seg file", 1, cache1.stats().files)
            assertEquals(512L * 1024L, cache1.stats().bytes)
        } finally {
            cache1.close()
            dir1.deleteRecursively()
        }

        // 2. detachStreamForReuseAsync() preserves preparedState & decryptedPrefix (0 re-prepare HTTP),
        //    and trimRamPrefix() clears RAM while serving offset 0..2MB from PlaybackCache with 0 HTTP!
        ranges.clear()
        val dir2 = Files.createTempDirectory("hongguotv-reuse-trim").toFile()
        val cache2 = PlaybackCache(dir2, 32 * 1024 * 1024)
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            RemoteVideo(http, StreamInfo("https://example.test/reuse", key, "1080P"), cache2, "ep:reuse").use { rv ->
                rv.warm()
                assertTrue(rv.isReusable())
                assertEquals(listOf("0-2097151"), ranges.toList())

                // Open an ActiveStream past 2 MB, read 64 KB, then detach for player rebuild reuse!
                val tailBuf = ByteArray(64 * 1024)
                var got = 0
                while (got < tailBuf.size) {
                    val n = rv.readInto(2 * 1024 * 1024L + got, tailBuf, got, tailBuf.size - got)
                    assertTrue(n > 0)
                    got += n
                }
                assertArrayEquals(expectedPlain.copyOfRange(2 * 1024 * 1024, 2 * 1024 * 1024 + tailBuf.size), tailBuf)
                assertEquals(2, ranges.size)

                val t0 = System.nanoTime()
                rv.detachStreamForReuseAsync(exec)
                val detachMs = (System.nanoTime() - t0) / 1_000_000.0
                assertTrue("detachStreamForReuseAsync must be non-blocking (< 5ms), took ${detachMs}ms", detachMs < 5.0)
                assertTrue("Detached RemoteVideo must remain reusable", rv.isReusable())

                // Reading from warmed RAM AND from flushed 64 KB cache stage after detach incurs 0 HTTP calls!
                val hitsAfterDetach = ranges.size
                val ramCheck = ByteArray(32 * 1024)
                assertEquals(ramCheck.size, rv.readInto(0L, ramCheck, 0, ramCheck.size))
                assertArrayEquals(expectedPlain.copyOfRange(0, ramCheck.size), ramCheck)
                val flushedCheck = ByteArray(64 * 1024)
                assertEquals(flushedCheck.size, rv.readInto(2 * 1024 * 1024L, flushedCheck, 0, flushedCheck.size))
                assertArrayEquals(expectedPlain.copyOfRange(2 * 1024 * 1024, 2 * 1024 * 1024 + flushedCheck.size), flushedCheck)
                assertEquals("Reuse after detachStreamForReuseAsync must incur 0 re-prepare HTTP", hitsAfterDetach, ranges.size)

                // trimRamPrefix() frees RAM prefix while still serving byte 0..128KB seamlessly from PlaybackCache with 0 HTTP!
                rv.trimRamPrefix()
                val afterTrimBuf = ByteArray(128 * 1024)
                var trimGot = 0
                while (trimGot < afterTrimBuf.size) {
                    val n = rv.readInto(trimGot.toLong(), afterTrimBuf, trimGot, afterTrimBuf.size - trimGot)
                    assertTrue(n > 0)
                    trimGot += n
                }
                assertArrayEquals(expectedPlain.copyOfRange(0, afterTrimBuf.size), afterTrimBuf)
                assertEquals("trimRamPrefix() must serve seamlessly from PlaybackCache with 0 HTTP", hitsAfterDetach, ranges.size)
            }
        } finally {
            exec.shutdownNow()
            cache2.close()
            dir2.deleteRecursively()
        }
    }
}
