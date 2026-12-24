// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Deterministic JVM performance & allocation benchmark harness for Core V3 acceptance gates.
 * Runs identically on unmodified 949dbd3 (Baseline) and after V3 edits (After).
 */
class CorePerformanceBenchmarkTest {
    private val threadBean = (ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean).apply {
        if (isThreadAllocatedMemorySupported && !isThreadAllocatedMemoryEnabled) {
            isThreadAllocatedMemoryEnabled = true
        }
    }

    private fun allocBytes(): Long = threadBean.currentThreadAllocatedBytes

    private fun report(name: String, wallNanos: Long, alloc: Long, extra: String) {
        val wallMs = wallNanos / 1_000_000.0
        println(
            String.format(
                Locale.US,
                "BENCH|core|%s|wallMs=%.3f|allocBytes=%d|extra=%s",
                name,
                wallMs,
                alloc,
                extra,
            )
        )
    }

    private fun escapeAttr(raw: String): String =
        raw.replace("&", "&amp;").replace("\"", "&quot;")

    private fun comicRankPayload(page: Int): JSONObject {
        val rows = JSONArray()
        for (i in 1..20) {
            val rank = (page - 1) * 20 + i
            rows.put(
                JSONObject()
                    .put("seriesId", (7_400_000_000_000_000_000L + rank).toString())
                    .put("title", "高燃漫剧测试作品第${rank}部")
                    .put("cover", "https:\\u002F\\u002Fexample.com\\u002Fcover_${rank}.jpg")
                    .put("description", "这是一段用于测试漫剧榜单解析性能的简介文本，包含角色设定与剧情看点编号${rank}。")
                    .put("episodeCount", 60 + i)
                    .put("rank", rank)
                    .put("heatText", "${1000 + rank * 17}万热度")
                    .put("tags", JSONArray(listOf("玄幻", "热血", "逆袭")))
            )
        }
        return JSONObject()
            .put("isSuccess", true)
            .put("rankList", rows)
            .put("pagination", JSONObject().put("pageNum", page).put("totalPages", 5))
    }

    private fun buildComicRankHtml(page: Int, legacyFn: Boolean): String {
        val payload = comicRankPayload(page)
        val scriptTag = if (legacyFn) {
            val args = JSONArray().put("rank_hot-comic-drama/page").put("content").put(payload)
            """<script data-fn-name="r" data-fn-args="${escapeAttr(args.toString())}"></script>"""
        } else {
            val inner = JSONObject()
                .put("key", "content")
                .put("routerDataFnName", "p")
                .put("routerDataFnArgs", JSONArray().put(payload.toString()))
            val args = JSONArray().put("rank_hot-comic-drama/page").put(JSONArray().put(inner))
            """<script data-fn-name="mergeLoaderData" data-fn-args="${escapeAttr(args.toString())}"></script>"""
        }
        val router =
            """<script>window._ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":$page,"updatedText":"今日已更新"}}};</script>"""
        val sb = StringBuilder(262_144)
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>漫剧热榜第")
            .append(page).append("页</title></head><body><main class=\"rank-shell\">")
        var cardIdx = 0
        while (sb.length < 245_000) {
            cardIdx++
            sb.append("<article class=\"rank-card\" data-idx=\"").append(cardIdx)
                .append("\"><a class=\"cover-link\" href=\"/detail?series_id=").append(7_400_000_000L + cardIdx)
                .append("\"><img loading=\"lazy\" src=\"https://example.com/c/").append(cardIdx)
                .append(".jpg\" alt=\"封面\"></a><div class=\"meta\"><h3>漫剧展示卡片编号").append(cardIdx)
                .append("</h3><p class=\"desc\">用于模拟真实SSR页面体积与DOM节点数量的常规卡片描述段落内容。")
                .append("</p><div class=\"tags\"><span>玄幻</span><span>修仙</span><span>热播</span></div></div></article>")
        }
        sb.append("</main>").append(router).append(scriptTag).append("</body></html>")
        return sb.toString()
    }

