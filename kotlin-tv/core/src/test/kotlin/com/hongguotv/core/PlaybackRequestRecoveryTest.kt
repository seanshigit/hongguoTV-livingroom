package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLPeerUnverifiedException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackRequestRecoveryTest {
    private val model = """{"code":0,"data":{"123":{"video_model":{"video_list":[{"main_url":"https://example.test/video","vwidth":720,"vheight":1280,"codec_type":"h264","encrypt_info":{"encrypt":false}}]}}}}"""
    private val session = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") }

    private fun client(reply: (Request) -> String) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            .body(reply(request).toResponseBody()).build()
    }.build()

    @Test
    fun playbackSignsTheCurrentGetWithTheRegisteredIdentity() {
        lateinit var request: Request
        val result = ContentRepository(client { request = it; model }, playbackSession = session).stream("123")
        assertEquals("https://example.test/video", result.url)
        assertEquals("333", request.url.queryParameter("device_id"))
        assertEquals("444", request.url.queryParameter("iid"))
        assertEquals("74732", request.url.queryParameter("manifest_version_code"))
        val timestamp = request.header("x-khronos")
        assertNotNull("playback needs its own signature", timestamp)
        val ticket = request.url.queryParameter("_rticket")!!.toLong()
        assertTrue(ticket >= timestamp!!.toLong() * 1000)
        assertTrue(ticket < timestamp.toLong() * 1000 + 2024)
        assertNull(request.body)
        assertNull(request.header("x-ss-stub"))
        assertTrue(decode64(request.header("x-medusa")!!).size>100)
        assertTrue(decode64(request.header("x-helios")!!).size>16)
        assertNull(request.header("x-argus"))
        assertNull(request.header("x-ladon"))
    }

    @Test
    fun emptyPrimaryResponseTriesCurrentSingleEpisodeEndpoint() {
        val paths = mutableListOf<String>()
        val http = client { request ->
            assertEquals(if (request.method == "GET") "api5-normal-sinfonlineb.fqnovel.com" else "api5-normal-lf.fqnovel.com", request.url.host)
            paths += request.url.encodedPath
            if (request.method == "POST") JSONObject().put("code",0)
                .put("data",JSONObject(model).getJSONObject("data").getJSONObject("123")).toString() else ""
        }
        assertEquals("https://example.test/video", ContentRepository(http, playbackSession = session).stream("123").url)
        assertEquals(listOf("/reading/bookapi/video_tab/multi_video_model/v1/", "/novel/player/video_model/v1/"), paths)
    }

    @Test
    fun emptyOrTransientSingleModelFailsOverAcrossLfSinfonlinecAndReadingHosts() {
        for (failure in listOf(null, SocketTimeoutException("test timeout"))) {
            val requests = mutableListOf<Request>()
            val http = client { request ->
                requests += request
                when (request.url.host) {
                    "api5-normal-sinfonlineb.fqnovel.com" -> ""
                    "api5-normal-lf.fqnovel.com" -> failure?.let { throw it } ?: ""
                    "api5-normal-sinfonlinec.fqnovel.com" -> failure?.let { throw it } ?: ""
                    "reading.snssdk.com" -> model
                    else -> error("unexpected host ${request.url.host}")
                }
            }
            assertEquals("https://example.test/video", ContentRepository(http, playbackSession = session).stream("123").url)
            assertEquals(
                listOf(
                    "api5-normal-sinfonlineb.fqnovel.com",
                    "api5-normal-lf.fqnovel.com",
                    "api5-normal-sinfonlinec.fqnovel.com",
                    "reading.snssdk.com",
                ),
                requests.map { it.url.host },
            )
            val first = requests[1]
            val second = requests[2]
            val fallback = requests[3]
            for (candidate in listOf(second, fallback)) {
                assertEquals("POST", candidate.method)
                assertEquals(first.url.encodedPath, candidate.url.encodedPath)
                assertEquals(first.url.queryParameter("device_id"), candidate.url.queryParameter("device_id"))
                assertEquals(first.url.queryParameter("iid"), candidate.url.queryParameter("iid"))
                assertEquals(first.header("x-ss-stub"), candidate.header("x-ss-stub"))
                assertNotNull(candidate.header("x-ss-stub"))
                assertNotNull(candidate.header("x-medusa"))
            }
        }
    }

    @Test
    fun repeatedEmptyResponsesKeepFallbacksAndRegistrationsBounded() {
        var registrations = 0
        var allowRenewed = true
        val session = PlaybackDeviceSession {
            registrations++
            if (registrations == 1) DeviceRegister.Registered("333", "444")
            else DeviceRegister.Registered("555", "666")
        }
        val requestedDevices = mutableListOf<String?>()
        val http = client { request ->
            val device = request.url.queryParameter("device_id")
            requestedDevices += device
            if (device == "555" && allowRenewed) model else ""
        }
        val repository = ContentRepository(http, playbackSession = session)
        assertEquals("https://example.test/video", repository.stream("123").url)
        assertEquals(listOf("333", "555"), requestedDevices)
        assertEquals(2, registrations)
        allowRenewed = false
        assertThrows(IOException::class.java) { repository.stream("123") }
        assertEquals("at most two registrations per playback", 4, registrations)
        assertEquals(listOf("333", "555", "555", "555", "555", "555"), requestedDevices)
    }

    @Test
    fun transientPrimaryFailuresFailOverDistinctGetHostsThenSwitchToPreloadWithoutRegisteringAgain() {
        for (failure in listOf(SocketTimeoutException("test timeout"), HttpStatusException(503, null, "test 503"))) {
            var registrations = 0
            val identity = PlaybackDeviceSession { registrations++; DeviceRegister.Registered("333", "444") }
            val requests = mutableListOf<Pair<String, String>>()
            val http = client { request ->
                requests += request.method to request.url.host
                assertEquals("333", request.url.queryParameter("device_id"))
                if (request.method == "GET") throw failure
                assertEquals("api5-normal-lf.fqnovel.com", request.url.host)
                model
            }
            assertEquals("https://example.test/video", ContentRepository(http, playbackSession = identity).stream("123").url)
            assertEquals(
                listOf(
                    "GET" to "api5-normal-sinfonlineb.fqnovel.com",
                    "GET" to "api5-normal-sinfonlinea.fqnovel.com",
                    "GET" to "api5-normal-lf.fqnovel.com",
                    "GET" to "api5-normal-hl.fqnovel.com",
                    "POST" to "api5-normal-lf.fqnovel.com",
                ),
                requests,
            )
            assertEquals(1, registrations)
        }
    }

    @Test
    fun transientPrimaryGetFailsOverToSecondaryHostWithoutFallingBackToSingleEpisodePost() {
        var registrations = 0
        val identity = PlaybackDeviceSession { registrations++; DeviceRegister.Registered("333", "444") }
        val hosts = mutableListOf<String>()
        val http = client { request ->
            hosts += "${request.method}:${request.url.host}"
            when (request.url.host) {
                "api5-normal-sinfonlineb.fqnovel.com" -> throw SocketTimeoutException("sinfonlineb timeout")
                "api5-normal-sinfonlinea.fqnovel.com" -> model
                else -> error("unexpected host ${request.url.host}")
            }
        }
        assertEquals("https://example.test/video", ContentRepository(http, playbackSession = identity).stream("123").url)
        assertEquals(
            listOf("GET:api5-normal-sinfonlineb.fqnovel.com", "GET:api5-normal-sinfonlinea.fqnovel.com"),
            hosts,
        )
        assertEquals(1, registrations)
    }

    @Test
    fun modelRequestsHonorRateLimitsRetryAfterAndCertificateErrors() {
        val failures = listOf(HttpStatusException(429, null, "test rate limit"),
            HttpStatusException(503, "60", "test retry-after"), SSLPeerUnverifiedException("test certificate"))
        for (failure in failures) for (method in listOf("GET", "POST")) {
            val requests = mutableListOf<String>()
            val http = client { request ->
                requests += request.method
                if (request.method == method) throw failure
                ""
            }
            assertSame(failure, assertThrows(IOException::class.java) {
                ContentRepository(http, playbackSession = session).stream("123")
            })
            assertEquals(if (method == "GET") listOf("GET") else listOf("GET", "POST"), requests)
        }
    }

    @Test
    fun cancelledPrimaryRequestDoesNotStartPreload() {
        val scope = RequestScope()
        val requests = mutableListOf<String>()
        val http = client { request ->
            requests += request.method
            scope.cancel()
            throw SocketTimeoutException("test cancelled call")
        }
        assertThrows(IOException::class.java) {
            scope.run { ContentRepository(http, playbackSession = session).stream("123") }
        }
        assertEquals(listOf("GET"), requests)
    }

    @Test
    fun emptyModelWithServerBackoffDoesNotSwitchHosts() {
        val requests=mutableListOf<String>()
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            requests+=chain.request().url.host
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").header("Retry-After","30").body("".toResponseBody()).build()
        }.build()
        val error=assertThrows(HttpStatusException::class.java) { ContentRepository(http,playbackSession=session).stream("123") }
        assertEquals("30",error.retryAfter)
        assertEquals(listOf("api5-normal-sinfonlineb.fqnovel.com"),requests)
    }
}
