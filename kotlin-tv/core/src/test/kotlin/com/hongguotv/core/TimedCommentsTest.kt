package com.hongguotv.core

import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TimedCommentsTest {
    @Test fun parsesValidDanmakuFiltersInvalidAndClampsEnd() {
        val raw = JSONObject(
            """
            {
              "code": 0,
              "data": {
                "extra": {"next_query_danmaku_list_time": 65000},
                "common_list_info": {"cursor": "next-cur", "has_more": true},
                "data_list": [
                  {"comment": {"comment_id": "2", "common": {"group_id": "771001", "status": 1, "content": {"text": "太燃了"}}, "expand": {"offset_time": 12000}}},
                  {"comment": {"comment_id": "1", "common": {"group_id": "771001", "status": 1, "content": {"text": "开局高能"}}, "expand": {"offset_time": 3000}}},
                  {"comment": {"comment_id": "1", "common": {"group_id": "771001", "status": 1, "content": {"text": "重复ID"}}, "expand": {"offset_time": 3000}}},
                  {"comment": {"comment_id": "3", "common": {"group_id": "999999", "status": 1, "content": {"text": "错集弹幕"}}, "expand": {"offset_time": 4000}}},
                  {"comment": {"comment_id": "4", "common": {"group_id": "771001", "status": 0, "content": {"text": "已删除"}}, "expand": {"offset_time": 5000}}}
                ]
              }
            }
            """.trimIndent()
        )
        val parsed = TimedComments.parse(raw, "770001", "771001", 0L, 60000L)
        assertEquals(60000L, parsed.getLong("nextMS"))
        assertFalse(parsed.getBoolean("hasMore"))
        assertEquals("", parsed.getString("nextCursor"))
        val items = parsed.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("开局高能", items.getJSONObject(0).getString("text"))
        assertEquals(3000L, items.getJSONObject(0).getLong("timeMS"))
        assertEquals("太燃了", items.getJSONObject(1).getString("text"))
    }

    @Test fun sanitizesControlAndLineSeparatorCharactersWhileKeepingCleanTextFastPath() {
        val raw = JSONObject(
            """
            {
              "code": 0,
              "data": {
                "extra": {"next_query_danmaku_list_time": 60000},
                "data_list": [
                  {"comment": {"comment_id": "10", "common": {"group_id": "771001", "status": 1, "content": {"text": "  干净弹幕  "}}, "expand": {"offset_time": 1000}}},
                  {"comment": {"comment_id": "11", "common": {"group_id": "771001", "status": 1, "content": {"text": "第一行\n第二行\t\u2028第三行\u2029\u007f"}}, "expand": {"offset_time": 2000}}},
                  {"comment": {"comment_id": "12", "common": {"group_id": "771001", "status": 1, "content": {"text": "\u0000\n\u2028"}}, "expand": {"offset_time": 3000}}}
                ]
              }
            }
            """.trimIndent()
        )
        val parsed = TimedComments.parse(raw, "770001", "771001", 0L, 60000L)
        val items = parsed.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("干净弹幕", items.getJSONObject(0).getString("text"))
        assertEquals("第一行 第二行  第三行", items.getJSONObject(1).getString("text"))

        val payload = ByteArray(100) { (it + 1).toByte() }
        assertArrayEquals(payload, readCommentBytes(payload.inputStream(), 100))
        assertEquals(65, readCommentBytes(payload.inputStream(), 64).size)
    }

    @Test fun commentTransportFailsOverAcrossFourHostsStopsOn403AndUsesInjectedClock() {
        val seenHosts = mutableListOf<String>()
        var now = 1_760_000_000_000L
        val validBody = """
            {
              "code": 0,
              "data": {
                "extra": {"next_query_danmaku_list_time": 60000},
                "data_list": [
                  {"comment": {"comment_id": "101", "common": {"group_id": "771001", "status": 1, "content": {"text": "切节点成功"}}, "expand": {"offset_time": 2000}}}
                ]
              }
            }
        """.trimIndent()
        val failoverHttp = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seenHosts += req.url.host
            when (req.url.host) {
                "api5-normal-sinfonlineb.fqnovel.com" -> throw java.net.SocketTimeoutException("b timeout")
                "api5-normal-sinfonlinec.fqnovel.com" -> okhttp3.Response.Builder().request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1).code(503).message("503").body("".toResponseBody()).build()
                "api5-normal-lf.fqnovel.com" -> okhttp3.Response.Builder().request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1).code(502).message("502").body("".toResponseBody()).build()
                "api5-normal-sinfonlinea.fqnovel.com" -> okhttp3.Response.Builder().request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK").body(validBody.toResponseBody()).build()
                else -> error("unexpected host ${req.url.host}")
            }
        }.build()
        val session = PlaybackDeviceSession { DeviceRegister.Registered("111", "222") }
        val comments = TimedComments(http = failoverHttp, playbackSession = session, clock = { now })

        val first = comments.read("770001", "771001", 0L, 60_000L)
        assertEquals("切节点成功", first.getJSONArray("items").getJSONObject(0).getString("text"))
        assertEquals(
            listOf(
                "api5-normal-sinfonlineb.fqnovel.com",
                "api5-normal-sinfonlinec.fqnovel.com",
                "api5-normal-lf.fqnovel.com",
                "api5-normal-sinfonlinea.fqnovel.com",
            ),
            seenHosts,
        )

        // Within 60s TTL -> serves from cache with 0 network calls.
        now += 59_999L
        assertEquals("切节点成功", comments.read("770001", "771001", 0L, 60_000L).getJSONArray("items").getJSONObject(0).getString("text"))
        assertEquals(4, seenHosts.size)

        // At +60s -> expires and hits network again.
        now += 1L
        assertEquals("切节点成功", comments.read("770001", "771001", 0L, 60_000L).getJSONArray("items").getJSONObject(0).getString("text"))
        assertEquals(8, seenHosts.size)

        // Non-transient 403 stops at host #1 without rotating hosts.
        val forbiddenHosts = mutableListOf<String>()
        val forbiddenHttp = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            forbiddenHosts += req.url.host
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(403).message("403").body("".toResponseBody()).build()
        }.build()
        assertThrows(HttpStatusException::class.java) {
            TimedComments(http = forbiddenHttp, playbackSession = session, clock = { now }).read("770001", "771001", 0L, 60_000L)
        }
        assertEquals(listOf("api5-normal-sinfonlineb.fqnovel.com"), forbiddenHosts)
    }
}
