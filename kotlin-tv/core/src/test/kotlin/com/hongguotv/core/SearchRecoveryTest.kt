// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SearchRecoveryTest {
    private class Fixture {
        var now = 1_800_500_000_000L
        var registrations = 0
        val requests = mutableListOf<Request>()
        val session = PlaybackDeviceSession(
            clockNanos = { now * 1_000_000L },
            register = {
                registrations++
                DeviceRegister.Registered(
                    "${333 + registrations}",
                    "444",
                    cookies = mapOf("ttreq" to "anonymous-${registrations}"),
                )
            },
        )
        var respond: (Request) -> Pair<Int, String> = { 444 to "Access Denied" }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val (code, body) = respond(request)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody())
                .build()
        }.build()
        val repo = ContentRepository(http, { now }, session)
        val appRequests get() = requests.filter { it.url.encodedPath == "/reading/bookapi/search/tab/v" }
        val webSearchRequests get() = requests.filter { it.url.encodedPath.startsWith("/api/search/result") }
        val categoryRequests get() = requests.filter { it.url.encodedPath.startsWith("/category") }
    }

    private fun tabResponse(request: Request, more: Boolean = false, empty: Boolean = false): String {
        val type = request.url.queryParameter("tab_type")!!.toInt()
        val offset = request.url.queryParameter("offset")!!.toInt()
        val row = JSONObject().put(
            "video_data",
            JSONArray().put(
                JSONObject()
                    .put("series_id", "${type * 100 + offset}")
                    .put("title", "测试${if (type == 19) "漫剧" else "短剧"}$offset")
            )
        )
        return JSONObject()
            .put("code", 0)
            .put(
                "search_tabs",
                JSONArray().put(
                    JSONObject()
                        .put("tab_type", type)
                        .put("has_more", more)
                        .put("search_id", "session-$type")
                        .put("passback", "cursor-$type-$offset")
                        .put("next_offset", offset + type)
                        .put("data", if (empty) JSONArray() else JSONArray().put(row))
                )
            )
            .toString()
    }

    @Test
    fun registeredAppSearchSendsCookieAndCarriesCursorsAcrossPages() {
        val f = Fixture().apply {
            respond = { request ->
                if (request.url.host == "hongguoduanju.com") 444 to "Access Denied"
                else 200 to tabResponse(request, more = true)
            }
        }
        val catalog = SearchCatalog(
            { keyword, page, type -> f.repo.search(keyword, page, type) },
            { f.now },
            supplement = { keyword, page, type -> f.repo.searchSupplement(keyword, page, type) },
        )
        val first = catalog.page("测试", 1, ContentType.COMIC)
        val second = catalog.page("测试", 2, ContentType.COMIC)
        assertEquals(listOf("1900", "1919", "1938"), first.items.map { it.id })
        assertEquals(listOf("1957", "1976", "1995"), second.items.map { it.id })
        assertTrue(first.hasMore)
        assertEquals("", first.notice)
        assertEquals(1, f.registrations)
        assertEquals(1, f.webSearchRequests.size)
        assertEquals(0, f.categoryRequests.size)
        assertEquals(6, f.appRequests.size)
        for (request in f.appRequests) {
            assertEquals("334", request.url.queryParameter("device_id"))
            assertEquals("444", request.url.queryParameter("iid"))
            assertEquals("72232", request.url.queryParameter("version_code"))
            assertEquals("ttreq=anonymous-1", request.header("Cookie"))
            assertNotNull(request.header("x-medusa"))
            assertNotNull(request.header("x-gorgon"))
        }
        val pageTwo = f.appRequests[1]
        assertEquals("session-19", pageTwo.url.queryParameter("search_id"))
        assertEquals("cursor-19-0", pageTwo.url.queryParameter("passback"))
        assertEquals("19", pageTwo.url.queryParameter("offset"))
        assertEquals("38", f.appRequests[2].url.queryParameter("offset"))
    }

    @Test
    fun emptyAppResponseRefreshesSessionOnceAndRecovers() {
        val f = Fixture()
        f.respond = { request ->
            if (f.appRequests.size == 1) 200 to ""
            else 200 to tabResponse(request, more = false)
        }
        val result = f.repo.search("测试", 1, ContentType.SHORT)
        assertEquals(listOf("1100"), result.items.map { it.id })
        assertEquals(2, f.registrations)
        assertEquals(2, f.appRequests.size)
        assertEquals("335", f.appRequests[1].url.queryParameter("device_id"))
        assertEquals("ttreq=anonymous-2", f.appRequests[1].header("Cookie"))
    }

    @Test
    fun seasonExpansionFallsBackToPrimaryAppSearchWhenWebsiteReturns444() {
        val f = Fixture()
        f.respond = { request ->
            if (request.url.host == "hongguoduanju.com") {
                444 to "Access Denied"
            } else {
                val query = request.url.queryParameter("query").orEmpty()
                val title = if (query.contains("第十五季")) "聚宝仙盆之杂灵根才是真BOSS第十五季" else "聚宝仙盆之杂灵根才是真BOSS第十四季"
                val id = if (query.contains("第十五季")) "15" else "14"
                200 to JSONObject().put(
                    "code",
                    0,
                ).put(
                    "search_tabs",
                    JSONArray().put(
                        JSONObject()
                            .put("tab_type", 19)
                            .put("has_more", false)
                            .put("data", JSONArray().put(JSONObject().put("video_data", JSONArray().put(JSONObject().put("series_id", id).put("title", title)))))
                    )
                ).toString()
            }
        }
        val catalog = SearchCatalog(
            { keyword, page, type -> f.repo.search(keyword, page, type) },
            { f.now },
            supplement = { keyword, page, type -> f.repo.searchSupplement(keyword, page, type) },
        )
        val result = catalog.page("聚宝仙盆第十五季", 1, ContentType.COMIC)
        assertEquals("15", result.items.first().id)
        assertEquals(1, f.webSearchRequests.size)
        assertTrue(f.appRequests.any { it.url.queryParameter("query") == "聚宝仙盆之杂灵根才是真BOSS第十五季" })
    }

    @Test
    fun exhaustedTabStopsWithoutRepeatingRequests() {
        val f = Fixture().apply {
            respond = { request ->
                if (request.url.host == "hongguoduanju.com") 444 to "Access Denied"
                else 200 to tabResponse(request, more = false)
            }
        }
        val first = f.repo.search("测试", 1, ContentType.SHORT)
        assertFalse(first.hasMore)
        val second = f.repo.search("测试", 2, ContentType.SHORT)
        assertTrue(second.items.isEmpty())
        assertFalse(second.hasMore)
        assertEquals(1, f.appRequests.size)
        assertEquals(0, f.webSearchRequests.size)
    }

    @Test
    fun identityRotationInvalidatesPageTwoCursor() {
        val f = Fixture().apply {
            respond = { request -> 200 to tabResponse(request, more = true) }
        }
        f.repo.search("测试", 1, ContentType.COMIC)
        f.session.refresh(f.http, f.session.profile(f.http))
        assertThrows(SearchSessionExpiredException::class.java) {
            f.repo.search("测试", 2, ContentType.COMIC)
        }
        assertEquals(1, f.appRequests.size)
    }

    @Test
    fun directory101104FallsBackAcrossHostsAndReportsClearError() {
        val f = Fixture().apply {
            respond = { request ->
                when (request.url.host) {
                    "hongguoduanju.com" -> 200 to """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"123","series_name":"测试","episode_cnt":2,"vid_list":["1"]}}}};</script>"""
                    "api5-normal-sinfonlinea.fqnovel.com" -> 200 to """{"code":101104,"data":null}"""
                    else -> 200 to """{"code":101104,"data":null}"""
                }
            }
        }
        val error = assertThrows(IOException::class.java) { f.repo.detail("123") }
        val messages = buildString {
            append(error.message)
            error.suppressed.forEach { append(" | ").append(it.message) }
        }
        assertTrue(messages.contains("101104") || messages.contains("暂不可用"))
    }
}
