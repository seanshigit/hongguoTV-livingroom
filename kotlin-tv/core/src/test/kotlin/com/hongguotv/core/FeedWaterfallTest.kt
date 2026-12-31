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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class FeedWaterfallTest {

    private fun repo(
        clock: () -> Long = System::currentTimeMillis,
        registerCount: AtomicInteger? = null,
        respond: (Request, okhttp3.Call) -> String,
    ): ContentRepository {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val body = respond(chain.request(), chain.call())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody())
                    .build()
            }
            .build()
        return ContentRepository(
            http = http,
            clock = clock,
            playbackSession = PlaybackDeviceSession {
                registerCount?.incrementAndGet()
                DeviceRegister.Registered("1234567890", "9876543210")
            },
        )
    }

    private fun categoryHtml(
        page: Int,
        totalPages: Int,
        count: Int = 24,
        idBase: Int = (page - 1) * count,
        ids: List<String>? = null,
        selectors: List<Pair<String, String>> = listOf("romance" to "爱情", "period" to "年代", "comeback" to "逆袭"),
    ): String {
        val rows = JSONArray()
        if (ids != null) {
            ids.forEachIndexed { idx, id ->
                rows.put(
                    JSONObject()
                        .put("series_id", id)
                        .put("series_name", "分类剧 $id")
                        .put("series_cover", "https://example.com/$id.jpg")
                        .put("episode_cnt", 60 + idx)
                        .put("tags", JSONArray(listOf("玄幻", "逆袭")))
                )
            }
        } else {
            for (i in 1..count) {
                val id = (10_000 + idBase + i).toString()
                rows.put(
                    JSONObject()
                        .put("series_id", id)
                        .put("series_name", "分类剧 $id")
                        .put("series_cover", "https://example.com/$id.jpg")
                        .put("episode_cnt", 50 + i)
                        .put("tags", JSONArray(listOf("都市", "爱情")))
                )
            }
        }
        val selectorItems = JSONArray()
        for ((slug, name) in selectors) {
            selectorItems.put(JSONObject().put("selector_item_id", slug).put("show_name", name))
        }
        val section = JSONObject()
            .put("selectorList", JSONArray().put(JSONObject().put("items", selectorItems)))
            .put("recommendList", rows)
            .put("pagination", JSONObject().put("pageNum", page).put("totalPages", totalPages))
        return "<script>_ROUTER_DATA=" +
            JSONObject().put("loaderData", JSONObject().put("category_\$", section)) +
            ";</script>"
    }

    private fun rankHtml(
        board: RankBoard,
        page: Int,
        totalPages: Int,
        entries: List<Triple<String, Int, String>>? = null,
        count: Int = 20,
        updatedText: String = "今日已更新",
    ): String {
        val rows = JSONArray()
        if (entries != null) {
            for ((id, rank, heat) in entries) {
                rows.put(
                    JSONObject()
                        .put("seriesId", id)
                        .put("title", "榜单剧 $id")
                        .put("cover", "https://example.com/r_$id.jpg")
                        .put("episodeCount", 80)
                        .put("rank", rank)
                        .put("heatText", heat)
                        .put("tags", JSONArray(listOf("玄幻")))
                )
            }
        } else {
            for (i in 1..count) {
                val rank = (page - 1) * count + i
                val id = (20_000 + rank).toString()
                rows.put(
                    JSONObject()
                        .put("seriesId", id)
                        .put("title", "榜单剧 $id")
                        .put("cover", "https://example.com/r_$id.jpg")
                        .put("episodeCount", 80)
                        .put("rank", rank)
                        .put("heatText", "${1000 + rank}万热度")
                        .put("tags", JSONArray(listOf("玄幻")))
                )
            }
        }
        val content = JSONObject()
            .put("isSuccess", true)
            .put("rankList", rows)
            .put("pagination", JSONObject().put("pageNum", page).put("totalPages", totalPages))
        val route = JSONObject()
            .put("rankKey", board.rankKey)
            .put("pageNum", page)
            .put("updatedText", updatedText)
            .put("content", content)
        return "<script>_ROUTER_DATA=" +
            JSONObject().put("loaderData", JSONObject().put(board.routeKey, route)) +
            ";</script>"
    }

    @Test
    fun feedCacheRespectsTtlExpiryLruEvictionAndSubTenthMsPeek() {
        var now = 10_000L
        val cache = FeedCache(clock = { now }, capacity = 64, ttlMs = 300_000L)

        // Fill 64 entries.
        for (i in 1..64) {
            cache.put(
                FeedSnapshot(
                    key = "cat:real-drama:k$i",
                    items = listOf(Series("$i", "剧 $i")),
                    loadedPages = 2,
                    totalPages = 10,
                    hasMore = true,
                    updatedAt = now,
                )
            )
        }
        assertEquals(64, cache.size())

        // Touch k1 so it becomes MRU; inserting k65 must evict k2 (true LRU), NOT k1.
        assertNotNull(cache.get("cat:real-drama:k1"))
        cache.put(
            FeedSnapshot(
                key = "cat:real-drama:k65",
                items = listOf(Series("65", "剧 65")),
                loadedPages = 2,
                totalPages = 10,
                hasMore = true,
                updatedAt = now,
            )
        )
        assertEquals(64, cache.size())
        assertNotNull("MRU entry k1 must survive eviction", cache.get("cat:real-drama:k1"))
        assertNull("LRU entry k2 must be evicted", cache.get("cat:real-drama:k2"))
        assertNotNull(cache.get("cat:real-drama:k65"))

        // TTL boundary: valid at +300_000 ms, expired at +300_001 ms.
        now = 10_000L + 300_000L
        assertNotNull(cache.get("cat:real-drama:k1"))
        now = 10_000L + 300_001L
        assertNull("Entry must expire after 300_000 ms TTL", cache.get("cat:real-drama:k1"))

        // Benchmark peekFeed() latency on a warmed ContentRepository (< 0.1 ms target).
        val repository = repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            categoryHtml(page = page, totalPages = 5)
        }
        repository.use { r ->
            val key = FeedKeys.category(CategoryLibrary.REAL, "romance")
            val snap = r.loadWaterfallInitial(key)
            assertEquals(48, snap.items.size)
            repeat(5_000) { assertNotNull(r.peekFeed(key)) }
            val runs = 50_000
            val t0 = System.nanoTime()
            var count = 0
            repeat(runs) { count += r.peekFeed(key)!!.items.size }
            val elapsedNs = System.nanoTime() - t0
            val avgMs = (elapsedNs.toDouble() / runs) / 1_000_000.0
            println(String.format(Locale.US, "BENCH|core|peek_feed_hit|avgMs=%.6f|runs=%d|count=%d", avgMs, runs, count))
            assertTrue("Expected peekFeed < 0.1 ms, got ${avgMs}ms", avgMs < 0.1)
        }
    }

    @Test
    fun singleFlightCoalescesConcurrentRequestsPreservesSurvivingWaiterAndCancelsOnLastExit() {
        val feedPool = Executors.newFixedThreadPool(4)
        val cancelPool = Executors.newSingleThreadExecutor()
        val sf = SingleFlight(feedPool, cancelPool)
        try {
            // 1. Concurrent coalescing: 8 callers -> exactly 1 loader execution.
            val execCount = AtomicInteger(0)
            val gate = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val callers = Executors.newFixedThreadPool(8)
            try {
                val futures = (1..8).map {
                    callers.submit<String> {
                        sf.execute("shared-key") {
                            execCount.incrementAndGet()
                            entered.countDown()
                            assertTrue(gate.await(5, TimeUnit.SECONDS))
                            "ok-value"
                        }
                    }
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                // Wait briefly so all 8 threads join the in-flight key.
                Thread.sleep(60)
                gate.countDown()
                val results = futures.map { it.get(5, TimeUnit.SECONDS) }
                assertTrue(results.all { it == "ok-value" })
                assertEquals("All 8 concurrent waiters must share 1 execution", 1, execCount.get())
                assertEquals(0, sf.activeCount())
            } finally {
                callers.shutdownNow()
            }

            // 2. Cancelling background prewarm MUST NOT abort a joined foreground waiter.
            val loaderEntered = CountDownLatch(1)
            val loaderRelease = CountDownLatch(1)
            val flightWasCancelled = AtomicBoolean(false)
            val prewarmScope = RequestScope()
            val foregroundScope = RequestScope()
            val tPool = Executors.newFixedThreadPool(2)
            try {
                val prewarmFuture = tPool.submit<Result<String>> {
                    runCatching {
                        prewarmScope.run {
                            sf.execute("prewarm-plus-fg") {
                                loaderEntered.countDown()
                                assertTrue(loaderRelease.await(5, TimeUnit.SECONDS))
                                try {
                                    RequestScope.ensureActive()
                                } catch (e: IOException) {
                                    flightWasCancelled.set(true)
                                    throw e
                                }
                                "fg-survived"
                            }
                        }
                    }
                }
                assertTrue(loaderEntered.await(5, TimeUnit.SECONDS))
                val fgFuture = tPool.submit<String> {
                    foregroundScope.run {
                        sf.execute<String>("prewarm-plus-fg") { error("Must join existing flight") }
                    }
                }
                // Give foreground thread a moment to increment waiters -> 2.
                Thread.sleep(60)
                prewarmScope.cancel()
                val prewarmOutcome = prewarmFuture.get(3, TimeUnit.SECONDS)
                assertTrue("Cancelled prewarm waiter must throw IOException", prewarmOutcome.exceptionOrNull() is IOException)
                loaderRelease.countDown()
                assertEquals("fg-survived", fgFuture.get(5, TimeUnit.SECONDS))
                assertFalse("Flight scope must NOT be cancelled while foreground waiter remains", flightWasCancelled.get())
            } finally {
                tPool.shutdownNow()
            }

            // 3. Last waiter cancelling triggers flightScope.cancelAsync and aborts underlying Call.
            val callAttached = CountDownLatch(1)
            val callCancelled = CountDownLatch(1)
            val blockingClient = OkHttpClient.Builder().addInterceptor { chain ->
                val call = chain.call()
                callAttached.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!call.isCanceled() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (call.isCanceled()) {
                    callCancelled.countDown()
                    throw IOException("Canceled")
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("late".toResponseBody())
                    .build()
            }.build()

            val loneScope = RequestScope()
            val lonePool = Executors.newSingleThreadExecutor()
            try {
                val loneFuture = lonePool.submit<Result<String>> {
                    runCatching {
                        loneScope.run {
                            sf.execute("lone-cancel") {
                                val req = Request.Builder().url("https://example.com/slow").build()
                                RequestScope.execute(blockingClient.newCall(req)) { it.body?.string().orEmpty() }
                            }
                        }
                    }
                }
                assertTrue(callAttached.await(5, TimeUnit.SECONDS))
                loneScope.cancel()
                val loneResult = loneFuture.get(3, TimeUnit.SECONDS)
                assertTrue("Waiter must abort with IOException", loneResult.exceptionOrNull() is IOException)
                assertTrue("Last-waiter exit must invoke cancelAsync on underlying OkHttp Call", callCancelled.await(3, TimeUnit.SECONDS))
                assertEquals(0, sf.activeCount())
                // Subsequent call for the same key must succeed cleanly.
                assertEquals("fresh-ok", sf.execute("lone-cancel") { "fresh-ok" })
            } finally {
                lonePool.shutdownNow()
            }
        } finally {
            feedPool.shutdownNow()
            cancelPool.shutdownNow()
        }
    }

    @Test
    fun loadWaterfallInitialFetchesP1AndP2InParallelAndHandlesSinglePageAndP2Failure() {
        // 1. Parallel p1 + p2 verified deterministically with CyclicBarrier(2) -> 48 unique category items in 1 RTT.
        val barrier = CyclicBarrier(2)
        val hits = ConcurrentHashMap<Int, AtomicInteger>()
        repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            hits.computeIfAbsent(page) { AtomicInteger() }.incrementAndGet()
            if (page == 1 || page == 2) {
                barrier.await(5, TimeUnit.SECONDS)
                Thread.sleep(80)
            }
            categoryHtml(page = page, totalPages = 10, count = 24)
        }.use { r ->
            val key = FeedKeys.category(CategoryLibrary.REAL, "romance")
            val t0 = System.nanoTime()
            val snap = r.loadWaterfallInitial(key)
            val wallMs = (System.nanoTime() - t0) / 1_000_000.0
            println(String.format(Locale.US, "BENCH|core|waterfall_cat_p1p2_parallel|wallMs=%.2f|items=%d", wallMs, snap.items.size))
            assertEquals(48, snap.items.size)
            assertEquals(48, snap.items.map { it.id }.toSet().size)
            assertEquals(2, snap.loadedPages)
            assertEquals(10, snap.totalPages)
            assertTrue(snap.hasMore)
            assertEquals(1, hits[1]?.get())
            assertEquals(1, hits[2]?.get())
            // Cached revisit returns immediately with 0 extra HTTP hits.
            val cached = r.loadWaterfallInitial(key)
            assertSame(snap, cached)
            assertEquals(1, hits[1]?.get())
            assertEquals(1, hits[2]?.get())
        }

        // 2. totalPages == 1 cancels p2's waiter immediately and returns p1 (loadedPages = 1, hasMore = false).
        val p2Cancelled = CountDownLatch(1)
        val p2Started = CountDownLatch(1)
        repo { request, call ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            if (page == 2) {
                p2Started.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!call.isCanceled() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (call.isCanceled()) {
                    p2Cancelled.countDown()
                    throw IOException("Canceled")
                }
            }
            categoryHtml(page = 1, totalPages = 1, count = 18)
        }.use { r ->
            val key = FeedKeys.category(CategoryLibrary.REAL, "horror")
            val snap = r.loadWaterfallInitial(key)
            assertEquals(18, snap.items.size)
            assertEquals(1, snap.loadedPages)
            assertEquals(1, snap.totalPages)
            assertFalse(snap.hasMore)
            if (p2Started.await(100, TimeUnit.MILLISECONDS)) {
                assertTrue("p2 call must be cancelled when p1 reports totalPages == 1", p2Cancelled.await(3, TimeUnit.SECONDS))
            }
        }

        // 3. p2 failure degrades silently to p1 without failing the feed.
        repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            if (page == 2) throw IOException("transient p2 error")
            categoryHtml(page = 1, totalPages = 5, count = 24)
        }.use { r ->
            val key = FeedKeys.category(CategoryLibrary.COMIC, "fantasy")
            val snap = r.loadWaterfallInitial(key)
            assertEquals(24, snap.items.size)
            assertEquals(1, snap.loadedPages)
            assertEquals(5, snap.totalPages)
            assertTrue(snap.hasMore)
        }

        // 4. p2 returning 0 new unique IDs degrades cleanly to p1 with hasMore = false.
        val dupIds = (1..24).map { (50_000 + it).toString() }
        repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            categoryHtml(page = page, totalPages = 5, ids = dupIds)
        }.use { r ->
            val key = FeedKeys.category(CategoryLibrary.AI, "sci-fi")
            val snap = r.loadWaterfallInitial(key)
            assertEquals(24, snap.items.size)
            assertEquals(1, snap.loadedPages)
            assertFalse("Duplicate p2 must stop pagination cleanly", snap.hasMore)
        }
    }

    @Test
    fun loadWaterfallMoreDedupsMergesRankingPreservingEarlierRanksAndConsumesPrefetchedSliceInSubTenthMs() {
        val board = CatalogTaxonomy.DEFAULT_COMIC_RANK
        val pageHits = ConcurrentHashMap<Int, AtomicInteger>()
        val page3Ready = CountDownLatch(1)

        repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            pageHits.computeIfAbsent(page) { AtomicInteger() }.incrementAndGet()
            val html = when (page) {
                1 -> rankHtml(
                    board, 1, 4,
                    entries = (1..20).map { i -> Triple((30_000 + i).toString(), i, "${2000 - i}万热度") },
                    updatedText = "上午已更新",
                )
                2 -> rankHtml(
                    board, 2, 4,
                    // Overlap ID 30020 with conflicting rank 99 -> p1 rank 20 MUST win!
                    entries = listOf(Triple("30020", 99, "1万热度")) +
                        (21..40).map { i -> Triple((30_000 + i).toString(), i, "${2000 - i}万热度") },
                    updatedText = "下午已更新",
                )
                3 -> {
                    // Overlap ID 30040 with conflicting rank 88 -> p2 rank 40 MUST win!
                    val body = rankHtml(
                        board, 3, 4,
                        entries = listOf(Triple("30040", 88, "2万热度")) +
                            (41..60).map { i -> Triple((30_000 + i).toString(), i, "${2000 - i}万热度") },
                    )
                    body
                }
                else -> rankHtml(
                    board, 4, 4,
                    // All duplicates on page 4 -> must set hasMore = false!
                    entries = (41..60).map { i -> Triple((30_000 + i).toString(), i + 100, "1万热度") },
                )
            }
            if (page == 3) page3Ready.countDown()
            html
        }.use { r ->
            val key = FeedKeys.ranking(board)
            val initial = r.loadWaterfallInitial(key)
            assertEquals(40, initial.items.size)
            assertEquals(2, initial.loadedPages)
            assertEquals(4, initial.totalPages)
            assertTrue(initial.hasMore)
            assertEquals("上午已更新", initial.ranking?.updatedText)
            assertEquals(RankPosition(20, "1980万热度"), initial.ranking?.positions?.get("30020"))
            assertEquals(RankPosition(40, "1960万热度"), initial.ranking?.positions?.get("30040"))

            // Wait deterministically for background prefetchNextSlice(key) to populate sliceCache for page 3.
            assertTrue("Background prefetch for p3 should run automatically", page3Ready.await(5, TimeUnit.SECONDS))
            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!r.hasPrefetchedSlice(key, 3) && System.nanoTime() < waitDeadline) {
                Thread.sleep(2)
            }
            assertTrue("sliceCache must contain prefetched p3", r.hasPrefetchedSlice(key, 3))

            val hitsBeforeMore = pageHits[3]?.get() ?: 0
            assertEquals(1, hitsBeforeMore)

            val t0 = System.nanoTime()
            val afterP3 = r.loadWaterfallMore(key)
            val hitMs = (System.nanoTime() - t0) / 1_000_000.0
            println(String.format(Locale.US, "BENCH|core|waterfall_more_prefetched_hit|wallMs=%.4f|items=%d", hitMs, afterP3.items.size))

            assertEquals("loadWaterfallMore must consume prefetched p3 with 0 extra HTTP requests", 1, pageHits[3]?.get())
            assertEquals(60, afterP3.items.size)
            assertEquals(60, afterP3.items.map { it.id }.toSet().size)
            assertEquals(3, afterP3.loadedPages)
            assertTrue(afterP3.hasMore)
            assertEquals("Earlier p2 rank must be preserved on tie", RankPosition(40, "1960万热度"), afterP3.ranking?.positions?.get("30040"))
            assertEquals(RankPosition(60, "1940万热度"), afterP3.ranking?.positions?.get("30060"))
            assertTrue("Prefetched loadWaterfallMore should be < 5 ms even cold on JVM, got ${hitMs}ms", hitMs < 5.0)

            // Page 4 returns 0 new unique IDs -> hasMore must flip to false.
            val afterP4 = r.loadWaterfallMore(key)
            assertEquals(60, afterP4.items.size)
            assertFalse("Zero new unique IDs must terminate waterfall", afterP4.hasMore)
        }

        // Steady-state warmed benchmark for prefetched slice consumption (< 0.1 ms target).
        val warmPageHits = ConcurrentHashMap<Int, AtomicInteger>()
        repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            warmPageHits.computeIfAbsent(page) { AtomicInteger() }.incrementAndGet()
            categoryHtml(page = page, totalPages = 80, count = 24)
        }.use { r ->
            val key = FeedKeys.category(CategoryLibrary.REAL, "urban")
            r.loadWaterfallInitial(key)
            val samples = ArrayList<Long>()
            for (expectedPage in 3..60) {
                val waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!r.hasPrefetchedSlice(key, expectedPage) && System.nanoTime() < waitEnd) {
                    Thread.sleep(1)
                }
                assertTrue("Expected p$expectedPage prefetched in sliceCache", r.hasPrefetchedSlice(key, expectedPage))
                val t0 = System.nanoTime()
                val snap = r.loadWaterfallMore(key)
                val dt = System.nanoTime() - t0
                assertEquals(expectedPage, snap.loadedPages)
                assertEquals("Prefetched page $expectedPage must be fetched once total", 1, warmPageHits[expectedPage]?.get())
                if (expectedPage >= 31) samples += dt
            }
            samples.sort()
            val medianMs = samples[samples.size / 2] / 1_000_000.0
            val avgMs = (samples.sum().toDouble() / samples.size) / 1_000_000.0
            println(String.format(Locale.US, "BENCH|core|waterfall_more_prefetched_warm|medianMs=%.5f|avgMs=%.5f|samples=%d", medianMs, avgMs, samples.size))
            assertTrue("Expected median prefetched loadWaterfallMore < 0.1 ms, got median=${medianMs}ms avg=${avgMs}ms", medianMs < 0.1)
        }
    }

    @Test
    fun homeWaterfallInitialLoadsThreePagesAndForceRefreshBypassesCache() {
        var version = 1
        repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            categoryHtml(page = page, totalPages = 5, count = 24, idBase = version * 1_000 + (page - 1) * 24)
        }.use { r ->
            val key = FeedKeys.home(ContentType.SHORT)
            val snap1 = r.loadWaterfallInitial(key)
            assertEquals(72, snap1.items.size)
            assertEquals(3, snap1.loadedPages)
            assertEquals(5, snap1.totalPages)
            assertTrue(snap1.hasMore)
            assertTrue(snap1.items.first().id.toInt() in 11_001..11_024)

            val snapMore = r.loadWaterfallMore(key)
            assertEquals(96, snapMore.items.size)
            assertEquals(4, snapMore.loadedPages)

            version = 2
            val forced = r.loadWaterfallInitial(key, force = true)
            assertEquals(72, forced.items.size)
            assertEquals(3, forced.loadedPages)
            assertTrue("force=true must bypass feedCache & sliceCache", forced.items.first().id.toInt() in 12_001..12_024)
        }
    }

    @Test
    fun prewarmCatalogFeedsWarmsAlternateLibraryTopCategoriesTopBoardsAndSearchProfile() {
        val registerCount = AtomicInteger(0)
        val requestedPaths = ConcurrentHashMap.newKeySet<String>()
        val targetPaths = setOf(
            "/rank/hot-comic-drama",
            "/category/real-drama/romance",
            "/category/real-drama/period",
            "/category/real-drama/comeback",
            "/rank/hot-drama",
            "/rank/new-drama",
            "/rank/hot-search-drama",
        )
        val allWarmed = CountDownLatch(targetPaths.size + 1)
        val counted = ConcurrentHashMap.newKeySet<String>()

        repo(registerCount = registerCount) { request, _ ->
            val path = request.url.encodedPath
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            if (requestedPaths.add(path) && path in targetPaths && counted.add(path)) {
                allWarmed.countDown()
            }
            if (path.startsWith("/rank/")) {
                val slug = path.removePrefix("/rank/")
                val board = CatalogTaxonomy.rankBoards.first { it.slug == slug }
                rankHtml(board, page, 3)
            } else {
                categoryHtml(page, 3, count = 24)
            }
        }.use { r ->
            r.prewarmCatalogFeeds(ContentType.SHORT, CategoryLibrary.REAL, RankGroup.ALL)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val feedsReady = r.peekFeed(FeedKeys.home(ContentType.COMIC)) != null &&
                    r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "romance")) != null &&
                    r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "period")) != null &&
                    r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "comeback")) != null &&
                    r.peekFeed(FeedKeys.ranking(CatalogTaxonomy.boardsFor(RankGroup.ALL)[0])) != null &&
                    r.peekFeed(FeedKeys.ranking(CatalogTaxonomy.boardsFor(RankGroup.ALL)[1])) != null &&
                    r.peekFeed(FeedKeys.ranking(CatalogTaxonomy.boardsFor(RankGroup.ALL)[2])) != null
                if (feedsReady && registerCount.get() >= 1) break
                Thread.sleep(20)
            }
            assertNotNull(r.peekFeed(FeedKeys.home(ContentType.COMIC)))
            assertNotNull(r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "romance")))
            assertNotNull(r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "period")))
            assertNotNull(r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "comeback")))
            for (board in CatalogTaxonomy.boardsFor(RankGroup.ALL).take(3)) {
                assertNotNull("Expected ${board.slug} prewarmed", r.peekFeed(FeedKeys.ranking(board)))
            }
            assertTrue("Expected playbackSession.profile(searchHttp) prewarmed", registerCount.get() >= 1)
        }

        // close() cancels in-flight prewarm calls cleanly and turns subsequent prewarms into safe no-ops.
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val closable = repo { _, call ->
            started.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!call.isCanceled() && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    // Wait briefly for cancelExecutor to invoke call.cancel() after shutdownNow().
                    val cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (!call.isCanceled() && System.nanoTime() < cancelDeadline) {
                        Thread.onSpinWait()
                    }
                    break
                }
            }
            if (call.isCanceled()) {
                cancelled.countDown()
                throw IOException("Canceled")
            }
            categoryHtml(1, 3)
        }
        closable.prefetchFeed(FeedKeys.category(CategoryLibrary.REAL, "action"))
        assertTrue(started.await(3, TimeUnit.SECONDS))
        closable.close()
        assertTrue("close() must cancel in-flight prewarm calls", cancelled.await(3, TimeUnit.SECONDS))
        // Safe no-op after close().
        closable.prefetchFeed(FeedKeys.category(CategoryLibrary.REAL, "comedy"))
        closable.prewarmCatalogFeeds(ContentType.SHORT, CategoryLibrary.REAL, RankGroup.ALL)
    }

    @Test
    fun detailWithSeasonsRunsConcurrentlyAndDegradesGracefullyWhenSeasonsFail() {
        val series = Series("7001", "修仙第一季", badge = "全 40 集")
        val detailBarrier = CyclicBarrier(2)
        val detailJson = JSONObject().put(
            "loaderData",
            JSONObject().put(
                "detail_page",
                JSONObject().put(
                    "seriesDetail",
                    JSONObject()
                        .put("series_id", "7001")
                        .put("series_name", "修仙第一季")
                        .put("episode_cnt", 3)
                        .put("vid_list", JSONArray(listOf("901", "902", "903")))
                )
            )
        )
        val seasonsJson = """{"code":0,"data":[{"show_type":547,"cell_name":"系列剧","video_data":[
            {"series_id":"7001","title":"修仙第一季","content_type":1004,"episode_cnt":1,"season_index":1,"tag_info":{"text":"第1季"}},
            {"series_id":"7002","title":"修仙第二季","content_type":1004,"episode_cnt":50,"season_index":2,"tag_info":{"text":"第2季"}}
        ]}]}"""

        // 1. Deterministic parallel execution verified via CyclicBarrier(2) + steady-state speedup measurement.
        val enableDelay = AtomicBoolean(false)
        repo { request, _ ->
            if (enableDelay.get()) {
                detailBarrier.await(5, TimeUnit.SECONDS)
                Thread.sleep(140)
            }
            if (request.url.encodedPath == "/detail") {
                "<script>_ROUTER_DATA=$detailJson;</script>"
            } else {
                seasonsJson
            }
        }.use { r ->
            // Warm up Signer/OkHttp/feedExecutor class-init before timing parallel RTT.
            r.detailWithSeasons(series, force = true)
            enableDelay.set(true)
            val t0 = System.nanoTime()
            val bundle: DetailWithSeasons = r.detailWithSeasons(series, force = true)
            val wallMs = (System.nanoTime() - t0) / 1_000_000.0
            val qualified: ContentRepository.DetailWithSeasons = bundle
            val resolved: ContentRepository.ResolvedCollection? = qualified.collection
            println(String.format(Locale.US, "BENCH|core|detail_with_seasons_parallel|wallMs=%.2f|serialFloorMs=280.0", wallMs))
            assertEquals(listOf("901", "902", "903"), bundle.detail.episodes)
            assertNotNull(resolved)
            assertTrue(resolved!!.authoritative)
            assertNotNull(resolved.collection)
            assertEquals(2, resolved.collection!!.seasons.size)
            assertEquals(
                "Current season episodeCount should reflect detail episodes",
                3,
                resolved.collection!!.seasons.first { it.series.id == "7001" }.episodeCount,
            )
            assertTrue("Parallel detailWithSeasons should beat 280ms serial floor significantly, got ${wallMs}ms", wallMs < 240.0)
        }

        // 2. When seasons + related fail with I/O errors, detailWithSeasons still succeeds with collection == null.
        repo { request, _ ->
            if (request.url.encodedPath == "/detail") {
                "<script>_ROUTER_DATA=$detailJson;</script>"
            } else {
                throw IOException("seasons unavailable")
            }
        }.use { r ->
            val bundle = r.detailWithSeasons(series)
            assertEquals(listOf("901", "902", "903"), bundle.detail.episodes)
            assertNull("Non-cancellation seasons error must degrade collection to null", bundle.collection)
        }
    }

    @Test
    fun fetchCategoryPathSkipsSelectorParsingOnPageGreaterThanOneOncePopulated() {
        repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            val selectors = if (page == 1) listOf("romance" to "爱情", "fantasy" to "玄幻")
            else listOf("should-not-overwrite" to "不应覆盖")
            categoryHtml(page = page, totalPages = 5, count = 24, selectors = selectors)
        }.use { r ->
            r.categoryPage(CategoryLibrary.REAL, slug = null, page = 1)
            assertEquals(listOf("romance", "fantasy"), r.categories(CategoryLibrary.REAL).map { it.slug })
            r.categoryPage(CategoryLibrary.REAL, slug = null, page = 2)
            assertEquals(
                "page > 1 must skip re-parsing selectorList when categoryCatalog is already populated",
                listOf("romance", "fantasy"),
                r.categories(CategoryLibrary.REAL).map { it.slug },
            )
        }
    }

    @Test
    fun singleFlightCancelAllUnblocksQueuedWaitersOnShutdown() {
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val singleThreadPool = Executors.newSingleThreadExecutor()
        val cancelPool = Executors.newSingleThreadExecutor()
        val sf = SingleFlight(singleThreadPool, cancelPool)
        val callerPool = Executors.newSingleThreadExecutor()
        try {
            // Occupy the single worker thread so the SingleFlight task remains QUEUED.
            singleThreadPool.execute {
                blockerStarted.countDown()
                try {
                    releaseBlocker.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            assertTrue(blockerStarted.await(3, TimeUnit.SECONDS))

            val waiterFuture = callerPool.submit<Result<String>> {
                runCatching { sf.execute("queued-only") { "never-runs" } }
            }
            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (sf.activeCount() < 1 && System.nanoTime() < waitDeadline) {
                Thread.sleep(5)
            }
            assertEquals(1, sf.activeCount())

            // Simulate ContentRepository.close(): cancelAll() + shutdownNow() drops queued runnable.
            sf.cancelAll()
            singleThreadPool.shutdownNow()

            val result = waiterFuture.get(2, TimeUnit.SECONDS)
            assertTrue(
                "Queued SingleFlight waiter must unblock with IOException on cancelAll(), got $result",
                result.exceptionOrNull() is IOException,
            )
        } finally {
            releaseBlocker.countDown()
            singleThreadPool.shutdownNow()
            cancelPool.shutdownNow()
            callerPool.shutdownNow()
        }
    }

    @Test
    fun forceRefreshFencesGenerationBypassesStaleFlightAndRejectsNonContiguousMoreAppend() {
        val moreP3Entered = CountDownLatch(1)
        val releaseMoreP3 = CountDownLatch(1)
        val generationFlag = AtomicInteger(1)

        repo { request, _ ->
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            val gen = generationFlag.get()
            if (gen == 1 && page == 3) {
                moreP3Entered.countDown()
                releaseMoreP3.await(5, TimeUnit.SECONDS)
                categoryHtml(page = 3, totalPages = 5, count = 24, idBase = 10_000 + 48)
            } else if (gen == 2 && page == 2) {
                // Degrade v2 initial load to page 1 only (loadedPages = 1) so stale p3 would create a {1, 3} gap if unguarded!
                throw IOException("v2 p2 transient failure")
            } else {
                categoryHtml(page = page, totalPages = 5, count = 24, idBase = gen * 10_000 + (page - 1) * 24)
            }
        }.use { r ->
            val key = FeedKeys.category(CategoryLibrary.REAL, "romance")
            val initialV1 = r.loadWaterfallInitial(key)
            assertEquals(2, initialV1.loadedPages)
            assertEquals(48, initialV1.items.size)

            // Start loadWaterfallMore(key) for page 3 (blocks in interceptor).
            val pool = Executors.newSingleThreadExecutor()
            try {
                val moreFuture = pool.submit<FeedSnapshot> { r.loadWaterfallMore(key) }
                assertTrue(moreP3Entered.await(3, TimeUnit.SECONDS))

                // Concurrently run force=true refresh under v2 (commits loadedPages = 1 with fresh v2 items).
                generationFlag.set(2)
                val forcedV2 = r.loadWaterfallInitial(key, force = true)
                assertEquals(1, forcedV2.loadedPages)
                assertEquals(24, forcedV2.items.size)
                assertTrue(forcedV2.items.first().id.toInt() in 30_001..30_024)

                // Release stale v1 page-3 response: MUST NOT overwrite or append onto v2's loadedPages = 1!
                releaseMoreP3.countDown()
                moreFuture.get(3, TimeUnit.SECONDS)

                val current = r.peekFeed(key)
                assertNotNull(current)
                assertEquals("Stale p3 must not append onto force-refreshed p1", 1, current!!.loadedPages)
                assertEquals(24, current.items.size)
                assertTrue(current.items.all { it.id.toInt() in 30_001..30_024 })
            } finally {
                releaseMoreP3.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun detailWithSeasonsCancelsSiblingSeasonsCallWhenDetailFailsWithoutCancellingParentScope() {
        val seasonsStarted = CountDownLatch(1)
        val seasonsCancelled = CountDownLatch(1)
        val parentScope = RequestScope()
        val series = Series("7005", "测试剧", badge = "全 20 集")

        repo { request, call ->
            if (request.url.encodedPath == "/detail") {
                assertTrue(seasonsStarted.await(3, TimeUnit.SECONDS))
                throw IOException("detail upstream failure")
            } else if (request.url.encodedPath.contains("single_col_same_ip_series") ||
                request.url.queryParameter("from") == "single_col_same_ip_series"
            ) {
                seasonsStarted.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!call.isCanceled() && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                        val spinEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                        while (!call.isCanceled() && System.nanoTime() < spinEnd) Thread.onSpinWait()
                        break
                    }
                }
                if (call.isCanceled()) {
                    seasonsCancelled.countDown()
                    throw IOException("Canceled")
                }
                """{"code":0,"data":[]}"""
            } else {
                throw IOException("fallback unavailable")
            }
        }.use { r ->
            assertThrows(IOException::class.java) {
                parentScope.run { r.detailWithSeasons(series) }
            }
            assertTrue(
                "detail() failure must immediately cancel sibling seasons OkHttp Call via child scope",
                seasonsCancelled.await(3, TimeUnit.SECONDS),
            )
            // Parent RequestScope itself must remain uncancelled!
            parentScope.run { RequestScope.ensureActive() }
        }
    }

    @Test
    fun prewarmQueueSaturationReclaimsRejectedTokensUnderAbortPolicy() {
        val blockFirstBatch = CountDownLatch(1)
        val firstBatchEntered = CountDownLatch(1)
        val released = AtomicBoolean(false)
        repo { request, _ ->
            if (!released.get()) {
                firstBatchEntered.countDown()
                blockFirstBatch.await(5, TimeUnit.SECONDS)
            }
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            if (request.url.encodedPath.startsWith("/rank/")) {
                val slug = request.url.encodedPath.removePrefix("/rank/")
                val board = CatalogTaxonomy.rankBoards.first { it.slug == slug }
                rankHtml(board, page, 2)
            } else {
                categoryHtml(page, 2, count = 24)
            }
        }.use { r ->
            // Build > 40 distinct feed keys to overflow prewarmExecutor's 1 worker + 32 queue.
            val keys = buildList {
                CatalogTaxonomy.defaultCategories(CategoryLibrary.REAL).forEach { add(FeedKeys.category(CategoryLibrary.REAL, it.slug)) }
                CatalogTaxonomy.defaultCategories(CategoryLibrary.COMIC).forEach { add(FeedKeys.category(CategoryLibrary.COMIC, it.slug)) }
            }
            assertTrue(keys.size >= 45)
            // Submit first key to occupy the single prewarm worker, then saturate queue with the rest.
            r.prefetchFeed(keys[0])
            assertTrue(firstBatchEntered.await(3, TimeUnit.SECONDS))
            for (i in 1 until keys.size) {
                r.prefetchFeed(keys[i])
            }
            // The last key was rejected by AbortPolicy; once queue drains, re-calling prefetchFeed(lastKey) MUST succeed!
            val lastKey = keys.last()
            released.set(true)
            blockFirstBatch.countDown()
            val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (r.peekFeed(keys[25]) == null && System.nanoTime() < drainDeadline) {
                Thread.sleep(15)
            }
            r.prefetchFeed(lastKey)
            val warmDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (r.peekFeed(lastKey) == null && System.nanoTime() < warmDeadline) {
                Thread.sleep(15)
            }
            assertNotNull("Rejected prewarm token must be reclaimed so later prefetchFeed succeeds", r.peekFeed(lastKey))
        }
    }

    @Test
    fun closeUnblocksBothPreForceQueuedWaiterAndPostForceWaiterWithoutOrphaning() {
        val workersOccupied = CountDownLatch(4)
        val releaseWorkers = CountDownLatch(1)
        val targetKey = FeedKeys.category(CategoryLibrary.REAL, "romance")
        val blockerA = FeedKeys.category(CategoryLibrary.REAL, "period")
        val blockerB = FeedKeys.category(CategoryLibrary.REAL, "comeback")

        val repository = repo { request, _ ->
            val path = request.url.encodedPath
            if (path.endsWith("/period") || path.endsWith("/comeback")) {
                workersOccupied.countDown()
                try {
                    releaseWorkers.await(10, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted")
                }
            }
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            categoryHtml(page = page, totalPages = 5, count = 24)
        }

        val callers = Executors.newFixedThreadPool(4)
        try {
            // 1. Occupy all 4 feedExecutor threads with blockerA (p1+p2) and blockerB (p1+p2).
            val blockAFuture = callers.submit<Result<FeedSnapshot>> { runCatching { repository.loadWaterfallInitial(blockerA) } }
            val blockBFuture = callers.submit<Result<FeedSnapshot>> { runCatching { repository.loadWaterfallInitial(blockerB) } }
            assertTrue("All 4 feedExecutor workers must become occupied", workersOccupied.await(5, TimeUnit.SECONDS))

            // 2. Enqueue pre-force loadWaterfallInitial(targetKey, force = false): its p1 & p2 flights stay QUEUED.
            val preForceFuture = callers.submit<Result<FeedSnapshot>> {
                runCatching { repository.loadWaterfallInitial(targetKey, force = false) }
            }
            val preDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (repository.activeFlightCount() < 6 && System.nanoTime() < preDeadline) {
                Thread.sleep(5)
            }
            assertEquals("Expected 4 running + 2 queued pre-force flights", 6, repository.activeFlightCount())

            // 3. Enqueue post-force loadWaterfallInitial(targetKey, force = true): generation-keyed slices MUST NOT
            //    overwrite or orphan the 2 pre-force flights in SingleFlight.inFlight!
            val postForceFuture = callers.submit<Result<FeedSnapshot>> {
                runCatching { repository.loadWaterfallInitial(targetKey, force = true) }
            }
            val postDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (repository.activeFlightCount() < 8 && System.nanoTime() < postDeadline) {
                Thread.sleep(5)
            }
            assertEquals(
                "Generation-keyed slices must track pre-force AND post-force flights simultaneously (4+2+2=8)",
                8,
                repository.activeFlightCount(),
            )

            // 4. Close repository while releaseWorkers is STILL held: BOTH pre-force and post-force waiters must unblock!
            repository.close()
            val preOutcome = preForceFuture.get(3, TimeUnit.SECONDS)
            val postOutcome = postForceFuture.get(3, TimeUnit.SECONDS)
            assertTrue("Pre-force queued waiter must unblock with IOException, got $preOutcome", preOutcome.exceptionOrNull() is IOException)
            assertTrue("Post-force queued waiter must unblock with IOException, got $postOutcome", postOutcome.exceptionOrNull() is IOException)

            releaseWorkers.countDown()
            assertTrue(blockAFuture.get(3, TimeUnit.SECONDS).exceptionOrNull() is IOException)
            assertTrue(blockBFuture.get(3, TimeUnit.SECONDS).exceptionOrNull() is IOException)
        } finally {
            releaseWorkers.countDown()
            repository.close()
            callers.shutdownNow()
        }
    }

    @Test
    fun pageOneOnlyPrewarmIsolationCancelPrewarmAndTrimMemory() {
        val observedThreads = ConcurrentHashMap.newKeySet<String>()
        val requestedPages = ConcurrentHashMap.newKeySet<String>()
        val blockSlow = AtomicBoolean(false)
        val slowEntered = CountDownLatch(1)
        val slowCancelled = CountDownLatch(1)

        repo { request, call ->
            val path = request.url.encodedPath
            val page = request.url.queryParameter("page")?.toIntOrNull() ?: 1
            observedThreads += Thread.currentThread().name
            requestedPages += "$path:p$page"
            if (blockSlow.get() && path.endsWith("/comedy")) {
                slowEntered.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!call.isCanceled() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (call.isCanceled()) {
                    slowCancelled.countDown()
                    throw IOException("Canceled")
                }
            }
            if (path.startsWith("/rank/")) {
                val slug = path.removePrefix("/rank/")
                val board = CatalogTaxonomy.rankBoards.first { it.slug == slug }
                rankHtml(board, page, 5)
            } else {
                categoryHtml(page = page, totalPages = 5, count = 24)
            }
        }.use { r ->
            // 1. prewarmCatalogFeeds(maxCategories=1, maxRankBoards=1) runs page 1 ONLY on prewarmExecutor (never feedExecutor).
            r.prewarmCatalogFeeds(ContentType.SHORT, CategoryLibrary.REAL, RankGroup.ALL, maxCategories = 1, maxRankBoards = 1)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val expectedCat = FeedKeys.category(CategoryLibrary.REAL, "romance")
            val expectedBoard = FeedKeys.ranking(CatalogTaxonomy.boardsFor(RankGroup.ALL).first())
            while (System.nanoTime() < deadline) {
                if (r.peekFeed(FeedKeys.home(ContentType.COMIC)) != null &&
                    r.peekFeed(expectedCat) != null &&
                    r.peekFeed(expectedBoard) != null
                ) break
                Thread.sleep(15)
            }
            assertEquals(1, r.peekFeed(expectedCat)?.loadedPages)
            assertEquals(1, r.peekFeed(expectedBoard)?.loadedPages)
            assertNull("maxCategories=1 must not prewarm category #2", r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "period")))
            assertNull("maxRankBoards=1 must not prewarm board #2", r.peekFeed(FeedKeys.ranking(CatalogTaxonomy.boardsFor(RankGroup.ALL)[1])))
            assertTrue("Prewarm must fetch page 1 only", requestedPages.none { it.endsWith(":p2") })
            assertTrue("Prewarm must run exclusively on prewarmExecutor", observedThreads.all { it.startsWith("hongguotv-prewarm-") })
            assertEquals(0, r.activeFlightCount())

            // 2. cancelPrewarm() cancels in-flight prewarm Call without closing repository; subsequent prewarm works cleanly.
            blockSlow.set(true)
            r.prefetchFeed(FeedKeys.category(CategoryLibrary.REAL, "comedy"))
            assertTrue(slowEntered.await(3, TimeUnit.SECONDS))
            r.cancelPrewarm()
            assertTrue("cancelPrewarm() must cancel in-flight prewarm OkHttp Call", slowCancelled.await(3, TimeUnit.SECONDS))
            blockSlow.set(false)
            r.prefetchFeed(FeedKeys.category(CategoryLibrary.REAL, "action"))
            val afterCancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "action")) == null && System.nanoTime() < afterCancelDeadline) {
                Thread.sleep(15)
            }
            assertNotNull("Repository must remain usable after cancelPrewarm()", r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, "action")))

            // 3. trimMemory() trims feedCache to <= 8 MRU entries and clears sliceCache.
            val slugs = CatalogTaxonomy.defaultCategories(CategoryLibrary.REAL).take(12).map { it.slug }
            for (slug in slugs) {
                r.loadWaterfallInitial(FeedKeys.category(CategoryLibrary.REAL, slug))
            }
            r.trimMemory()
            val surviving = slugs.count { r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, it)) != null }
            assertEquals("trimMemory() must keep at most 8 MRU feed snapshots", 8, surviving)
            assertNull("Oldest feed must be evicted by trimMemory()", r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, slugs.first())))
            assertNotNull("Most recent feed must survive trimMemory()", r.peekFeed(FeedKeys.category(CategoryLibrary.REAL, slugs.last())))
            assertFalse("sliceCache must be cleared by trimMemory()", r.hasPrefetchedSlice(FeedKeys.category(CategoryLibrary.REAL, slugs.last()), 3))
        }
    }
}
