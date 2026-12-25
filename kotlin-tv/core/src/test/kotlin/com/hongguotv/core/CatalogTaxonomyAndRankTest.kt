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

class CatalogTaxonomyAndRankTest {
    private fun repository(respond: (Request) -> String) = ContentRepository(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(respond(chain.request()).toResponseBody())
                .build()
        }.build(),
        playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("12345", "67890") },
    )

    private fun rankContent(
        seriesId: String,
        title: String,
        rank: Int,
        heat: String,
        pageNum: Int = 1,
        totalPages: Int = 3,
        isSuccess: Boolean = true,
    ): JSONObject = JSONObject()
        .put("isSuccess", isSuccess)
        .put(
            "rankList",
            JSONArray().put(
                JSONObject()
                    .put("seriesId", seriesId)
                    .put("title", title)
                    .put("cover", "https:\\u002F\\u002Fexample.com\\u002F$seriesId.jpg")
                    .put("description", "$title 简介")
                    .put("episodeCount", 68)
                    .put("rank", rank)
                    .put("heatText", heat)
                    .put("tags", JSONArray(listOf("玄幻", "逆袭"))),
            ),
        )
        .put("pagination", JSONObject().put("pageNum", pageNum).put("totalPages", totalPages))

    private fun inlineRankHtml(
        board: RankBoard,
        content: Any,
        rankKey: String = board.rankKey,
        pageNum: Int = 1,
        updatedText: String = "今日已更新",
    ): String {
        val route = JSONObject()
            .put("rankKey", rankKey)
            .put("pageNum", pageNum)
            .put("updatedText", updatedText)
            .put("content", content)
        val router = JSONObject().put("loaderData", JSONObject().put(board.routeKey, route))
        return "<!doctype html><html><body><script>window._ROUTER_DATA=$router;</script></body></html>"
    }

    @Test
    fun taxonomyCoversAllNineteenBoardsAndDefaultCategories() {
        assertEquals(19, CatalogTaxonomy.rankBoards.size)
        assertEquals(19, CatalogTaxonomy.rankBoards.map { it.slug }.distinct().size)
        assertEquals(19, CatalogTaxonomy.rankBoards.map { it.rankKey }.distinct().size)
        assertEquals(19, CatalogTaxonomy.rankBoards.map { it.routeKey }.distinct().size)
        assertEquals(6, CatalogTaxonomy.boardsFor(RankGroup.ALL).size)
        assertEquals(5, CatalogTaxonomy.boardsFor(RankGroup.REAL).size)
        assertEquals(3, CatalogTaxonomy.boardsFor(RankGroup.COMIC).size)
        assertEquals(5, CatalogTaxonomy.boardsFor(RankGroup.AI).size)

        assertEquals(CatalogTaxonomy.DEFAULT_COMIC_RANK, CatalogTaxonomy.defaultBoard(ContentType.COMIC))
        assertEquals(CatalogTaxonomy.DEFAULT_SHORT_RANK, CatalogTaxonomy.defaultBoard(ContentType.SHORT))
        assertEquals("rank_hot-comic-drama/page", CatalogTaxonomy.DEFAULT_COMIC_RANK.routeKey)
        assertEquals("/rank/hot-comic-drama", CatalogTaxonomy.DEFAULT_COMIC_RANK.path)
        assertEquals("rank_hot-drama/page", CatalogTaxonomy.DEFAULT_SHORT_RANK.routeKey)
        assertEquals("/rank/hot-drama", CatalogTaxonomy.DEFAULT_SHORT_RANK.path)

        assertEquals(CategoryLibrary.COMIC, CategoryLibrary.fromContentType(ContentType.COMIC))
        assertEquals(CategoryLibrary.REAL, CategoryLibrary.fromContentType(ContentType.SHORT))

        val realDefaults = CatalogTaxonomy.defaultCategories(CategoryLibrary.REAL)
        val comicDefaults = CatalogTaxonomy.defaultCategories(CategoryLibrary.COMIC)
        val aiDefaults = CatalogTaxonomy.defaultCategories(CategoryLibrary.AI)
        assertEquals(25, realDefaults.size)
        assertEquals(25, realDefaults.map { it.slug }.distinct().size)
        assertEquals(CatalogCategory("romance", "爱情"), realDefaults.first())
        assertEquals(CatalogCategory("adventure", "冒险"), realDefaults.last())
        assertEquals(25, comicDefaults.size)
        assertEquals(CatalogCategory("fantasy", "玄幻"), comicDefaults.first())
        assertEquals(CatalogCategory("magic-fantasy", "魔幻"), comicDefaults.last())
        assertEquals(comicDefaults, aiDefaults)
    }

    @Test
    fun inlineRouterDataRankingParsesMultipleOfficialBoards() {
        val targetSlugs = listOf(
            "hot-drama",
            "hot-real-drama",
            "new-comic-drama",
            "hot-ai-drama",
            "prestige-drama",
        )
        val boards = targetSlugs.map { slug ->
            CatalogTaxonomy.rankBoards.single { it.slug == slug }
        }
        val visited = mutableListOf<String>()
        val repo = repository { request ->
            visited += "${request.url.encodedPath}?page=${request.url.queryParameter("page")}"
            val slug = request.url.encodedPath.removePrefix("/rank/")
            val page = request.url.queryParameter("page")!!.toInt()
            val board = boards.single { it.slug == slug }
            val idx = targetSlugs.indexOf(slug) + 1
            val payload = rankContent(
                seriesId = "750000000000000000$idx",
                title = "${board.title}冠军",
                rank = idx,
                heat = "${idx * 1200}万热度",
                pageNum = page,
                totalPages = 4,
            )
            // Exercise both direct JSONObject inline content and JSON String inline content.
            val contentValue: Any = if (idx % 2 == 0) payload.toString() else payload
            inlineRankHtml(board, contentValue, pageNum = page, updatedText = "2026年更新-$idx")
        }

        boards.forEachIndexed { i, board ->
            val pageNum = (i % 2) + 1
            val result = repo.ranking(board, pageNum)
            val expectedId = "750000000000000000${i + 1}"
            assertEquals(expectedId, result.items.single().id)
            assertEquals("${board.title}冠军", result.items.single().title)
            assertEquals("https://example.com/$expectedId.jpg", result.items.single().cover)
            assertEquals("全 68 集", result.items.single().badge)
            assertEquals("玄幻 · 逆袭", result.items.single().tags)
            assertTrue(result.hasMore)
            assertNotNull(result.ranking)
            assertEquals(RankPosition(i + 1, "${(i + 1) * 1200}万热度"), result.ranking!!.positions[expectedId])
            assertEquals(4, result.ranking.totalPages)
            assertEquals("2026年更新-${i + 1}", result.ranking.updatedText)
        }
        assertEquals(
            listOf(
                "/rank/hot-drama?page=1",
                "/rank/hot-real-drama?page=2",
                "/rank/new-comic-drama?page=1",
                "/rank/hot-ai-drama?page=2",
                "/rank/prestige-drama?page=1",
            ),
            visited,
        )
    }

    @Test
    fun deferredScriptAndRenderedFallbackSupportNonComicBoards() {
        val aiBoard = CatalogTaxonomy.rankBoards.single { it.slug == "hot-ai-drama" }
        val deferredPayload = rankContent("7600000000000000001", "AI剧流式榜首", 1, "4321万热度", pageNum = 2, totalPages = 2)
        val mergeArgs = JSONArray()
            .put(aiBoard.routeKey)
            .put(
                JSONArray().put(
                    JSONObject()
                        .put("key", "content")
                        .put("routerDataFnName", "p")
                        .put("routerDataFnArgs", JSONArray().put(deferredPayload.toString())),
                ),
            )
            .toString()
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
        val deferredHtml = """
            <script>window._ROUTER_DATA={"loaderData":{"${aiBoard.routeKey}":{"rankKey":"${aiBoard.rankKey}","pageNum":2,"updatedText":"AI榜刚更新"}}};</script>
            <script data-fn-name="mergeLoaderData" data-fn-args="$mergeArgs"></script>
        """.trimIndent()

        val deferredParsed = ComicRank.parse(deferredHtml, 2, aiBoard)
        assertEquals("7600000000000000001", deferredParsed.items.single().id)
        assertEquals(RankPosition(1, "4321万热度"), deferredParsed.ranking!!.positions["7600000000000000001"])
        assertEquals("AI榜刚更新", deferredParsed.ranking.updatedText)
        assertFalse(deferredParsed.hasMore)

        val prestigeBoard = CatalogTaxonomy.rankBoards.single { it.slug == "prestige-drama" }
        val renderedHtml = """
            <script>window._ROUTER_DATA={"loaderData":{"${prestigeBoard.routeKey}":{"rankKey":"${prestigeBoard.rankKey}","pageNum":1,"updatedText":"臻果更新"}}};</script>
            <article aria-labelledby="rank-title-7600000000000000002">
                <span class="badge-number-x">3</span>
                <h2 id="rank-title-7600000000000000002">高分佳作</h2>
                <p class="metrics-x">9.6分</p>
            </article>
            <nav aria-label="榜单分页"><span aria-current="page">1</span><a href="/rank/prestige-drama?page=3">3</a></nav>
        """.trimIndent()
        val renderedParsed = ComicRank.parse(renderedHtml, 1, prestigeBoard)
        assertEquals("高分佳作", renderedParsed.items.single().title)
        assertEquals(RankPosition(3, "9.6分"), renderedParsed.ranking!!.positions["7600000000000000002"])
        assertEquals(3, renderedParsed.ranking.totalPages)
        assertTrue(renderedParsed.hasMore)
    }

    @Test
    fun rankingRejectsMismatchedRankKeyWrongPageNumAndFailedSuccessFlag() {
        val hotReal = CatalogTaxonomy.rankBoards.single { it.slug == "hot-real-drama" }
        val hotAi = CatalogTaxonomy.rankBoards.single { it.slug == "hot-ai-drama" }

        val mismatchedKeyHtml = inlineRankHtml(
            hotReal,
            rankContent("1001", "误配榜单", 1, "100万热度", pageNum = 1, totalPages = 2),
            rankKey = hotAi.rankKey,
        )
        assertThrows(IOException::class.java) { ComicRank.parse(mismatchedKeyHtml, 1, hotReal) }

        val wrongPageHtml = inlineRankHtml(
            hotAi,
            rankContent("1002", "错页榜单", 1, "200万热度", pageNum = 1, totalPages = 3),
            pageNum = 1,
        )
        assertThrows(IOException::class.java) { ComicRank.parse(wrongPageHtml, 2, hotAi) }

        val failedFlagHtml = inlineRankHtml(
            hotAi,
            rankContent("1003", "失败榜单", 1, "300万热度", pageNum = 1, totalPages = 3, isSuccess = false),
        )
        assertThrows(IOException::class.java) { ComicRank.parse(failedFlagHtml, 1, hotAi) }

        val failedFlagOnlyHtml = inlineRankHtml(hotReal, JSONObject().put("isSuccess", false))
        assertThrows(IOException::class.java) { ComicRank.parse(failedFlagOnlyHtml, 1, hotReal) }

        val repo = repository { inlineRankHtml(hotReal, rankContent("1004", "剧", 1, "10万")) }
        assertThrows(IllegalArgumentException::class.java) { repo.ranking(hotReal, 0) }
        assertThrows(IllegalArgumentException::class.java) { repo.ranking(hotReal, MAX_CATALOG_PAGES + 1) }
    }

    @Test
    fun categoryPageBuildsLibraryPathsCapturesSelectorNamesAndKeepsFallbacks() {
        val requests = mutableListOf<String>()
        val repo = repository { request ->
            val pathWithQuery = buildString {
                append(request.url.encodedPath)
                request.url.encodedQuery?.let { append('?').append(it) }
            }
            requests += pathWithQuery
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            val selectors = when {
                request.url.encodedPath.startsWith("/category/ai-drama") -> JSONArray().put(
                    JSONObject().put(
                        "items",
                        JSONArray()
                            .put(JSONObject().put("selector_item_id", "sci-fi").put("show_name", "硬核科幻"))
                            .put(JSONObject().put("selector_item_id", "magic-fantasy").put("show_name", "奇异魔幻"))
                            .put(JSONObject().put("selector_item_id", "sci-fi").put("show_name", "重复忽略"))
                            .put(JSONObject().put("selector_item_id", "BAD_SLUG").put("show_name", "非法slug"))
                            .put(JSONObject().put("selector_item_id", "empty-name").put("show_name", "")),
                    ),
                )
                request.url.encodedPath.startsWith("/category/comic-drama") -> JSONArray().put(
                    JSONObject().put(
                        "items",
                        JSONArray()
                            .put(JSONObject().put("selector_item_id", "fantasy").put("show_name", "玄幻修仙"))
                            .put(JSONObject().put("selector_item_id", "action").put("show_name", "高燃动作")),
                    ),
                )
                else -> JSONArray().put(
                    JSONObject().put(
                        "items",
                        JSONArray()
                            .put(JSONObject().put("selector_item_id", "romance").put("show_name", "精选爱情"))
                            .put(JSONObject().put("selector_item_id", "period").put("show_name", "年代传奇")),
                    ),
                )
            }
            val body = JSONObject().put(
                "loaderData",
                JSONObject().put(
                    "category_\$",
                    JSONObject()
                        .put("selectorList", selectors)
                        .put(
                            "recommendList",
                            JSONArray().put(
                                JSONObject()
                                    .put("series_id", "880000000000000000$page")
                                    .put("series_name", "片库测试剧-$page"),
                            ),
                        )
                        .put("pagination", JSONObject().put("pageNum", page).put("totalPages", 4)),
                ),
            )
            "<script>window._ROUTER_DATA=$body;</script>"
        }

        // Before live responses, fallback defaults are returned for every library.
        assertEquals(CatalogTaxonomy.defaultCategories(CategoryLibrary.REAL), repo.categories(CategoryLibrary.REAL))
        assertEquals(CatalogTaxonomy.defaultCategories(CategoryLibrary.COMIC), repo.categories(CategoryLibrary.COMIC))
        assertEquals(CatalogTaxonomy.defaultCategories(CategoryLibrary.AI), repo.categories(CategoryLibrary.AI))

        val realAll = repo.categoryPage(CategoryLibrary.REAL)
        val realRomanceP2 = repo.categoryPage(CategoryLibrary.REAL, "romance", 2)
        val comicFantasy = repo.categoryPage(CategoryLibrary.COMIC, "fantasy", 1)
        val aiAll = repo.categoryPage(CategoryLibrary.AI)
        val aiSciFiP3 = repo.categoryPage(CategoryLibrary.AI, "sci-fi", 3)
        val shortHome = repo.home(1, ContentType.SHORT)

        assertEquals(
            listOf(
                "/category/real-drama",
                "/category/real-drama/romance?page=2",
                "/category/comic-drama/fantasy",
                "/category/ai-drama",
                "/category/ai-drama/sci-fi?page=3",
                "/category?tab=1&sort_type=1",
            ),
            requests,
        )
        assertTrue(realAll.hasMore)
        assertEquals("8800000000000000002", realRomanceP2.items.single().id)
        assertEquals("8800000000000000001", comicFantasy.items.single().id)
        assertEquals("8800000000000000001", aiAll.items.single().id)
        assertEquals("8800000000000000003", aiSciFiP3.items.single().id)
        assertEquals("8800000000000000001", shortHome.items.single().id)

        assertEquals(
            listOf(CatalogCategory("romance", "精选爱情"), CatalogCategory("period", "年代传奇")),
            repo.categories(CategoryLibrary.REAL),
        )
        assertEquals(
            listOf(CatalogCategory("fantasy", "玄幻修仙"), CatalogCategory("action", "高燃动作")),
            repo.categories(CategoryLibrary.COMIC),
        )
        assertEquals(
            listOf(CatalogCategory("sci-fi", "硬核科幻"), CatalogCategory("magic-fantasy", "奇异魔幻")),
            repo.categories(CategoryLibrary.AI),
        )

        assertThrows(IllegalArgumentException::class.java) { repo.categoryPage(CategoryLibrary.AI, "../bad", 1) }
        assertThrows(IllegalArgumentException::class.java) { repo.categoryPage(CategoryLibrary.REAL, "Romance", 1) }
        assertThrows(IllegalArgumentException::class.java) { repo.categoryPage(CategoryLibrary.COMIC, "a/b", 1) }
        assertThrows(IllegalArgumentException::class.java) { repo.categoryPage(CategoryLibrary.REAL, null, 0) }
    }

    @Test
    fun expandedDiscoveryShelvesPreservesOriginalFiveTopicsAndAddsSixTagClusters() {
        val items = listOf(
            Series("1", "修仙录", tags = "玄幻"),
            Series("2", "大明风华", tags = "古装"),
            Series("3", "都市巅峰", tags = "都市"),
            Series("4", "一见倾心", tags = "爱情"),
            Series("5", "迷雾追踪", tags = "悬疑"),
            Series("6", "岁月如歌", tags = "年代 · 传奇"),
            Series("7", "萌娃当家", tags = "家族 · 萌宝"),
            Series("8", "爆笑校园", tags = "喜剧 · 青春"),
            Series("9", "星际远征", tags = "科幻 · 魔幻"),
            Series("10", "铁血征途", tags = "动作 · 战争"),
            Series("11", "古宅异闻", tags = "恐怖 · 志怪"),
        )

        val channels = DiscoveryShelves.channels(items)
        assertEquals(
            listOf(
                "hot",
                "fantasy",
                "costume",
                "urban",
                "romance",
                "suspense",
                "period",
                "family",
                "comedy",
                "scifi",
                "action",
                "horror",
            ),
            channels.map { it.key },
        )
        assertEquals("年代与传奇", channels.single { it.key == "period" }.title)
        assertEquals("家庭与萌宝", channels.single { it.key == "family" }.title)
        assertEquals("喜剧与青春", channels.single { it.key == "comedy" }.title)
        assertEquals("科幻与奇幻", channels.single { it.key == "scifi" }.title)
        assertEquals("动作与战争", channels.single { it.key == "action" }.title)
        assertEquals("惊悚与志怪", channels.single { it.key == "horror" }.title)

        assertEquals(listOf("6"), channels.single { it.key == "period" }.items.map { it.id })
        assertEquals(listOf("7"), channels.single { it.key == "family" }.items.map { it.id })
        assertEquals(listOf("8"), channels.single { it.key == "comedy" }.items.map { it.id })
        assertEquals(listOf("9"), channels.single { it.key == "scifi" }.items.map { it.id })
        assertEquals(listOf("10"), channels.single { it.key == "action" }.items.map { it.id })
        assertEquals(listOf("11"), channels.single { it.key == "horror" }.items.map { it.id })

        // DiscoveryShelves.from keeps non-overlapping partitioning across shelves.
        val largeCatalog = (1..36).map { idx ->
            val tag = when (idx % 3) {
                0 -> "年代"
                1 -> "科幻"
                else -> "恐怖"
            }
            Series(idx.toString(), "作品 $idx", tags = tag)
        }
        val shelves = DiscoveryShelves.from(largeCatalog)
        val allIds = shelves.flatMap { it.items }.map { it.id }
        assertEquals(36, allIds.size)
        assertEquals(36, allIds.distinct().size)
        assertTrue(shelves.any { it.key == "period" })
        assertTrue(shelves.any { it.key == "scifi" })
        assertTrue(shelves.any { it.key == "horror" })
    }
}
