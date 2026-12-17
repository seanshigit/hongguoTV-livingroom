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
import java.net.SocketException

class DetailFallbackTest {
    private fun repository(respond: (Request) -> String) = ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(respond(chain.request()).toResponseBody()).build()
    }.build())

    private fun payload(): JSONObject {
        val rows=JSONArray(listOf(3,1,2).map { index -> JSONObject().put("vid","${10+index}")
            .put("vid_index",index).put("series_id","42") })
        return JSONObject().put("code",0).put("data",JSONObject().put("42",JSONObject().put("video_data",JSONObject()
            .put("series_id","42").put("series_id_str","42").put("series_title","测试剧集")
            .put("episode_cnt",3).put("video_list",rows))))
    }

    @Test fun websiteConnectionResetFallsBackToSignedDetailAndRestoresEpisodeOrder() {
        var fallbackCalls=0
        val repo=repository { request ->
            if(request.url.host=="hongguoduanju.com") throw SocketException("Connection reset")
            fallbackCalls++
            assertEquals("/novel/player/multi_video_detail/preload/v1",request.url.encodedPath)
            assertEquals("POST",request.method)
            val buffer=okio.Buffer(); request.body!!.writeTo(buffer)
            val body=JSONObject(buffer.readUtf8())
            assertEquals("42",body.getString("series_id")); assertEquals("preload",body.getString("dr_scene"))
            assertNotNull(request.header("x-medusa"))
            payload().toString()
        }
        val result=repo.detail("42")
        assertEquals("42",result.series.id); assertEquals("测试剧集",result.series.title)
        assertEquals(listOf("11","12","13"),result.episodes)
        assertEquals(1,fallbackCalls)
    }

    @Test fun healthyWebsiteDoesNotNeedAnotherSource() {
        val repo=repository { request ->
            assertEquals("hongguoduanju.com",request.url.host)
            """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"42","series_title":"官网剧集","vid_list":["11","12"]}}}};</script>"""
        }
        assertEquals(listOf("11","12"),repo.detail("42").episodes)
    }

    @Test fun websitePreviewUsesTheCompleteOrderedDirectory() {
        val hosts=mutableListOf<String>()
        val repo=repository { request ->
            hosts+=request.url.host
            when (request.url.host) {
                "hongguoduanju.com" -> """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"42","series_title":"官网剧集","episode_cnt":4,"vid_list":["v1_previewA","v1_previewB","v1_previewC"]}}}};</script>"""
                "api5-normal-sinfonlinea.fqnovel.com" -> """{"code":0,"data":{"item_data_list":[{"item_id":"7711774195520130072"}]}}"""
                "api5-normal-sinfonlineb.fqnovel.com" -> {
                    assertEquals("/reading/bookapi/directory/all_items/v/",request.url.encodedPath)
                    assertEquals("42",request.url.queryParameter("book_id"))
                    """{"code":0,"data":{"item_data_list":[{"item_id":7711774195520130072},{"item_id":"12"},{"item_id":"11"},{"item_id":"14"}]}}"""
                }
                else -> error("Unexpected directory host")
            }
        }
        val detail=repo.detail("42")
        assertEquals(listOf("7711774195520130072","12","11","14"),detail.episodes)
        assertEquals("官网剧集",detail.series.title)
        assertEquals(3,hosts.size)
    }

    @Test fun malformedWebsiteDetailAlsoUsesTheCompleteFallback() {
        val repo=repository { request ->
            if(request.url.host=="hongguoduanju.com") """<script>_ROUTER_DATA={"loaderData":{}};</script>"""
            else payload().toString()
        }
        assertEquals(listOf("11","12","13"),repo.detail("42").episodes)
    }

    @Test fun fallbackRejectsWrongSeriesMissingEpisodesAndInvalidOrdering() {
        val cases=listOf<(JSONObject)->Unit>(
            { it.put("code",110001) },
            { it.getJSONObject("data").put("99",it.getJSONObject("data").remove("42")) },
            { it.getJSONObject("data").getJSONObject("42").getJSONObject("video_data").put("series_id","99") },
            { it.getJSONObject("data").getJSONObject("42").getJSONObject("video_data").put("episode_cnt",4) },
            { it.getJSONObject("data").getJSONObject("42").getJSONObject("video_data").getJSONArray("video_list").getJSONObject(0).put("series_id","99") },
            { it.getJSONObject("data").getJSONObject("42").getJSONObject("video_data").getJSONArray("video_list").getJSONObject(0).put("vid_index",2) },
            { it.getJSONObject("data").getJSONObject("42").getJSONObject("video_data").getJSONArray("video_list").getJSONObject(0).put("vid","invalid") },
            { it.getJSONObject("data").getJSONObject("42").getJSONObject("video_data").getJSONArray("video_list").getJSONObject(0).put("vid","11") }
        )
        for(change in cases) {
            val response=payload().also(change)
            val repo=repository { request ->
                if(request.url.host=="hongguoduanju.com") throw SocketException("Connection reset")
                response.toString()
            }
            assertThrows(IOException::class.java) { repo.detail("42") }
        }
    }

    @Test fun blockedWebsiteDetailFallsBackDirectlyToDirectoryAndPreservesSeriesMetadata() {
        val paths=mutableListOf<String>()
        val repo=repository { request ->
            paths+=request.url.encodedPath
            when (request.url.host) {
                "hongguoduanju.com" -> "<html><body>challenge page without router data</body></html>"
                "api5-normal-sinfonlinea.fqnovel.com" -> {
                    assertEquals("/reading/bookapi/directory/all_items/v/",request.url.encodedPath)
                    assertEquals("42",request.url.queryParameter("book_id"))
                    """{"code":0,"data":{"book_id":"42","item_data_list":[{"item_id":"101"},{"item_id":"102"},{"item_id":"103"}]}}"""
                }
                else -> error("Unexpected host: ${request.url.host}")
            }
        }
        val selected=Series("42","已选剧集","https://example.com/c.jpg","全3集","都市","简介")
        val detail=repo.detail(selected)
        assertEquals(selected,detail.series)
        assertEquals(listOf("101","102","103"),detail.episodes)
        assertEquals(listOf("/detail","/reading/bookapi/directory/all_items/v/"),paths)
    }

    @Test fun emptyPreloadDetailFallsBackToDirectory() {
        val repo=repository { request ->
            when {
                request.url.host=="hongguoduanju.com" -> throw SocketException("Connection reset")
                request.url.encodedPath=="/novel/player/multi_video_detail/preload/v1" -> ""
                request.url.encodedPath=="/reading/bookapi/directory/all_items/v/" ->
                    """{"code":0,"data":{"book_id":"42","item_data_list":[{"item_id":"201"},{"item_id":"202"}]}}"""
                else -> error("Unexpected request: ${request.url}")
            }
        }
        val detail=repo.detail(Series("42","测试短剧",badge="全2集"))
        assertEquals("测试短剧",detail.series.title)
        assertEquals(listOf("201","202"),detail.episodes)
    }

    @Test fun blockedWebsiteCircuitBreakerSkipsWebsiteForSubsequentSeriesAndCachesDetails() {
        val requests = mutableListOf<String>()
        val repo = repository { request ->
            requests += "${request.url.host}${request.url.encodedPath}"
            when (request.url.host) {
                "hongguoduanju.com" -> "<html><body>blocked</body></html>"
                "api5-normal-sinfonlinea.fqnovel.com" -> {
                    val bookId = request.url.queryParameter("book_id")
                    """{"code":0,"data":{"book_id":"$bookId","item_data_list":[{"item_id":"${bookId}01"},{"item_id":"${bookId}02"}]}}"""
                }
                else -> error("Unexpected host: ${request.url.host}")
            }
        }
        val first = repo.detail(Series("42", "第一季", badge = "全2集"))
        assertEquals(listOf("4201", "4202"), first.episodes)
        // Re-opening the same series uses the warm cache (0 extra requests).
        val cached = repo.detail(Series("42", "第一季", badge = "全2集"))
        assertEquals(first, cached)
        // Opening a second series within the cooldown window skips the blocked website completely!
        val second = repo.detail(Series("43", "第二季", badge = "全2集"))
        assertEquals(listOf("4301", "4302"), second.episodes)
        assertEquals(
            listOf(
                "hongguoduanju.com/detail",
                "api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/directory/all_items/v/",
                "api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/directory/all_items/v/",
            ),
            requests,
        )
    }

    @Test fun cancelledWebsiteRequestNeverStartsFallback() {
        val scope=RequestScope(); var requests=0
        val repo=repository { requests++; scope.cancel(); throw IOException("cancelled") }
        assertThrows(IOException::class.java) { scope.run { repo.detail("42") } }
        assertEquals(1,requests)
    }
}
