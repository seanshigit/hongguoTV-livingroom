// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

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
import java.io.IOException

class CloudFavoritesTest {
    private val device = VendorConstants.device + mapOf(
        "device_id" to "333",
        "iid" to "444",
        "cdid" to "11111111-2222-3333-4444-555555555555",
    )
    private val session = AccountSession("123456", "测试号", "sessionid=fixture-session", device)

    private fun bodyJson(request: Request): JSONObject {
        val buffer = Buffer()
        request.body!!.writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    private fun client(respond: (Request) -> Pair<Int, String>) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val (code, body) = respond(request)
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("fixture")
            .body(body.toResponseBody())
            .build()
    }.build()

    @Test
    fun readsShelfViaListAndMergesCustomFoldersPreservingLargeIds() {
        val paths = mutableListOf<String>()
        val http = client { request ->
            paths += request.url.encodedPath
            when (request.url.encodedPath) {
                "/passport/account/info/v2/" -> 200 to """{"message":"success","data":{"user_id_str":"123456"}}"""
                "/reading/bookapi/bookshelf/video/list/v1/" -> {
                    assertEquals("123456", request.url.queryParameter("target_user_id"))
                    assertEquals("72232", request.url.queryParameter("version_code"))
                    200 to """{"code":0,"data":{"video_shelf_info":[{"series_id":"7688558312157088793","series_title":"书架剧","collect_time":1700000000,"video_data":{"series_id":"7688558312157088793","title":"书架剧","episode_cnt":24}}]}}"""
                }
                "/reading/distribution/bookshelf_folder/list/v1/" -> {
                    assertEquals("73932", request.url.queryParameter("version_code"))
                    200 to """{"code":0,"data":{"folders":[{"folder_id":7,"folder_name":"都市"}],"has_more":false}}"""
                }
                "/reading/distribution/bookshelf_folder/detail/v1/" -> {
                    assertEquals("7", bodyJson(request).get("folder_id").toString())
                    200 to """{"code":0,"data":{"items":[{"video_detail":{"video_data":{"series_id_str":"7688558312157088793","title":"书架剧","cover":"https://p3-novel.byteimg.com/a.jpg","episode_cnt":24}}},{"video_detail":{"video_data":{"series_id_str":"7688558312157088799","title":"夹内剧","episode_cnt":12}}}],"has_more":false}}"""
                }
                else -> error("unexpected path ${request.url.encodedPath}")
            }
        }
        val favorites = CloudHistoryClient(session, http).readFavorites()
        assertEquals(2, favorites.size)
        val first = favorites.first { it.series.id == "7688558312157088793" }
        assertEquals("都市", first.folderName)
        assertEquals("https://p3-novel.byteimg.com/a.jpg", first.series.cover)
        assertEquals(1700000000_000L, first.collectedAt)
        val second = favorites.first { it.series.id == "7688558312157088799" }
        assertEquals("夹内剧", second.series.title)
        assertEquals("全 12 集", second.series.badge)
        assertEquals("都市", second.folderName)
        assertFalse("/reading/bookapi/bookshelf/video/info/v1/" in paths)
    }

    @Test
    fun fallsBackToInfoAndTreatsNullDataAsEmptyShelf() {
        val paths = mutableListOf<String>()
        val http = client { request ->
            paths += request.url.encodedPath
            when (request.url.encodedPath) {
                "/passport/account/info/v2/" -> 200 to """{"message":"success","data":{"user_id_str":"123456"}}"""
                "/reading/bookapi/bookshelf/video/list/v1/" -> 200 to """{"code":0,"data":null}"""
                "/reading/bookapi/bookshelf/video/info/v1/" -> 200 to """{"code":0,"data":null}"""
                "/reading/distribution/bookshelf_folder/list/v1/" -> 404 to "not found"
                else -> error("unexpected path ${request.url.encodedPath}")
            }
        }
        val favorites = CloudHistoryClient(session, http).readFavorites()
        assertTrue(favorites.isEmpty())
        assertTrue("/reading/bookapi/bookshelf/video/info/v1/" in paths)
    }

    @Test
    fun folderFailureWithEmptyShelfPropagatesNon404Error() {
        val http = client { request ->
            when (request.url.encodedPath) {
                "/passport/account/info/v2/" -> 200 to """{"message":"success","data":{"user_id_str":"123456"}}"""
                "/reading/bookapi/bookshelf/video/list/v1/" -> 200 to """{"code":0,"data":{"video_shelf_info":[]}}"""
                "/reading/bookapi/bookshelf/video/info/v1/" -> 200 to """{"code":0,"data":null}"""
                "/reading/distribution/bookshelf_folder/list/v1/" -> 500 to "server error"
                else -> error("unexpected path ${request.url.encodedPath}")
            }
        }
        assertThrows(IOException::class.java) {
            CloudHistoryClient(session, http).readFavorites()
        }
    }

    @Test
    fun setFavoriteSendsExpectedAddAndRemovePayloads() {
        val requests = mutableListOf<Pair<String, JSONObject>>()
        val http = client { request ->
            when (request.url.encodedPath) {
                "/passport/account/info/v2/" -> 200 to """{"message":"success","data":{"user_id_str":"123456"}}"""
                "/reading/bookapi/bookshelf/video/update/v1/" -> {
                    requests += request.url.queryParameter("version_code")!! to bodyJson(request)
                    200 to """{"code":0}"""
                }
                else -> error("unexpected path")
            }
        }
        val api = CloudHistoryClient(session, http)
        api.setFavorite("7688558312157088793", add = true)
        api.setFavorite("7688558312157088793", add = false)

        assertEquals("73932", requests[0].first)
        val addEntry = requests[0].second.getJSONArray("update_bookshelf_video_list").getJSONObject(0)
        assertEquals("7688558312157088793", addEntry.getString("book_id"))
        assertEquals(0, addEntry.getInt("video_shelf_operate_type"))
        assertTrue(requests[0].second.has("shark_extra"))

        val removeEntry = requests[1].second.getJSONArray("update_bookshelf_video_list").getJSONObject(0)
        assertEquals(1, removeEntry.getInt("video_shelf_operate_type"))
        assertEquals("", removeEntry.getString("group_name"))
    }

    @Test
    fun favoritesStatePreservesPendingToggleAndFiltersByFolder() {
        val state = CloudFavoritesState("123456")
        val s1 = Series("101", "剧一", badge = "全 10 集")
        val s2 = Series("102", "剧二", badge = "全 20 集")
        val s3 = Series("103", "剧三", badge = "全 30 集")
        assertTrue(state.toggle(s3, 1_700_000_000_000L))
        state.replaceRemote(
            listOf(
                CloudFavorite(s1, collectedAt = 1_700_000_000_200L, folderId = "7", folderName = "都市"),
                CloudFavorite(s2, collectedAt = 1_700_000_000_100L),
            )
        )
        assertEquals(listOf("101", "102", "103"), state.series().map { it.id })
        assertEquals(listOf("都市"), state.folders())
        assertTrue(state.hasUnfiled())
        assertEquals(listOf("101"), state.seriesForFolder("都市").map { it.id })
        assertEquals(listOf("102", "103"), state.seriesForFolder(CloudFavoritesState.UNFILED_FOLDER).map { it.id })

        val decoded = CloudFavoritesState.decode("123456", state.encode())
        assertEquals(state.series(), decoded.series())
        assertEquals(state.pending(), decoded.pending())
    }
}
