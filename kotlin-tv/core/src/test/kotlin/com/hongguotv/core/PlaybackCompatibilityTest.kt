// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.zip.GZIPInputStream
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackCompatibilityTest {
    private fun client(reply: (Request) -> String) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            .body(reply(request).toResponseBody()).build()
    }.build()

    private fun row(codec: String, height: Int = 720) = JSONObject()
        .put("main_url", "https://example.test/$codec/$height")
        .put("codec_type", codec).put("vwidth", height).put("vheight", height * 16 / 9)
        .put("encrypt_info", JSONObject().put("encrypt", false))

    private fun model(vararg rows: JSONObject) = JSONObject().put("video_list", JSONArray(rows.toList()))

    private fun response(model: JSONObject, grouped: Boolean = false, id: String = "123", encoded: Boolean = false): String {
        val entry = JSONObject().put("video_model", if (encoded) model.toString() else model)
        val data = JSONObject().put(id, entry)
        return JSONObject().put("code", 0).put("data", if (grouped) JSONObject().put("1004", data) else data).toString()
    }

    @Test fun byteVc2OnlyGetNegotiatesOneV5PostWithTheSameIdentityAndExactGzipBody() {
        var registrations = 0
        val requests = mutableListOf<Request>()
        val session = PlaybackDeviceSession { registrations++; DeviceRegister.Registered("333", "444") }
        val repo = ContentRepository(client { request ->
            requests += request
            if (requests.size == 1) {
                assertEquals("GET", request.method)
                response(model(row("ByteVC2"), row("bvc2", 480)))
            } else {
                assertEquals("POST", request.method)
                assertEquals("api5-normal-lf.fqnovel.com", request.url.host)
                assertEquals("/novel/player/video_model/v1/", request.url.encodedPath)
                for (field in listOf("iid", "device_id", "cdid", "aid", "version_code", "version_name", "channel", "device_type", "os_version")) {
                    assertEquals(field, requests.first().url.queryParameter(field), request.url.queryParameter(field))
                }
                assertNull(request.url.queryParameter("video_id"))
                assertNull(request.url.queryParameter("ts"))
                assertEquals("gzip", request.header("Content-Encoding"))
                assertEquals(requests.first().header("User-Agent"), request.header("User-Agent"))
                assertNull(request.header("x-argus"))
                assertNull(request.header("x-ladon"))
                assertNull(request.header("x-gorgon"))
                val compressed = Buffer().also { request.body!!.writeTo(it) }.readByteArray()
                assertEquals(digest("MD5", compressed).hex().uppercase(), request.header("x-ss-stub"))
                val payload = GZIPInputStream(compressed.inputStream()).use { JSONObject(String(it.readBytes(), Charsets.UTF_8)) }
                assertEquals("123", payload.getString("video_id"))
                assertEquals(4, payload.getInt("device_level"))
                assertEquals(4, payload.getInt("source"))
                assertTrue(payload.getBoolean("need_all_video_definition"))
                assertFalse(payload.getBoolean("need_mp4_align"))
                assertFalse(payload.getBoolean("use_os_player"))
                val timestamp = request.header("x-khronos")!!.toInt()
                assertEquals(5, decode64(request.header("x-medusa")!!).i32(0, true) xor timestamp)
                assertTrue(decode64(request.header("x-helios")!!).size > 16)
                // The actual transmitted URL and body must select the signed V5 branch.
                assertEquals(20, PlaybackV5Signer().hashF13(
                    sm3(request.url.encodedQuery!!.toByteArray(Charsets.UTF_8)), digest("MD5", compressed), timestamp).size)
                response(model(row("bytevc1", 1080), row("h264", 480)), grouped = true, encoded = true)
            }
        }, playbackSession = session)
        val result = repo.stream("123")
        assertEquals("https://example.test/bytevc1/1080", result.url)
        assertEquals("1080P", result.quality)
        assertEquals(listOf("https://example.test/h264/480"), result.alternatives.map { it.url })
        assertEquals(2, requests.size)
        assertEquals(1, registrations)
    }

    @Test fun preloadWithOnlyByteVc2UsesModelVodForCompatibleVideoAndBackup() {
        val requests = mutableListOf<Request>()
        val initial = model(row("ByteVC2")).put("fallback_api",
            """{"fallback_api":"https://example.test/vod?codec_type=4&ticket=opaque"}""")
        val repo = ContentRepository(client { request ->
            requests += request
            when (request.url.encodedPath) {
                "/reading/bookapi/video_tab/multi_video_model/v1/" -> ""
                "/novel/player/video_model/v1/" -> response(initial, grouped = true, encoded = true)
                "/vod" -> {
                    assertEquals("1", request.url.queryParameter("codec_type"))
                    assertEquals("opaque", request.url.queryParameter("ticket"))
                    assertNull(request.header("x-medusa"))
                    assertNull(request.header("Cookie"))
                    val primary = java.util.Base64.getEncoder().encodeToString("https://example.test/hevc/1080".toByteArray())
                    val hevc = row("hevc", 1080).put("main_url", primary)
                        .put("backup_url_1", "https://example.test/hevc-backup/1080")
                    JSONObject().put("video_info", JSONObject().put("data", model(hevc))).toString()
                }
                else -> error("Unexpected request")
            }
        }, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") })
        val stream = repo.stream("123")
        assertEquals("1080P", stream.quality)
        assertEquals("https://example.test/hevc/1080", stream.url)
        assertEquals(listOf("https://example.test/hevc-backup/1080"), stream.alternatives.map { it.url })
        assertEquals(3, requests.size)
    }

    @Test fun aCompatibleGetDoesNotRequestAnotherModel() {
        var requests = 0
        val repo = ContentRepository(client { requests++; response(model(row("bytevc2"), row("h264", 480))) },
            playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") })
        assertEquals("480P", repo.stream("123").quality)
        assertEquals(1, requests)
    }

    @Test fun missingKeysAndInvalidUrlsAreNotMistakenForUnsupportedCodecs() {
        val missingKey = row("h264").apply { remove("encrypt_info") }
        val invalidUrl = model(row("h264")).put("key_seed", "not-a-valid-key-seed")
        val byteVc2MissingKey = row("bytevc2").put("encrypt_info", JSONObject().put("encrypt", true))
        val byteVc2InvalidKey = row("bytevc2").put("spade_a", "invalid-key")
        val byteVc2InvalidUrl = row("bytevc2").put("main_url", "garbage")
        val byteVc2InvalidSeed = model(row("bytevc2")).put("key_seed", "not-a-valid-key-seed")
        val malformedRows = model(row("bytevc2")).apply { getJSONArray("video_list").put("not-a-model") }
        for (playback in listOf(model(missingKey), model(row("bytevc2"), missingKey), invalidUrl,
            model(byteVc2MissingKey), model(byteVc2InvalidKey), model(byteVc2InvalidUrl), byteVc2InvalidSeed, malformedRows)) {
            var requests = 0
            val repo = ContentRepository(client { requests++; response(playback) },
                playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") })
            assertThrows(IOException::class.java) { repo.stream("123") }
            assertEquals(1, requests)
        }
    }

    @Test fun compatibilityProviderRefusalKeepsItsCodeAndDoesNotRotateIdentity() {
        var requests = 0
        var registrations = 0
        val repo = ContentRepository(client {
            if (++requests == 1) response(model(row("bytevc2"))) else """{"code":110001,"message":"not available"}"""
        }, playbackSession = PlaybackDeviceSession { registrations++; DeviceRegister.Registered("333", "444") })
        val error = assertThrows(ProviderPlaybackException::class.java) { repo.stream("123") }
        assertEquals(110001, error.sourceCode)
        assertEquals(2, requests)
        assertEquals(1, registrations)
    }

    @Test fun compatibilityFailureIsBoundedAndNeverSubstitutesAnotherEpisode() {
        val responses = listOf("", "malformed JSON", response(model(row("bytevc2")), grouped = true),
            response(model(), grouped = true), response(model(row("h264")), grouped = true, id = "999"))
        for (reply in responses) {
            var requests = 0
            var registrations = 0
            val repo = ContentRepository(client {
                if (++requests == 1) response(model(row("bytevc2"))) else reply
            }, playbackSession = PlaybackDeviceSession { registrations++; DeviceRegister.Registered("333", "444") })
            val error = assertThrows(IOException::class.java) { repo.stream("123") }
            assertTrue(error.message.orEmpty().isNotBlank())
            assertEquals(if (reply.isEmpty()) 4 else 2, requests)
            assertEquals(1, registrations)
        }
    }

    @Test fun comicInline1080OnlyUnlocksCompatibleVod720ViaCodecType1AndPopulatesMetadata() {
        val vodRequests = mutableListOf<Request>()
        val comicModel = JSONObject()
            .put("fallback_api", """{"fallback_api":"https://example.test/comic-vod?codec_type=4&vid=123"}""")
            .put(
                "video_list",
                JSONObject()
                    .put("video_10", row("bytevc1", 1080).put("bitrate", 2_400_000).put("size", 12_345_678L))
                    .put("video_2", row("bytevc2", 720).put("bitrate", 900_000))
                    .put("video_1", row("bytevc2", 360).put("bitrate", 400_000)),
            )

        // 1. maxQuality = 720 unlocks 720P HEVC from fallback_api?codec_type=1 instead of forcing 1080P.
        val unlockRepo = ContentRepository(client { request ->
            if (request.url.encodedPath == "/comic-vod") {
                vodRequests += request
                assertEquals("1", request.url.queryParameter("codec_type"))
                val vodList = JSONObject()
                    .put("video_2", row("h265", 720).put("bitrate", 1_250_000).put("size", 6_543_210L))
                    .put("video_1", row("h265", 480).put("bitrate", 600_000).put("size", 3_000_000L))
                JSONObject().put("video_info", JSONObject().put("data", JSONObject().put("video_list", vodList))).toString()
            } else {
                response(comicModel)
            }
        }, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") })
        val unlocked = unlockRepo.stream("123", maxQuality = 720)
        assertEquals("720P", unlocked.quality)
        assertEquals("https://example.test/h265/720", unlocked.url)
        assertEquals("h265", unlocked.codec)
        assertEquals(1_250_000, unlocked.bitrate)
        assertEquals(720, unlocked.width)
        assertEquals(1280, unlocked.height)
        assertEquals(6_543_210L, unlocked.size)
        assertEquals(1, vodRequests.size)
        assertEquals("h265", unlocked.alternatives.single().codec)
        assertEquals(600_000, unlocked.alternatives.single().bitrate)

        // 2. If fallback_api fails, gracefully degrades to inline 1080P compatible HEVC with full metadata.
        val fallbackRepo = ContentRepository(client { request ->
            if (request.url.encodedPath == "/comic-vod") throw IOException("vod unavailable")
            response(comicModel)
        }, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") })
        val degraded = fallbackRepo.stream("123", maxQuality = 720)
        assertEquals("1080P（兼容资源）", degraded.quality)
        assertEquals("https://example.test/bytevc1/1080", degraded.url)
        assertEquals("bytevc1", degraded.codec)
        assertEquals(2_400_000, degraded.bitrate)
        assertEquals(1080, degraded.width)
        assertEquals(1920, degraded.height)
        assertEquals(12_345_678L, degraded.size)
    }

    @Test fun emptyGetUsesPreloadWithoutRepeatingTheModelRequest() {
        val paths = mutableListOf<String>()
        val repo = ContentRepository(client { request ->
            paths += request.url.encodedPath
            if (request.method == "GET") "" else response(model(row("bytevc2")))
        }, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") })
        assertThrows(IOException::class.java) { repo.stream("123") }
        assertEquals(listOf("/reading/bookapi/video_tab/multi_video_model/v1/", "/novel/player/video_model/v1/"), paths)
    }

    @Test fun opportunisticCompatibleVodUsesZeroRetryAndFallsBackFastOn502() {
        var vodAttempts = 0
        val comicModel = JSONObject()
            .put("fallback_api", """{"fallback_api":"https://example.test/comic-vod?codec_type=4&vid=123"}""")
            .put(
                "video_list",
                JSONObject()
                    .put("video_2", row("bytevc1", 1080).put("bitrate", 2_200_000))
                    .put("video_1", row("bytevc2", 720).put("bitrate", 900_000)),
            )
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath == "/comic-vod") {
                vodAttempts++
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(502).message("Bad Gateway").body("".toResponseBody()).build()
            } else {
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(response(comicModel).toResponseBody()).build()
            }
        }.build()
        val repo = ContentRepository(http, playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") })
        val t0 = System.nanoTime()
        val stream = repo.stream("123", maxQuality = 720)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertEquals("Opportunistic VOD must NOT retry HTTP 502", 1, vodAttempts)
        assertEquals("1080P（兼容资源）", stream.quality)
        assertEquals("https://example.test/bytevc1/1080", stream.url)
        assertTrue("Opportunistic 502 fallback must not sleep in NetworkRetry, took ${elapsedMs}ms", elapsedMs < 250.0)
    }
}
