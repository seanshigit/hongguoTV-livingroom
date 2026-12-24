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
        val padding = ByteArray(512 * 1024) { (it % 239).toByte() }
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
                    assertArrayEquals(bytes.copyOfRange(300000, 300128), it.read(300000, 128))
                }
            }
            assertEquals(1, reads.count { it == "/video:300000" })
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
            assertThrows(IOException::class.java) { it.read(300000, 128) }
            // Failure cannot leave the replacement prepared and usable on a retry.
            assertThrows(IOException::class.java) { it.read(300000, 128) }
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
            assertArrayEquals(red.copyOfRange(300000, 300128), it.read(300000, 128))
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
            assertArrayEquals(red.copyOfRange(300000, 300128), it.read(300000, 128))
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
            assertArrayEquals(red.copyOfRange(300000, 300128), it.read(300000, 128))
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
}
