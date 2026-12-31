// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class PhoneLoginClientTest {
    private fun jsonResp(req: okhttp3.Request, body: String, cookies: List<String> = emptyList()): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        cookies.forEach { builder.addHeader("Set-Cookie", it) }
        return builder.build()
    }

    @Test
    fun formatWireAndXorEncodeMainlandAndOverseasNumbers() {
        assertEquals("13800138000", PhoneLoginClient.format("+86", "138-0013-8000"))
        assertEquals("+886 912345678", PhoneLoginClient.format("+886", "0912-345-678"))
        assertEquals("+852 61234567", PhoneLoginClient.format("852", "06123 4567"))
        // Japan & Korea retain domestic leading 0
        assertEquals("+81 09012345678", PhoneLoginClient.format("+81", "090-1234-5678"))
        assertEquals("+82 01012345678", PhoneLoginClient.format("+82", "010-1234-5678"))
        // Custom country code outside preset list works cleanly
        assertEquals("+1 4155550199", PhoneLoginClient.format("+1", "415-555-0199"))

        assertEquals("+886912 3456 78", PhoneLoginClient.wire("+886 912345678"))
        assertEquals("+8526123 4567", PhoneLoginClient.wire("+852 61234567"))
        assertEquals("+14155550199", PhoneLoginClient.wire("+1 4155550199"))

        val xored = PhoneLoginClient.xorWire("24")
        assertEquals("3731", xored)

        assertThrows(IllegalArgumentException::class.java) { PhoneLoginClient.format("+86", "12345") }
        assertThrows(IllegalArgumentException::class.java) { PhoneLoginClient.format("0", "12345678") }
        assertThrows(IllegalArgumentException::class.java) { PhoneLoginClient.format("+886", "12") }
    }

    @Test
    fun internationalMode4SigningHitsBranch2AndRequiredHeaders() {
        val dev = PassportDevice("1234567890", "9876543210", "11111111-2222-4333-8444-555555555555", "aabbccdd11223344", "22222222-3333-4444-8555-666666666666")
        val body = "account_sdk_source=app&mix_mode=1".toByteArray()
        val stamp = 1_760_000_000_000L
        val (query, headers) = PhoneLoginClient.signInternational(PhoneLoginClient.deviceQuery(dev), body, stamp, SecureRandom())
        assertEquals(2, (PhoneLoginClient.branchIv(query, body, stamp / 1000) and 15) % 3)
        listOf("X-Khronos", "X-SS-Req-Ticket", "X-Argus", "X-Ladon", "X-Helios", "X-Gorgon", "X-TT-Trace-Id", "X-SS-STUB").forEach { key ->
            assertTrue("Missing header $key", headers[key]?.isNotBlank() == true)
        }
        assertFalse("Mode4 must omit X-Medusa", headers.containsKey("X-Medusa"))
        assertTrue(headers["X-Gorgon"]!!.startsWith("8404"))
    }

    @Test
    fun mainlandSendAndVerifyProducesDecodableAccountSession() {
        val seenPaths = mutableListOf<String>()
        var sawDeviceInQuery = false
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seenPaths += req.url.encodedPath
            when (req.url.encodedPath) {
                "/passport/mobile/send_code/v1/" -> {
                    sawDeviceInQuery = req.url.queryParameter("device_id") != null || req.url.queryParameter("iid") != null
                    jsonResp(req, """{"message":"success","data":{"mobile_ticket":"tk-cn-1","retry_time":60}}""")
                }
                "/passport/mobile/sms_login/" -> {
                    jsonResp(
                        req,
                        """{"message":"success","data":{"user_id_str":"987654321","name":"测试影迷"}}""",
                        cookies = listOf("sessionid=sess_cn_ok; Path=/; HttpOnly", "sid_tt=sid_cn_ok; Path=/"),
                    )
                }
                "/passport/account/info/v2/" -> {
                    jsonResp(req, """{"message":"success","data":{"user_id_str":"987654321","screen_name":"红果客厅用户"}}""")
                }
                else -> error("Unexpected path: ${req.url}")
            }
        }.build()

        var now = 1_760_000_000_000L
        val client = PhoneLoginClient(http = http, clock = { now })
        val sent = client.sendCode("+86", "13800138000")
        assertEquals("138****8000", sent.maskedMobile)
        assertEquals(60, sent.retrySeconds)
        assertFalse("Mainland SMS query must omit device_id/iid", sawDeviceInQuery)

        // Cooldown guard prevents immediate resend
        assertThrows(PhoneLoginClient.Failure::class.java) { client.sendCode("+86", "13800138000") }

        val session = client.verifyCode("123456")
        assertEquals("987654321", session.userId)
        assertEquals("红果客厅用户", session.displayName)
        assertTrue(session.cookieHeader.contains("sessionid=sess_cn_ok"))

        // Round-trip AccountSession encode/decode validation (ensures valid uid, cookie, device_id, iid, UUID cdid)
        val decoded = AccountSession.decode(session.encode())
        assertEquals(session.userId, decoded.userId)
        assertEquals(session.displayName, decoded.displayName)
    }

    @Test
    fun overseasTaiwanFlowRegistersDeviceUsesXorWireAndBuildsAccountSession() {
        var persisted: PassportDevice? = null
        var sawXorMobile = false
        var sawMixMode = false
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/service/2/device_register/" -> jsonResp(
                    req,
                    """{"device_id_str":"777111222333","install_id_str":"888111222333","new_user":1}""",
                    cookies = listOf("store-region=tw; Path=/", "ttreq=1\$abc; Path=/"),
                )
                "/passport/mobile/send_code/v1/" -> {
                    val buf = okio.Buffer()
                    req.body?.writeTo(buf)
                    val bodyStr = buf.readUtf8()
                    sawMixMode = bodyStr.contains("mix_mode=1")
                    sawXorMobile = bodyStr.contains("mobile=${PhoneLoginClient.xorWire("+886912 3456 78")}")
                    jsonResp(req, """{"message":"success","data":{"mobile_ticket":"tk-tw-1","retry_time":45}}""")
                }
                "/passport/mobile/sms_login/" -> jsonResp(
                    req,
                    """{"message":"success","data":{"user_id_str":"555666777","name":"海外影迷"}}""",
                    cookies = listOf("sessionid_ss=sess_tw_ok; Path=/; HttpOnly"),
                )
                "/passport/account/info/v2/" -> jsonResp(
                    req,
                    """{"message":"success","data":{"user_id_str":"555666777","name":"台湾用户"}}""",
                )
                else -> error("Unexpected path: ${req.url}")
            }
        }.build()

        val client = PhoneLoginClient(http = http, onIntlDevice = { persisted = it })
        val sent = client.sendCode("+886", "0912345678")
        assertEquals("+886 912****5678", sent.maskedMobile)
        assertEquals(45, sent.retrySeconds)
        assertTrue("Overseas request must send mix_mode=1", sawMixMode)
        assertTrue("Overseas request must XOR-encode grouped wire mobile", sawXorMobile)
        assertNotNull("Overseas passport device must be persisted via callback", persisted)
        assertEquals(persisted, PassportDevice.decode(persisted!!.encode()))

        val session = client.verifyCode("654321")
        assertEquals("555666777", session.userId)
        assertEquals("台湾用户", session.displayName)
        assertTrue(session.cookieHeader.contains("sessionid_ss=sess_tw_ok"))
        val decoded = AccountSession.decode(session.encode())
        assertEquals("555666777", decoded.userId)
    }

    @Test
    fun captchaRejectionAndCodeReplayProtectionSurfaceClearErrors() {
        var step = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            step++
            when (step) {
                1 -> jsonResp(req, """{"message":"error","data":{"error_code":1105,"captcha":"slider"}}""")
                2 -> jsonResp(req, """{"message":"success","data":{"mobile_ticket":"tk-2","retry_time":60}}""")
                else -> jsonResp(req, """{"message":"error","data":{"error_code":1102,"description":"code wrong"}}""")
            }
        }.build()

        val client = PhoneLoginClient(http = http)
        val captchaErr = assertThrows(PhoneLoginClient.Failure::class.java) { client.sendCode("+86", "13900139000") }
        assertTrue(captchaErr.needsWebsite)
        assertTrue(captchaErr.message!!.contains("滑块"))

        client.sendCode("+86", "13900139000")
        val wrongCode = assertThrows(PhoneLoginClient.Failure::class.java) { client.verifyCode("111111") }
        assertTrue(wrongCode.canRetryCode)
        val replay = assertThrows(PhoneLoginClient.Failure::class.java) { client.verifyCode("111111") }
        assertTrue(replay.message!!.contains("已提交过"))
    }

    @Test
    fun perMobileCooldownIsolatesDifferentNumbers() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            jsonResp(chain.request(), """{"message":"success","data":{"mobile_ticket":"tk-m","retry_time":60}}""")
        }.build()
        val client = PhoneLoginClient(http = http, clock = { 1_760_000_000_000L })
        client.sendCode("+86", "13800138000")
        assertThrows(PhoneLoginClient.Failure::class.java) { client.sendCode("+86", "13800138000") }
        // Switching to a different number must NOT be blocked by the first number's cooldown.
        val other = client.sendCode("+86", "13900139000")
        assertEquals("139****9000", other.maskedMobile)
    }

    @Test
    fun transportIoAnd5xxVerifyErrorsRollbackSentAndSubmittedCodeForRetry() {
        var verifyAttempt = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/passport/mobile/send_code/v1/" ->
                    jsonResp(req, """{"message":"success","data":{"mobile_ticket":"tk-r","retry_time":60}}""")
                "/passport/account/info/v2/" ->
                    jsonResp(req, """{"message":"success","data":{"user_id_str":"321654987","name":"重试成功"}}""")
                else -> {
                    verifyAttempt++
                    when {
                        verifyAttempt == 1 -> throw java.io.IOException("network blip")
                        verifyAttempt in 2..6 -> Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(502)
                            .message("Bad Gateway")
                            .body("<html>502 Bad Gateway</html>".toResponseBody("text/html".toMediaType()))
                            .build()
                        else -> jsonResp(
                            req,
                            """{"message":"success","data":{"user_id_str":"321654987","name":"重试成功"}}""",
                            cookies = listOf("sessionid=sess_retry_ok; Path=/"),
                        )
                    }
                }
            }
        }.build()

        val client = PhoneLoginClient(http = http)
        client.sendCode("+86", "13800138001")

        // 1. Transport IOException rolls back sent + submittedCodes so same OTP can be retried.
        assertThrows(java.io.IOException::class.java) { client.verifyCode("654321") }

        // 2. Non-JSON 502 fallthrough across all 5 endpoints sets canRetryCode=true and rolls back OTP.
        val err502 = assertThrows(PhoneLoginClient.Failure::class.java) { client.verifyCode("654321") }
        assertTrue("502 fallthrough must allow retrying the same code", err502.canRetryCode)

        // 3. Third attempt with the exact same OTP succeeds cleanly!
        val session = client.verifyCode("654321")
        assertEquals("321654987", session.userId)
        assertEquals("重试成功", session.displayName)
    }

    @Test
    fun cancelDoesNotBlockBehindInFlightHttpAndPreventsStaleSessionCommit() {
        val verifyEntered = java.util.concurrent.CountDownLatch(1)
        val releaseVerify = java.util.concurrent.CountDownLatch(1)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/passport/mobile/send_code/v1/" ->
                    jsonResp(req, """{"message":"success","data":{"mobile_ticket":"tk-c","retry_time":60}}""")
                "/passport/mobile/sms_login/" -> {
                    verifyEntered.countDown()
                    releaseVerify.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    jsonResp(
                        req,
                        """{"message":"success","data":{"user_id_str":"111222333","name":"旧会话"}}""",
                        cookies = listOf("sessionid=stale_sess; Path=/"),
                    )
                }
                else -> jsonResp(req, """{"message":"success","data":{"user_id_str":"111222333","name":"旧会话"}}""")
            }
        }.build()

        val client = PhoneLoginClient(http = http)
        client.sendCode("+86", "13800138002")

        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val verifyFuture = pool.submit<Result<AccountSession>> { runCatching { client.verifyCode("888888") } }
            assertTrue(verifyEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))

            // cancel() MUST return immediately (< 100 ms) without waiting on the blocked HTTP call.
            val t0 = System.nanoTime()
            client.cancel()
            val cancelMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("cancel() must never block on in-flight HTTP, took ${cancelMs}ms", cancelMs < 100.0)

            releaseVerify.countDown()
            val outcome = verifyFuture.get(3, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue("Cancelled verifyCode must fail instead of emitting stale session", outcome.exceptionOrNull() is java.io.IOException)
        } finally {
            releaseVerify.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun postSessionIdBuildFailureRetriesBuildSessionDirectlyWithoutReplayingSmsCode() {
        var smsLoginCalls = 0
        var infoCalls = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/passport/mobile/send_code/v1/" ->
                    jsonResp(req, """{"message":"success","data":{"mobile_ticket":"tk-p","retry_time":60}}""")
                "/passport/mobile/sms_login/" -> {
                    smsLoginCalls++
                    jsonResp(
                        req,
                        """{"message":"success","data":{}}""",
                        cookies = listOf("sessionid=sess_no_uid; Path=/"),
                    )
                }
                "/passport/account/info/v2/" -> {
                    infoCalls++
                    if (infoCalls == 1) jsonResp(req, """{"message":"error","data":{}}""")
                    else jsonResp(req, """{"message":"success","data":{"user_id_str":"666777888","name":"恢复用户"}}""")
                }
                else -> error("Unexpected path: ${req.url}")
            }
        }.build()

        val client = PhoneLoginClient(http = http)
        client.sendCode("+86", "13800138003")
        // First verifyCode receives sessionid, then buildSession() fails because account/info errored.
        val missingUid = assertThrows(PhoneLoginClient.Failure::class.java) { client.verifyCode("444444") }
        assertTrue("Post-session buildSession failure should allow retrying buildSession", missingUid.canRetryCode)
        assertEquals(1, smsLoginCalls)
        // Retrying verifyCode jumps straight to buildSession() without calling sms_login again!
        val recovered = client.verifyCode("444444")
        assertEquals(1, smsLoginCalls)
        assertEquals(2, infoCalls)
        assertEquals("666777888", recovered.userId)
        assertEquals("恢复用户", recovered.displayName)
        assertTrue(recovered.cookieHeader.contains("sessionid=sess_no_uid"))
    }

    @Test
    fun mainlandCookieForwardingDigitBoundsNoWireTruncationCookieDeletionAndSendErrorPreservation() {
        // 1. Overseas digit bounds enforced in format() and wire() never truncates extra digits.
        assertThrows(IllegalArgumentException::class.java) { PhoneLoginClient.format("+852", "123456789") }
        assertThrows(IllegalArgumentException::class.java) { PhoneLoginClient.format("+852", "1234567") }
        assertThrows(IllegalArgumentException::class.java) { PhoneLoginClient.format("+886", "091234567890") }
        assertEquals("+886912 3456 789 9", PhoneLoginClient.wire("+886 91234567899"))
        assertEquals("+8526123 4567 99", PhoneLoginClient.wire("+852 6123456799"))

        // 2. Mainland +86 forwards cookies from send_code -> sms_login, handles Max-Age=0 deletion,
        //    and failed sendCode() preserves prior active sent/ticket/cookies state.
        var verifyCookieHeader: String? = null
        var sendCount = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/passport/mobile/send_code/v1/" -> {
                    sendCount++
                    if (sendCount == 1) {
                        jsonResp(
                            req,
                            """{"message":"success","data":{"mobile_ticket":"tk-keep","retry_time":60}}""",
                            cookies = listOf("ttreq=cn_jar_1; Path=/", "obsolete=old_val; Path=/"),
                        )
                    } else {
                        // Second sendCode fails with captcha -> must NOT wipe active tk-keep / sent state!
                        jsonResp(req, """{"message":"error","data":{"error_code":1105,"captcha":"slider"}}""")
                    }
                }
                "/passport/mobile/sms_login/" -> {
                    verifyCookieHeader = req.header("Cookie")
                    jsonResp(
                        req,
                        """{"message":"success","data":{"user_id_str":"222333444","name":"大陆用户"}}""",
                        cookies = listOf(
                            "obsolete=; Max-Age=0; Path=/",
                            "sessionid=sess_cn_del; Path=/",
                        ),
                    )
                }
                "/passport/account/info/v2/" ->
                    jsonResp(req, """{"message":"success","data":{"user_id_str":"222333444","name":"大陆用户"}}""")
                else -> error("Unexpected path: ${req.url}")
            }
        }.build()

        val client = PhoneLoginClient(http = http)
        client.sendCode("+86", "13800138009")
        // Failed sendCode on another number must preserve prior active sent/ticket/cookies!
        assertThrows(PhoneLoginClient.Failure::class.java) { client.sendCode("+86", "13900139009") }

        val session = client.verifyCode("123456")
        assertTrue("Mainland +86 verifyCode must forward Cookie header from sendCode", verifyCookieHeader.orEmpty().contains("ttreq=cn_jar_1"))
        assertTrue(session.cookieHeader.contains("sessionid=sess_cn_del"))
        assertFalse("Deleted cookie (Max-Age=0) must be removed from jar", session.cookieHeader.contains("obsolete="))
    }
}