    @Test
    fun benchmarkV3_1a_comicRank3x250kb() {
        val pages = listOf(
            1 to buildComicRankHtml(1, legacyFn = false),
            2 to buildComicRankHtml(2, legacyFn = false),
            3 to buildComicRankHtml(3, legacyFn = true),
        )
        var sink = 0
        repeat(10) {
            for ((p, html) in pages) sink += ComicRank.parse(html, p).items.size
        }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        var totalItems = 0
        repeat(40) {
            var runItems = 0
            for ((p, html) in pages) {
                val parsed = ComicRank.parse(html, p)
                assertEquals(20, parsed.items.size)
                runItems += parsed.items.size
            }
            totalItems = runItems
            sink += runItems
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertTrue(sink > 0)
        report("comic_rank_3x250kb", wall, alloc, "runs=40,pagesPerRun=3,items=$totalItems,htmlBytes=${pages.sumOf { it.second.length }}")
    }

    @Test
    fun benchmarkV3_1b_appSearch40PlainTitles() {
        val videoData = JSONArray()
        for (i in 1..40) {
            videoData.put(
                JSONObject()
                    .put("series_id_str", (7_500_000_000_000_000_000L + i).toString())
                    .put("series_name", "修仙风云录第${i}部")
                    .put("cover", "https://example.com/search_${i}.jpg")
                    .put("video_desc", "主角逆天改命纵横九霄的精彩故事第${i}篇")
                    .put("episode_cnt", 80 + i)
                    .put("sub_title", "玄幻 · 逆袭")
            )
        }
        val tab = JSONObject()
            .put("tab_type", ContentType.SHORT.searchTab)
            .put("has_more", true)
            .put("search_id", "bench-sid")
            .put("passback", "bench-pb")
            .put("next_offset", 40)
            .put("data", JSONArray().put(JSONObject().put("video_data", videoData)))
        val payload = JSONObject()
            .put("code", 0)
            .put("search_tabs", JSONArray().put(tab))
            .toString()
            .toByteArray(Charsets.UTF_8)

        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(payload.toResponseBody())
                .build()
        }.build()
        val repo = ContentRepository(
            http = http,
            playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("7312345678901234567", "7312345678901234568") },
        )

        var sink = 0
        repeat(10) { sink += repo.search("修仙", 1, ContentType.SHORT).items.size }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        repeat(50) {
            val page = repo.search("修仙", 1, ContentType.SHORT)
            assertEquals(40, page.items.size)
            sink += page.items.size
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertTrue(sink > 0)
        report("app_search_40_plain_titles", wall, alloc, "runs=50,items=40")
    }

    @Test
    fun benchmarkV3_2a_bytes1mReads() {
        val buf = ByteArray(4096) { ((it * 13 + 7) and 0xFF).toByte() }
        fun runOnce(): Long {
            var sum = 0L
            var i = 0
            while (i < 200_000) {
                val off = (i * 8) and 0xFF0
                sum += buf.u32(off)
                sum += buf.i32(off + 4, false).toLong()
                sum += buf.i32(off + 4, true).toLong()
                sum += buf.i64(off, false)
                sum += buf.i64(off, true)
                i++
            }
            return sum
        }
        val expected = runOnce()
        var sink = expected
        repeat(4) { sink += runOnce() }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        repeat(15) {
            val v = runOnce()
            assertEquals(expected, v)
            sink += v
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertNotEquals(0L, sink)
        report("bytes_1m_reads", wall, alloc, "runs=15,readsPerRun=1000000,checksum=$expected")
    }

    private fun mp4Box(type: String, body: ByteArray): ByteArray =
        be32(body.size + 8) + type.toByteArray(Charsets.US_ASCII) + body

    private fun buildEncryptedMp4Header(sampleCount: Int): ByteArray {
        val chunks = 100
        val samplesPerChunk = sampleCount / chunks
        val ftyp = mp4Box("ftyp", "isom0000".toByteArray(Charsets.US_ASCII))
        val auxData = ByteArray(sampleCount * 8) { ((it * 17 + 3) and 0xFF).toByte() }
        val entry = mp4Box("encv", ByteArray(78) + mp4Box("sinf", mp4Box("frma", "avc1".toByteArray(Charsets.US_ASCII))))
        val stsd = mp4Box("stsd", ByteArray(4) + be32(1) + entry)

        val stszBody = ByteArray(12 + sampleCount * 4)
        be32(sampleCount).copyInto(stszBody, 8)
        val sizeBytes = be32(512)
        for (i in 0 until sampleCount) {
            sizeBytes.copyInto(stszBody, 12 + i * 4)
        }
        val stsz = mp4Box("stsz", stszBody)
        val stsc = mp4Box("stsc", ByteArray(4) + be32(1) + be32(1) + be32(samplesPerChunk) + be32(1))

        val stcoBody = ByteArray(8 + chunks * 4)
        be32(chunks).copyInto(stcoBody, 4)
        for (c in 0 until chunks) {
            be32(1_000_000 + c * samplesPerChunk * 512).copyInto(stcoBody, 8 + c * 4)
        }
        val stco = mp4Box("stco", stcoBody)
        val saiz = mp4Box("saiz", ByteArray(4) + byteArrayOf(8) + be32(sampleCount))
        val freeBox = mp4Box("free", auxData)

        fun buildMoov(auxOffset: Int): ByteArray {
            val saio = mp4Box("saio", ByteArray(4) + be32(1) + be32(auxOffset))
            val stbl = mp4Box("stbl", stsd + stsz + stsc + stco + saiz + saio)
            return mp4Box("moov", mp4Box("trak", mp4Box("mdia", mp4Box("minf", stbl))) + freeBox)
        }

        val initial = ftyp + buildMoov(0)
        return ftyp + buildMoov(initial.size - auxData.size)
    }

    @Test
    fun benchmarkV3_2a_mediaCryptoPrepare10k() {
        val key = hex("2b7e151628aed2a6abf7158809cf4f3c")
        val header = buildEncryptedMp4Header(10_000)
        var sink = 0
        repeat(5) { sink += MediaCrypto.prepare(header, key).samples.size }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        repeat(20) {
            val prepared = MediaCrypto.prepare(header, key)
            assertEquals(10_000, prepared.samples.size)
            sink += prepared.samples.size
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertTrue(sink > 0)
        report("mediacrypto_prepare_10k", wall, alloc, "runs=20,samples=10000,headerBytes=${header.size}")
    }

    @Test
    fun benchmarkV3_2b_playbackV5Sign200() {
        val fixture = JSONObject(javaClass.getResource("/playback-v5-get.json")!!.readText())
        val base = fixture.getString("base")
        val order = fixture.getJSONArray("valueOrder")
        val fields = fixture.getJSONObject("values")
        val params = LinkedHashMap<String, String>(order.length())
        for (i in 0 until order.length()) {
            val k = order.getString(i)
            params[k] = fields.getString(k)
        }
        val started = fixture.getLong("processStarted")
        val signer = PlaybackV5Signer(
            clock = { started },
            random = { fixture.getDouble("random") },
            processNonce = fixture.getString("processNonce"),
            processStarted = started,
        )

        var sink = 0
        for (i in 0 until 10) {
            sink += signer.signGet(base, params, started + i * 1_000L).url.length
        }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        for (i in 0 until 200) {
            val req = signer.signGet(base, params, started + (100L + i) * 1_000L)
            assertEquals(3, req.headers.size)
            sink += req.url.length
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertTrue(sink > 0)
        report("playback_v5_sign_200", wall, alloc, "runs=200")
    }

    @Test
    fun benchmarkV3_2b_signerV3Sign200() {
        var now = 1_750_000_000_000L
        val signer = Signer(
            clock = { now },
            random = { 0.375 },
            nonce = "00000000-0000-4000-8000-000000000001",
            started = now,
        )
        val params = VendorConstants.device + linkedMapOf(
            "device_id" to "7312345678901234567",
            "iid" to "7312345678901234568",
            "book_id" to "7498612570866076734",
            "scene" to "10",
        )
        val body = """{"series_id":"7498612570866076734","dr_scene":"preload"}""".toByteArray(Charsets.UTF_8)
        val base = "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_detail/preload/v1"

        var sink = 0
        repeat(10) {
            now += 1_000L
            sink += signer.sign(base, params, body).url.length
        }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        repeat(200) {
            now += 1_000L
            val req = signer.sign(base, params, body)
            assertTrue(req.headers.containsKey("x-medusa"))
            sink += req.url.length
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertTrue(sink > 0)
        report("signer_v3_sign_200", wall, alloc, "runs=200")
    }

    @Test
    fun benchmarkV3_3_playbackCacheSeed1000() {
        val dir = Files.createTempDirectory("hongguotv-bench-cache-seed").toFile()
        val hash = digest("SHA-256", "bench-stream-key".toByteArray(Charsets.UTF_8)).hex()
        val payload = ByteArray(64) { (it and 0xFF).toByte() }
        val baseMtime = System.currentTimeMillis() - 2_000_000L
        val trunc1 = File(dir, "$hash-9999000-1024.seg")
        val trunc2 = File(dir, "$hash-9999100-1024.seg")
        val tmp1 = File(dir, ".orphan-1.tmp")
        val tmp2 = File(dir, ".orphan-2.tmp")

        fun recreateTransientJunk() {
            trunc1.writeBytes(ByteArray(16) { 1 })
            trunc2.writeBytes(ByteArray(16) { 2 })
            tmp1.writeBytes(byteArrayOf(1, 2, 3))
            tmp2.writeBytes(byteArrayOf(4, 5, 6))
        }

        try {
            for (i in 0 until 1000) {
                val f = File(dir, "$hash-${i * 64}-64.seg")
                f.writeBytes(payload)
                f.setLastModified(baseMtime + i * 1_000L)
            }
            repeat(2) {
                recreateTransientJunk()
                val c = PlaybackCache(dir, 128L * 1024 * 1024)
                try {
                    assertEquals(1000, c.stats().files)
                } finally {
                    c.close()
                }
            }
            var totalWall = 0L
            var totalAlloc = 0L
            var remainingTruncated = -1
            repeat(8) {
                recreateTransientJunk()
                val cache = PlaybackCache(dir, 128L * 1024 * 1024)
                try {
                    val a0 = allocBytes()
                    val t0 = System.nanoTime()
                    val stats = cache.stats()
                    totalWall += System.nanoTime() - t0
                    totalAlloc += allocBytes() - a0
                    assertEquals(1000, stats.files)
                    assertEquals(64_000L, stats.bytes)
                    remainingTruncated = (if (trunc1.exists()) 1 else 0) + (if (trunc2.exists()) 1 else 0)
                } finally {
                    cache.close()
                }
            }
            report(
                "playback_cache_seed_1000",
                totalWall,
                totalAlloc,
                "runs=8,files=1000,remainingTruncated=$remainingTruncated",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun benchmarkV3_4a_searchCatalog2000() {
        val dataset = ArrayList<Series>(2000)
        for (i in 1..2000) {
            val title = when (i % 20) {
                0 -> "神医无双第2季"
                1 -> "神医无双之绝世回归第二季"
                2 -> "神医无双第一季"
                3 -> "神医无双第三季"
                4 -> "绝世神医无双外传第${(i % 5) + 1}季"
                else -> "都市战神归来之逆袭人生第${(i % 9) + 1}部编号$i"
            }
            dataset += Series(
                id = (8_000_000_000L + i).toString(),
                title = title,
                cover = "https://example.com/s/$i.jpg",
                description = if (i % 11 == 0) "包含神医无双剧情彩蛋的简介文本$i" else "普通都市剧情简介内容$i",
                badge = "全 80 集",
                tags = if (i % 7 == 0) "神医 · 都市 · 逆袭" else "都市 · 甜宠",
            )
        }
        val keyword = "神医无双第2季"
        fun runOnce(): CatalogPage {
            val catalog = SearchCatalog({ q, _, _ ->
                if (q == keyword) CatalogPage(dataset, false) else CatalogPage(emptyList(), false)
            })
            return catalog.page(keyword, 1, ContentType.SHORT)
        }

        var sink = 0
        repeat(5) { sink += runOnce().items.size }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        repeat(20) {
            val page = runOnce()
            assertEquals(24, page.items.size)
            assertEquals(2000, page.foundCount)
            sink += page.items.size
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertTrue(sink > 0)
        report("search_catalog_2000", wall, alloc, "runs=20,candidates=2000")
    }

    @Test
    fun benchmarkV3_4b_timedComments300() {
        val dataList = JSONArray()
        var validAdded = 0
        for (i in 0 until 300) {
            val isValid = (i % 3 == 0) && i >= 30 && validAdded < 90
            val offsetMs = if (isValid) {
                validAdded++
                1_000L + (validAdded * 600L)
            } else {
                // Out of window so parse scans all 300 rows while collecting 90 valid items.
                70_000L + i * 100L
            }
            val text = if (i % 15 == 0) "前方高能\n名场面\u2028打卡第${i}条" else "太燃了这段打戏绝了编号${i}"
            dataList.put(
                JSONObject().put(
                    "comment",
                    JSONObject()
                        .put("comment_id", "cmt_${100_000 + i}")
                        .put(
                            "common",
                            JSONObject()
                                .put("group_id", "771001")
                                .put("status", 1)
                                .put("content", JSONObject().put("text", text))
                        )
                        .put("expand", JSONObject().put("offset_time", offsetMs))
                )
            )
        }
        val raw = JSONObject()
            .put("code", 0)
            .put(
                "data",
                JSONObject()
                    .put("extra", JSONObject().put("next_query_danmaku_list_time", 60_000L))
                    .put("common_list_info", JSONObject().put("cursor", "c1").put("has_more", true))
                    .put("data_list", dataList)
            )

        var sink = 0
        repeat(10) { sink += TimedComments.parse(raw, "770001", "771001", 0L, 120_000L).getJSONArray("items").length() }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        repeat(50) {
            val parsed = TimedComments.parse(raw, "770001", "771001", 0L, 120_000L)
            assertEquals(90, parsed.getJSONArray("items").length())
            sink += parsed.getJSONArray("items").length()
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertTrue(sink > 0)
        report("timed_comments_300", wall, alloc, "runs=50,rows=300,parsed=90")
    }

    @Test
    fun benchmarkV3_4c_contentRepoHome256kb() {
        val recommendList = JSONArray()
        for (i in 1..40) {
            recommendList.put(
                JSONObject()
                    .put("series_id", (7_600_000_000_000_000_000L + i).toString())
                    .put("series_name", "热门短剧测试第${i}部")
                    .put("series_cover", "https://example.com/short_${i}.jpg")
                    .put("series_intro", "短剧简介内容用于模拟首页分类接口正常负载编号${i}。")
                    .put("episode_cnt", 60 + i)
                    .put("tags", JSONArray(listOf("都市", "逆袭", "爽剧")))
            )
        }
        val selectors = JSONArray().put(
            JSONObject().put(
                "items",
                JSONArray(listOf("urban", "fantasy", "romance", "revenge").map {
                    JSONObject().put("selector_item_id", it).put("show_name", it)
                })
            )
        )
        val routerJson = JSONObject().put(
            "loaderData",
            JSONObject().put(
                "category_\$",
                JSONObject()
                    .put("selectorList", selectors)
                    .put("recommendList", recommendList)
                    .put("pagination", JSONObject().put("pageNum", 1).put("totalPages", 5))
            )
        ).toString()

        val sb = StringBuilder(262_144)
        sb.append("<!doctype html><html><head><meta charset=\"utf-8\"></head><body><script>window._ROUTER_DATA=")
            .append(routerJson)
            .append(";</script><section class=\"ssr-pad\">")
        var idx = 0
        while (sb.length < 210_000) {
            idx++
            sb.append("<div class=\"item\"><span>短剧频道静态节点填充块编号").append(idx).append("</span></div>")
        }
        sb.append("</section></body></html>")
        val payloadBytes = sb.toString().toByteArray(Charsets.UTF_8)

        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Length", payloadBytes.size.toString())
                .body(payloadBytes.toResponseBody())
                .build()
        }.build()
        val repo = ContentRepository(
            http = http,
            playbackSession = PlaybackDeviceSession { DeviceRegister.Registered("7312345678901234567", "7312345678901234568") },
        )

        var sink = 0
        repeat(5) { sink += repo.home(1, ContentType.SHORT).items.size }
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        repeat(30) {
            val page = repo.home(1, ContentType.SHORT)
            assertEquals(40, page.items.size)
            sink += page.items.size
        }
        val wall = System.nanoTime() - t0
        val alloc = allocBytes() - a0
        assertTrue(sink > 0)
        report("content_repo_home_256kb", wall, alloc, "runs=30,bytes=${payloadBytes.size},items=40")
    }
}
