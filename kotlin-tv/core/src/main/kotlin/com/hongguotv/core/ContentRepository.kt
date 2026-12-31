// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import org.json.JSONArray
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()
internal fun cleanUrl(s: String): String {
    if ('\\' !in s && '&' !in s) return s
    return s.replace("\\/","/").replace("\\u002F","/",ignoreCase=true).replace("\\u0026","&").replace("&amp;","&")
}
data class Series(val id: String, val title: String, val cover: String = "", val description: String = "", val badge: String = "", val tags: String = "") {
    fun toJson() = JSONObject().put("id",id).put("title",title).put("cover",cover).put("description",description).put("badge",badge).put("tags",tags)
    companion object { fun fromJson(o: JSONObject) = Series(o.str("id"),o.str("title"),o.str("cover"),o.str("description"),o.str("badge"),o.str("tags")) }
}
data class Detail(val series: Series, val episodes: List<String>)
typealias DetailWithSeasons = ContentRepository.DetailWithSeasons
data class RankPosition(val rank: Int?, val heat: String)
data class ComicRanking(val positions: Map<String,RankPosition>, val totalPages: Int, val updatedText: String)
data class CatalogPage(val items: List<Series>, val hasMore: Boolean, val ranking: ComicRanking? = null, val loadedPages: Int=1, val notice: String="", val foundCount: Int=items.size, val totalPages: Int?=null)
data class StreamCandidate(
    val url: String,
    val key: ByteArray?,
    val quality: String,
    val codec: String = "",
    val bitrate: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val size: Long = 0L,
)
data class StreamInfo(
    val url: String,
    val key: ByteArray?,
    val quality: String,
    val alternatives: List<StreamCandidate> = emptyList(),
    val codec: String = "",
    val bitrate: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val size: Long = 0L,
) {
    fun candidates() = (listOf(StreamCandidate(url,key,quality,codec,bitrate,width,height,size))+alternatives).distinctBy { it.url }
}
class SearchSessionExpiredException: IOException("搜索结果已过期，请从第 1 页重新搜索")
class ProviderPlaybackException(val sourceCode: Int): IOException("片源暂不可播放（错误 $sourceCode）")
private class IncompatiblePlaybackCodecException: IOException("片源仅提供电视暂不支持的视频编码")
private class EmptySearchResponseException: IOException("搜索接口未返回内容")
internal class WebsiteSearchBlockedException: IOException("官网搜索暂不可用（HTTP 444）")
private class WebsitePageException: IOException("页面没有内容数据")
internal const val MAX_CATALOG_PAGES = 1000

class ContentRepository(
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 12 })
        .connectTimeout(15,TimeUnit.SECONDS)
        .readTimeout(30,TimeUnit.SECONDS)
        .callTimeout(45,TimeUnit.SECONDS)
        .build(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val playbackSession: PlaybackDeviceSession = PlaybackDeviceSession(),
) : Closeable {
    private val signer = Signer()
    private val playbackSigner = PlaybackV5Signer(clock)
    private val site = "https://hongguoduanju.com"
    private val feedCache = FeedCache(clock = clock, capacity = 32)
    private val sliceCache = TimedSliceCache(clock = clock, capacity = 16)
    private val threadCounter = AtomicInteger(1)
    @Volatile private var closed = false
    private val prewarmScopeLock = Any()
    @Volatile private var catalogPrewarmScope = RequestScope()
    @Volatile private var slicePrefetchScope = RequestScope()
    private val pendingPrefetches = ConcurrentHashMap<String, RequestScope>()

    private fun daemonFactory(prefix: String, priority: Int): ThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, "$prefix-${threadCounter.getAndIncrement()}").apply {
            isDaemon = true
            this.priority = priority
        }
    }

    private val feedExecutorLazy = lazy {
        ThreadPoolExecutor(
            4, 4,
            30L, TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            daemonFactory("hongguotv-feed", Thread.NORM_PRIORITY - 1),
        ).apply { allowCoreThreadTimeOut(true) }
    }
    private val feedExecutor: ExecutorService get() = feedExecutorLazy.value

    private val prewarmExecutorLazy = lazy {
        ThreadPoolExecutor(
            1, 1,
            30L, TimeUnit.SECONDS,
            LinkedBlockingQueue(32),
            daemonFactory("hongguotv-prewarm", Thread.MIN_PRIORITY),
            ThreadPoolExecutor.AbortPolicy(),
        ).apply { allowCoreThreadTimeOut(true) }
    }
    private val prewarmExecutor: ExecutorService get() = prewarmExecutorLazy.value

    private val cancelExecutorLazy = lazy {
        Executors.newSingleThreadExecutor(daemonFactory("hongguotv-cancel", Thread.NORM_PRIORITY))
    }
    private val cancelExecutor: ExecutorService get() = cancelExecutorLazy.value

    private val singleFlightLazy = lazy { SingleFlight(feedExecutor, cancelExecutor) }
    private val singleFlight: SingleFlight get() = singleFlightLazy.value

    fun cancelPrewarm() {
        val (prevCatalogScope, prevSliceScope) = synchronized(prewarmScopeLock) {
            val prevCatalog = catalogPrewarmScope
            val prevSlice = slicePrefetchScope
            catalogPrewarmScope = RequestScope()
            slicePrefetchScope = RequestScope()
            prevCatalog to prevSlice
        }
        if (cancelExecutorLazy.isInitialized()) {
            prevCatalogScope.cancelAsync(cancelExecutor)
            prevSliceScope.cancelAsync(cancelExecutor)
        } else {
            prevCatalogScope.cancel()
            prevSliceScope.cancel()
        }
        pendingPrefetches.clear()
    }

    fun trimMemory() {
        sliceCache.clear()
        titleCatalogs.clear()
        synchronized(relatedCache) { relatedCache.clear() }
        synchronized(seriesSeasonsCache) { seriesSeasonsCache.clear() }
        synchronized(detailCache) { detailCache.clear() }
        feedCache.trimToSize(8)
    }

    override fun close() {
        closed = true
        cancelPrewarm()
        if (singleFlightLazy.isInitialized()) singleFlight.cancelAll()
        if (prewarmExecutorLazy.isInitialized()) prewarmExecutor.shutdownNow()
        if (feedExecutorLazy.isInitialized()) feedExecutor.shutdownNow()
        if (cancelExecutorLazy.isInitialized()) cancelExecutor.shutdown()
        pendingPrefetches.clear()
    }
    private data class SearchCursor(
        val searchId: String,
        val passback: String,
        val offset: Int?,
        val updatedAt: Long,
        val hasMore: Boolean,
        val identity: PlaybackDeviceSession.Profile,
    )
    private val searchCursors=linkedMapOf<Triple<ContentType,String,Int>,SearchCursor>()
    private var searchSigner: Pair<PlaybackDeviceSession.Profile, Signer>? = null
    @Volatile private var websiteSearchBlockedUntil = 0L
    @Volatile private var websiteDetailBlockedUntil = 0L
    private val detailCache = linkedMapOf<String, Pair<Long, Detail>>()
    private val searchHttp by lazy { http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build() }
    private val websiteSearches=linkedMapOf<Pair<ContentType,String>,Long>()
    private data class CatalogSearch(val touched: Long, val candidates: List<Series>, val keywordAvailable: Boolean)
    private val catalogSearches=linkedMapOf<Pair<ContentType,String>,CatalogSearch>()
    private data class PublicFallback(val touched: Long,val offset: Int)
    private val publicFallbacks=linkedMapOf<Pair<ContentType,String>,PublicFallback>()
    private class TitleCatalog(var touched: Long) {
        val items=linkedMapOf<String,Series>()
        var nextPage=1
        var sourceIndex=0
        var sourceSlugs: List<String>?=null
        var notice=""
        var complete=false
    }
    private val titleCatalogs=ConcurrentHashMap<ContentType,TitleCatalog>()
    private val categorySlugs=java.util.concurrent.ConcurrentHashMap<ContentType,List<String>>()
    private val categoryCatalog=java.util.concurrent.ConcurrentHashMap<CategoryLibrary,List<CatalogCategory>>()
    private val relatedCache=linkedMapOf<String,Pair<Long,List<RelatedWork>>>()
    private val seriesSeasonsCache=linkedMapOf<String,Pair<Long,List<RelatedWork>>>()
    private val supplementHttp by lazy { http.newBuilder().connectTimeout(3,TimeUnit.SECONDS).readTimeout(3,TimeUnit.SECONDS).callTimeout(4,TimeUnit.SECONDS).build() }
    private val playbackModelHttp by lazy {
        http.newBuilder().connectTimeout(5,TimeUnit.SECONDS).readTimeout(8,TimeUnit.SECONDS)
            .callTimeout(10,TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    }
    private fun text(url: String, signed: Signer.Request? = null, client: OkHttpClient = http, retry: Boolean = true,
                     honorEmptyBackoff: Boolean = false, cookieHeader: String = ""): String {
        val request = Request.Builder().url(url).header("User-Agent",VendorConstants.VIDEO_UA).header("Accept-Language","zh-CN,zh;q=0.9")
        signed?.headers?.forEach { (k,v) -> request.header(k,v) }
        if (cookieHeader.isNotBlank()) request.header("Cookie", cookieHeader)
        signed?.body?.let { request.post(it.toRequestBody("application/json; charset=utf-8".toMediaType())) }
        val built=request.build()
        val action={ RequestScope.execute(client.newCall(built)) { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code,response.header("Retry-After"),"内容请求失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("内容响应为空")
            val maxBytes = 16*1024*1024
            val contentLength = body.contentLength()
            if (contentLength > maxBytes) throw IOException("内容响应过大")
            val result=if (contentLength in 1..maxBytes.toLong()) {
                val bytes=readBoundedBytes(body.byteStream(),contentLength,maxBytes)
                if(bytes.size > maxBytes) throw IOException("内容响应过大")
                String(bytes,Charsets.UTF_8)
            } else {
                val out=DirectByteArrayOutputStream(128*1024); val input=body.byteStream(); val buffer=ByteArray(8192)
                while(out.size()<=maxBytes) { val n=input.read(buffer,0,minOf(buffer.size,maxBytes+1-out.size())); if(n<0) break; out.write(buffer,0,n) }
                if(out.size() > maxBytes) throw IOException("内容响应过大")
                out.toUtf8String()
            }
            val retryAfter=response.header("Retry-After")
            if(honorEmptyBackoff && result.isBlank() && !retryAfter.isNullOrBlank())
                throw HttpStatusException(response.code,retryAfter,"播放服务暂时要求稍后重试")
            result
        } }
        return if(retry) NetworkRetry.execute(built,action) else action()
    }
    private fun router(url: String) = extractRouter(text(url)).getJSONObject("loaderData")
    private fun card(item: JSONObject): Series {
        val o=item.optJSONObject("video_data") ?: item
        val count=o.optInt("episode_cnt",o.optJSONObject("series_episode_info")?.optInt("episode_cnt",0) ?: 0)
        val tags=o.optJSONArray("tags") ?: o.optJSONArray("category_list") ?: JSONArray()
        return Series(o.str("series_id"),o.str("series_name").ifEmpty { o.str("series_title").ifEmpty { item.str("name") } },cleanUrl(o.str("series_cover")),o.str("series_intro"),o.str("episode_right_text").ifEmpty { if(count>0) "全 ${count} 集" else "" },(0 until minOf(tags.length(),5)).joinToString(" · ") { tags.optJSONObject(it)?.str("name") ?: tags.optString(it) })
    }
    private fun valid(rows: List<Series>) = rows.filter { isNumericId(it.id) && it.title.isNotBlank() }.distinctBy { it.id }
    fun ranking(board: RankBoard, page: Int = 1): CatalogPage {
        require(page in 1..MAX_CATALOG_PAGES)
        return ComicRank.parse(text("$site${board.path}?page=$page"), page, board)
    }
    fun comicRanking(page: Int = 1): CatalogPage = ranking(CatalogTaxonomy.DEFAULT_COMIC_RANK, page)
    fun categories(library: CategoryLibrary): List<CatalogCategory> =
        categoryCatalog[library]?.takeIf { it.isNotEmpty() } ?: CatalogTaxonomy.defaultCategories(library)
    fun categoryPage(library: CategoryLibrary, slug: String? = null, page: Int = 1): CatalogPage {
        require(page in 1..MAX_CATALOG_PAGES)
        if (!slug.isNullOrBlank()) require(slug.matches(SLUG_PATTERN))
        val path = if (slug.isNullOrBlank()) "/category/${library.slug}" else "/category/${library.slug}/$slug"
        return fetchCategoryPath(path, page, library, null)
    }
    fun home(page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(page in 1..MAX_CATALOG_PAGES)
        if(type==ContentType.COMIC) return comicRanking(page)
        return category(page,type)
    }
    private fun category(page: Int, type: ContentType, slug: String? = null): CatalogPage {
        val library = CategoryLibrary.fromContentType(type)
        val path = if (slug.isNullOrBlank()) {
            if (type == ContentType.COMIC) "/category/${library.slug}" else "/category?tab=1&sort_type=1"
        } else {
            "/category/${library.slug}/$slug"
        }
        return fetchCategoryPath(path, page, library, type)
    }
    private fun fetchCategoryPath(
        path: String,
        page: Int,
        library: CategoryLibrary,
        contentType: ContentType?,
    ): CatalogPage {
        val data = router("$site$path" + if (page > 1) (if ('?' in path) "&" else "?") + "page=$page" else "")
        val section = data.optJSONObject("category_page") ?: data.optJSONObject("category_$") ?: throw IOException("首页数据结构已变化")
        val targetType = contentType ?: when (library) {
            CategoryLibrary.REAL -> ContentType.SHORT
            CategoryLibrary.COMIC -> ContentType.COMIC
            CategoryLibrary.AI -> null
        }
        if (page == 1 || !categoryCatalog.containsKey(library) || (targetType != null && !categorySlugs.containsKey(targetType))) {
            val rawSelectors = section.optJSONArray("selectorList")
            if (rawSelectors != null && rawSelectors.length() > 0) {
                val parsedCategories = ArrayList<CatalogCategory>()
                val seenCategorySlugs = HashSet<String>()
                val rawSlugs = ArrayList<String>()
                val seenRawSlugs = HashSet<String>()
                for (r in 0 until rawSelectors.length()) {
                    val itemsArr = rawSelectors.optJSONObject(r)?.optJSONArray("items") ?: continue
                    for (j in 0 until itemsArr.length()) {
                        val item = itemsArr.optJSONObject(j) ?: continue
                        val itemSlug = item.str("selector_item_id")
                        if (itemSlug.isEmpty() || !itemSlug.matches(SLUG_PATTERN)) continue
                        if (seenRawSlugs.add(itemSlug)) rawSlugs += itemSlug
                        val showName = item.str("show_name")
                        if (showName.isNotEmpty() && seenCategorySlugs.add(itemSlug)) {
                            parsedCategories += CatalogCategory(itemSlug, showName)
                        }
                    }
                }
                if (parsedCategories.isNotEmpty()) categoryCatalog[library] = parsedCategories
                if (rawSlugs.isNotEmpty() && targetType != null) categorySlugs[targetType] = rawSlugs
            }
        }
        val rows = section.optJSONArray("recommendList") ?: section.optJSONObject("categoryData")?.optJSONArray("recommendList") ?: throw IOException("首页数据暂不可用")
        val items = valid(rows.objects().map(::card))
        val lastPage = minOf(section.optJSONObject("pagination")?.optInt("totalPages", MAX_CATALOG_PAGES) ?: MAX_CATALOG_PAGES, MAX_CATALOG_PAGES)
        if (section.optJSONObject("pagination")?.optInt("pageNum", page) != page) throw IOException("片库分页信息异常")
        return CatalogPage(items, items.isNotEmpty() && page < lastPage, totalPages = lastPage)
    }
    fun discover(type: ContentType): CatalogPage {
        val first=home(1,type)
        val items=first.items.toMutableList()
        var more=first.hasMore; var loaded=1; var notice=""
        if(more) {
            val wantPage3=first.totalPages==null || first.totalPages>=3
            val scope=RequestScope.current()
            var f3: Future<Result<CatalogPage>>?=null
            try {
                if(wantPage3) {
                    f3=feedExecutor.submit<Result<CatalogPage>> { runCatching { if(scope!=null) scope.run { home(3,type) } else home(3,type) } }
                }
                val r2=try {
                    Result.success(home(2,type))
                } catch(e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("请求已取消",e)
                } catch(e: Exception) {
                    Result.failure(e)
                }
                if(r2.isFailure) {
                    f3?.cancel(true)
                    RequestScope.ensureActive()
                    notice="部分内容未加载，刷新可重试"
                } else {
                    val p2=r2.getOrThrow()
                    items+=p2.items; more=p2.hasMore; loaded=2
                    if(more && f3!=null) {
                        val r3=try {
                            f3.get()
                        } catch(e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw IOException("请求已取消",e)
                        } catch(e: Exception) {
                            Result.failure(e)
                        }
                        if(r3.isFailure) {
                            RequestScope.ensureActive()
                            notice="部分内容未加载，刷新可重试"
                        } else {
                            val p3=r3.getOrThrow()
                            items+=p3.items; more=p3.hasMore; loaded=3
                        }
                    } else {
                        f3?.cancel(true)
                    }
                }
            } finally {
                f3?.cancel(true)
            }
        }
        return CatalogPage(valid(items).take(90),more,loadedPages=loaded,notice=notice)
    }

    /** O(1) non-blocking RAM read of a cached continuous-waterfall feed snapshot (respects 5-min TTL). */
    fun peekFeed(key: String): FeedSnapshot? = feedCache.get(key)

    internal fun hasPrefetchedSlice(key: String, page: Int): Boolean =
        sliceCache.get(sliceKey(key, feedCache.generationOf(key), page)) != null

    internal fun activeFlightCount(): Int =
        if (singleFlightLazy.isInitialized()) singleFlight.activeCount() else 0

    /**
     * Loads the initial continuous-waterfall snapshot for `home:*`, `cat:*`, or `rank:*`.
     * - Cache hit (`!force`): returns immediately (`< 0.1 ms`) and schedules background `P+1` prefetch if needed.
     * - `cat:*` / `rank:*`: fetches `p1 + p2` in parallel via [SingleFlight]; `p1` is authoritative so
     *   `totalPages == 1` cancels `p2` immediately and transient `p2` failures degrade cleanly to `p1`.
     * - `home:*`: fetches initial discover pages (`p1..3`) via shared [feedExecutor] & [SingleFlight],
     *   then schedules background page-4 prefetch.
     */
    fun loadWaterfallInitial(key: String, force: Boolean = false): FeedSnapshot =
        loadWaterfallInitialInternal(key, force, scheduleNextPrefetch = true)

    private fun loadWaterfallInitialInternal(
        key: String,
        force: Boolean,
        scheduleNextPrefetch: Boolean,
    ): FeedSnapshot {
        RequestScope.ensureActive()
        val parsed = FeedKeys.parse(key)
        val startGen: Long
        if (!force) {
            val (gen, cached) = feedCache.getWithGeneration(key)
            if (cached != null) {
                if (scheduleNextPrefetch && cached.hasMore) prefetchNextSliceInternal(key, cached, parsed, gen)
                return cached
            }
            startGen = gen
        } else {
            startGen = feedCache.bumpGeneration(key)
            sliceCache.removeByPrefix("$key#")
        }
        return when (parsed) {
            is ParsedFeedKey.Home -> loadHomeWaterfallInitial(key, parsed, force, startGen, scheduleNextPrefetch)
            is ParsedFeedKey.Category, is ParsedFeedKey.Ranking ->
                loadTwoPageWaterfallInitial(key, parsed, force, startGen, scheduleNextPrefetch)
        }
    }

    private fun loadHomeWaterfallInitial(
        key: String,
        parsed: ParsedFeedKey.Home,
        force: Boolean,
        startGen: Long,
        scheduleNextPrefetch: Boolean,
    ): FeedSnapshot {
        val p1 = acquireSlice(key, parsed, 1, force, startGen).use { it.await() }
        val seenIds = HashSet<String>(maxOf(32, p1.items.size * 4))
        val items = ArrayList<Series>(p1.items.size * 3)
        for (item in p1.items) {
            if (seenIds.add(item.id)) items += item
        }
        var ranking = p1.ranking
        var loaded = 1
        var totalPages = pageTotalPages(p1)
        var more = p1.hasMore && (totalPages == null || 1 < totalPages)
        var notice = p1.notice

        if (more) {
            val wantPage3 = totalPages == null || totalPages >= 3
            val h2 = acquireSlice(key, parsed, 2, force, startGen)
            var h3: SingleFlight.Handle<CatalogPage>? = null
            try {
                if (wantPage3) {
                    h3 = acquireSlice(key, parsed, 3, force, startGen)
                }
                val p2 = try {
                    h2.await()
                } catch (e: Exception) {
                    RequestScope.ensureActive()
                    h3?.close()
                    notice = "部分内容未加载，刷新可重试"
                    null
                }
                if (p2 != null) {
                    var added2 = 0
                    for (item in p2.items) {
                        if (seenIds.add(item.id)) {
                            items += item
                            added2++
                        }
                    }
                    ranking = mergeRanking(ranking, p2.ranking)
                    totalPages = pageTotalPages(p2) ?: totalPages
                    if (added2 == 0) {
                        more = false
                        h3?.close()
                    } else {
                        loaded = 2
                        more = p2.hasMore && (totalPages == null || 2 < totalPages)
                        if (more && h3 != null) {
                            val p3 = try {
                                h3.await()
                            } catch (e: Exception) {
                                RequestScope.ensureActive()
                                notice = "部分内容未加载，刷新可重试"
                                null
                            }
                            if (p3 != null) {
                                var added3 = 0
                                for (item in p3.items) {
                                    if (seenIds.add(item.id)) {
                                        items += item
                                        added3++
                                    }
                                }
                                ranking = mergeRanking(ranking, p3.ranking)
                                totalPages = pageTotalPages(p3) ?: totalPages
                                if (added3 == 0) {
                                    more = false
                                } else {
                                    loaded = 3
                                    more = p3.hasMore && (totalPages == null || 3 < totalPages)
                                }
                            }
                        } else {
                            h3?.close()
                        }
                    }
                }
            } finally {
                h2.close()
                h3?.close()
            }
        }

        val snapshot = FeedSnapshot(
            key = key,
            items = items,
            loadedPages = loaded,
            totalPages = totalPages,
            hasMore = more,
            ranking = ranking,
            notice = notice,
            updatedAt = clock(),
        )
        val committed = feedCache.putIfGeneration(startGen, snapshot, seenIds)
        if (committed && scheduleNextPrefetch && snapshot.hasMore && notice.isEmpty()) {
            prefetchNextSliceInternal(key, snapshot, parsed, startGen)
        }
        return if (committed) snapshot else (feedCache.get(key) ?: snapshot)
    }

    private fun loadTwoPageWaterfallInitial(
        key: String,
        parsed: ParsedFeedKey,
        force: Boolean,
        startGen: Long,
        scheduleNextPrefetch: Boolean,
    ): FeedSnapshot {
        val h1 = acquireSlice(key, parsed, 1, force, startGen)
        val h2 = try {
            acquireSlice(key, parsed, 2, force, startGen)
        } catch (t: Throwable) {
            h1.close()
            throw t
        }
        try {
            val p1 = h1.await()
            val p1Total = pageTotalPages(p1)
            val seenIds = HashSet<String>(maxOf(32, p1.items.size * 4))
            val items = ArrayList<Series>(p1.items.size * 2)
            for (item in p1.items) {
                if (seenIds.add(item.id)) items += item
            }
            if (!p1.hasMore || (p1Total != null && p1Total < 2)) {
                h2.close()
                val single = FeedSnapshot(
                    key = key,
                    items = items,
                    loadedPages = 1,
                    totalPages = p1Total,
                    hasMore = false,
                    ranking = p1.ranking,
                    notice = p1.notice,
                    updatedAt = clock(),
                )
                val committed = feedCache.putIfGeneration(startGen, single, seenIds)
                return if (committed) single else (feedCache.get(key) ?: single)
            }

            val p2 = try {
                h2.await()
            } catch (e: Exception) {
                RequestScope.ensureActive()
                null
            }
            if (p2 == null) {
                val degraded = FeedSnapshot(
                    key = key,
                    items = items,
                    loadedPages = 1,
                    totalPages = p1Total,
                    hasMore = p1.hasMore,
                    ranking = p1.ranking,
                    notice = p1.notice,
                    updatedAt = clock(),
                )
                val committed = feedCache.putIfGeneration(startGen, degraded, seenIds)
                return if (committed) degraded else (feedCache.get(key) ?: degraded)
            }

            var added2 = 0
            for (item in p2.items) {
                if (seenIds.add(item.id)) {
                    items += item
                    added2++
                }
            }
            val mergedRanking = mergeRanking(p1.ranking, p2.ranking)
            val resolvedTotal = pageTotalPages(p2) ?: p1Total
            val snapshot = if (added2 == 0) {
                FeedSnapshot(
                    key = key,
                    items = items,
                    loadedPages = 1,
                    totalPages = resolvedTotal,
                    hasMore = false,
                    ranking = p1.ranking,
                    notice = p1.notice,
                    updatedAt = clock(),
                )
            } else {
                val hasMore = p2.hasMore && (resolvedTotal == null || 2 < resolvedTotal)
                FeedSnapshot(
                    key = key,
                    items = items,
                    loadedPages = 2,
                    totalPages = resolvedTotal,
                    hasMore = hasMore,
                    ranking = mergedRanking,
                    notice = p1.notice.ifBlank { p2.notice },
                    updatedAt = clock(),
                )
            }
            val committed = feedCache.putIfGeneration(startGen, snapshot, seenIds)
            if (committed && scheduleNextPrefetch && snapshot.hasMore) {
                prefetchNextSliceInternal(key, snapshot, parsed, startGen)
            }
            return if (committed) snapshot else (feedCache.get(key) ?: snapshot)
        } finally {
            h1.close()
            h2.close()
        }
    }

    /**
     * Appends the next slice (`loadedPages + 1`) to the cached [FeedSnapshot] for [key].
     * Consumes already-prefetched RAM slices in `< 0.1 ms` with 0 HTTP calls, deduplicates by [Series.id],
     * merges [ComicRanking.positions] preserving earlier ranks on tie, enforces generation + contiguous page
     * invariants against concurrent `force = true` refreshes, and schedules `loadedPages + 2`.
     */
    fun loadWaterfallMore(key: String): FeedSnapshot {
        RequestScope.ensureActive()
        val parsed = FeedKeys.parse(key)
        val (startGen, current) = feedCache.getWithGeneration(key)
        if (current == null) return loadWaterfallInitial(key, force = false)
        if (!current.hasMore || (current.totalPages != null && current.loadedPages >= current.totalPages)) {
            if (!current.hasMore) return current
            return feedCache.updateIfGeneration(key, startGen) { latest, seen ->
                val base = latest ?: return@updateIfGeneration null
                base.copy(hasMore = false, updatedAt = clock()) to seen
            } ?: feedCache.get(key) ?: current
        }
        val nextPage = current.loadedPages + 1
        if (nextPage > MAX_CATALOG_PAGES) {
            return feedCache.updateIfGeneration(key, startGen) { latest, seen ->
                val base = latest ?: return@updateIfGeneration null
                base.copy(hasMore = false, updatedAt = clock()) to seen
            } ?: feedCache.get(key) ?: current
        }
        val sKey = sliceKey(key, startGen, nextPage)
        val nextSlice = sliceCache.get(sKey)
            ?: singleFlight.execute(sKey) {
                fetchRawPage(parsed, nextPage).also {
                    if (feedCache.generationOf(key) == startGen) sliceCache.put(sKey, it)
                }
            }
        val updated = feedCache.updateIfGeneration(key, startGen) { latest, cachedSeen ->
            val base = latest ?: return@updateIfGeneration null
            if (base.loadedPages != nextPage - 1) return@updateIfGeneration null
            val seenIds = cachedSeen ?: HashSet<String>(maxOf(32, base.items.size * 2)).apply {
                for (item in base.items) add(item.id)
            }
            val added = ArrayList<Series>(nextSlice.items.size)
            for (item in nextSlice.items) {
                if (seenIds.add(item.id)) added += item
            }
            val mergedItems = if (added.isEmpty()) base.items else {
                ArrayList<Series>(base.items.size + added.size).apply {
                    addAll(base.items)
                    addAll(added)
                }
            }
            val mergedRanking = mergeRanking(base.ranking, nextSlice.ranking)
            val resolvedTotal = pageTotalPages(nextSlice) ?: base.totalPages
            val stillHasMore = added.isNotEmpty() &&
                nextSlice.hasMore &&
                (resolvedTotal == null || nextPage < resolvedTotal) &&
                nextPage < MAX_CATALOG_PAGES
            FeedSnapshot(
                key = key,
                items = mergedItems,
                loadedPages = if (added.isEmpty()) base.loadedPages else nextPage,
                totalPages = resolvedTotal,
                hasMore = stillHasMore,
                ranking = mergedRanking,
                notice = base.notice,
                updatedAt = clock(),
            ) to seenIds
        }
        if (updated == null) {
            return feedCache.get(key) ?: current
        }
        sliceCache.remove(sKey)
        if (updated.hasMore) {
            prefetchNextSliceInternal(key, updated, parsed, startGen)
        }
        return updated
    }

    /** Non-blocking low-priority background warm for a feed's initial waterfall snapshot. Never throws. */
    fun prefetchFeed(key: String) {
        prefetchFeedWithScope(key, catalogPrewarmScope)
    }

    private fun prefetchFeedWithScope(key: String, scope: RequestScope) {
        if (closed) return
        val parsed = runCatching { FeedKeys.parse(key) }.getOrNull() ?: return
        if (feedCache.get(key) != null) return
        val token = "feed:$key"
        val prev = pendingPrefetches.putIfAbsent(token, scope)
        if (prev != null) {
            if (prev === scope) return
            pendingPrefetches[token] = scope
        }
        try {
            prewarmExecutor.execute {
                try {
                    if (!closed && feedCache.get(key) == null) {
                        val startGen = feedCache.generationOf(key)
                        val p1 = scope.run { fetchRawPage(parsed, 1) }
                        val seenIds = HashSet<String>(maxOf(32, p1.items.size * 2))
                        val items = ArrayList<Series>(p1.items.size)
                        for (item in p1.items) {
                            if (seenIds.add(item.id)) items += item
                        }
                        val p1Total = pageTotalPages(p1)
                        val hasMore = p1.hasMore && (p1Total == null || 1 < p1Total)
                        val snapshot = FeedSnapshot(
                            key = key,
                            items = items,
                            loadedPages = 1,
                            totalPages = p1Total,
                            hasMore = hasMore,
                            ranking = p1.ranking,
                            notice = p1.notice,
                            updatedAt = clock(),
                        )
                        feedCache.updateIfGeneration(key, startGen) { existing, _ ->
                            if (existing != null) null else snapshot to seenIds
                        }
                    }
                } catch (_: Throwable) {
                    // Best-effort background prewarm never surfaces errors to callers.
                } finally {
                    pendingPrefetches.remove(token, scope)
                }
            }
        } catch (_: Throwable) {
            pendingPrefetches.remove(token, scope)
        }
    }

    /** Non-blocking low-priority background warm for `loadedPages + 1` of an already-cached feed. Never throws. */
    fun prefetchNextSlice(key: String) {
        if (closed) return
        val (gen, snapshot) = feedCache.getWithGeneration(key)
        if (snapshot == null) return
        val parsed = runCatching { FeedKeys.parse(key) }.getOrNull() ?: return
        prefetchNextSliceInternal(key, snapshot, parsed, gen)
    }

    private fun prefetchNextSliceInternal(key: String, snapshot: FeedSnapshot, parsed: ParsedFeedKey, expectedGen: Long) {
        if (closed || !snapshot.hasMore) return
        val nextPage = snapshot.loadedPages + 1
        if (nextPage > MAX_CATALOG_PAGES || (snapshot.totalPages != null && nextPage > snapshot.totalPages)) return
        val sKey = sliceKey(key, expectedGen, nextPage)
        if (sliceCache.get(sKey) != null) return
        val token = "slice:$sKey"
        val scope = slicePrefetchScope
        if (pendingPrefetches.putIfAbsent(token, scope) != null) return
        try {
            prewarmExecutor.execute {
                try {
                    if (!closed && sliceCache.get(sKey) == null && feedCache.generationOf(key) == expectedGen) {
                        val page = scope.run { fetchRawPage(parsed, nextPage) }
                        if (!closed && feedCache.generationOf(key) == expectedGen) {
                            sliceCache.put(sKey, page)
                        }
                    }
                } catch (_: Throwable) {
                    // Best-effort background slice prefetch.
                } finally {
                    pendingPrefetches.remove(token, scope)
                }
            }
        } catch (_: Throwable) {
            pendingPrefetches.remove(token, scope)
        }
    }

    /**
     * Low-priority cancellable background prewarm once Home settles:
     * alternate library `home:*`, top [maxCategories] of [activeCategoryLib], top [maxRankBoards] of [activeRankGroup]
     * (page 1 only on single-threaded MIN_PRIORITY prewarmExecutor), and `playbackSession.profile(searchHttp)`.
     */
    fun prewarmCatalogFeeds(
        activeType: ContentType,
        activeCategoryLib: CategoryLibrary,
        activeRankGroup: RankGroup,
        maxCategories: Int = 3,
        maxRankBoards: Int = 3,
    ) {
        if (closed) return
        val newScope = RequestScope()
        val oldScope = synchronized(prewarmScopeLock) {
            catalogPrewarmScope.also { catalogPrewarmScope = newScope }
        }
        oldScope.cancelAsync(cancelExecutor)

        val altType = if (activeType == ContentType.COMIC) ContentType.SHORT else ContentType.COMIC
        val catCount = maxCategories.coerceAtLeast(0)
        val boardCount = maxRankBoards.coerceAtLeast(0)
        val keys = ArrayList<String>(1 + catCount + boardCount)
        keys += FeedKeys.home(altType)
        categories(activeCategoryLib).take(catCount).forEach { cat ->
            keys += FeedKeys.category(activeCategoryLib, cat.slug)
        }
        CatalogTaxonomy.boardsFor(activeRankGroup).take(boardCount).forEach { board ->
            keys += FeedKeys.ranking(board)
        }
        for (feedKey in keys) {
            prefetchFeedWithScope(feedKey, newScope)
        }

        val profileToken = "profile:search"
        val prevProfileScope = pendingPrefetches.putIfAbsent(profileToken, newScope)
        if (prevProfileScope == null || prevProfileScope !== newScope) {
            if (prevProfileScope != null) pendingPrefetches[profileToken] = newScope
            try {
                prewarmExecutor.execute {
                    try {
                        if (!closed) {
                            newScope.run { playbackSession.profile(searchHttp) }
                        }
                    } catch (_: Throwable) {
                        // Best-effort search device profile prewarm.
                    } finally {
                        pendingPrefetches.remove(profileToken, newScope)
                    }
                }
            } catch (_: Throwable) {
                pendingPrefetches.remove(profileToken, newScope)
            }
        }
    }

    private fun sliceKey(feedKey: String, gen: Long, page: Int): String = "$feedKey#g$gen#p$page"

    private fun pageTotalPages(page: CatalogPage): Int? = page.totalPages ?: page.ranking?.totalPages

    private fun mergeRanking(base: ComicRanking?, next: ComicRanking?): ComicRanking? {
        if (base == null) return next
        if (next == null) return base
        val positions = LinkedHashMap<String, RankPosition>(base.positions.size + next.positions.size)
        positions.putAll(base.positions)
        for ((id, pos) in next.positions) {
            positions.putIfAbsent(id, pos)
        }
        return ComicRanking(
            positions = positions,
            totalPages = maxOf(base.totalPages, next.totalPages),
            updatedText = base.updatedText.ifBlank { next.updatedText },
        )
    }

    private fun fetchRawPage(parsed: ParsedFeedKey, page: Int): CatalogPage = when (parsed) {
        is ParsedFeedKey.Home -> home(page, parsed.type)
        is ParsedFeedKey.Category -> categoryPage(parsed.library, parsed.slug, page)
        is ParsedFeedKey.Ranking -> ranking(parsed.board, page)
    }

    private fun acquireSlice(
        feedKey: String,
        parsed: ParsedFeedKey,
        page: Int,
        bypassCache: Boolean,
        expectedGen: Long,
    ): SingleFlight.Handle<CatalogPage> {
        val sKey = sliceKey(feedKey, expectedGen, page)
        if (!bypassCache) {
            sliceCache.get(sKey)?.let { return SingleFlight.completedHandle(it) }
        }
        return singleFlight.acquire(sKey) {
            fetchRawPage(parsed, page).also {
                if (feedCache.generationOf(feedKey) == expectedGen) sliceCache.put(sKey, it)
            }
        }
    }
    fun search(keyword: String, page: Int = 1, type: ContentType = ContentType.SHORT,progress: ((Int)->Unit)?=null): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..MAX_CATALOG_PAGES)
        val key=type to keyword
        val publicOffset=synchronized(publicFallbacks) {
            publicFallbacks.entries.removeAll { clock()-it.value.touched>600_000 }
            if(page==1) publicFallbacks.remove(key)
            publicFallbacks[key]?.offset?.takeIf { page>1 }
        }
        if(publicOffset!=null) return runCatching { publicSearch(keyword,page-publicOffset,type) }.getOrElse { catalogTitleSearch(keyword,page-publicOffset,type,progress) }
        val catalogSource=synchronized(catalogSearches) {
            catalogSearches.entries.removeAll { clock()-it.value.touched>300_000 || (page==1 && it.key==key) }
            key in catalogSearches
        }
        if(catalogSource) return catalogTitleSearch(keyword,page,type,progress)
        // Empty app tabs can be stale or incomplete; keep the type and fall back to the public index.
        if(type==ContentType.COMIC) return try {
            val app=appSearch(keyword,page,type)
            if(app.items.isNotEmpty() || page > 1) app
            else if(page==1) {
                val public=runCatching { publicSearch(keyword,page,type) }.getOrNull()
                if(public!=null) {
                    if(public.hasMore) synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),0) }
                    public
                } else app
            } else {
                synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),1) }
                runCatching { publicSearch(keyword,page-1,type) }.getOrDefault(app)
            }
        } catch(e: EmptySearchResponseException) {
            RequestScope.ensureActive()
            if(page==1) {
                val result=runCatching { publicSearch(keyword,page,type) }.getOrNull()
                if(result!=null) {
                    if(result.hasMore) synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),0) }
                    result
                } else catalogTitleSearch(keyword,page,type,progress)
            } else {
                synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),1) }
                runCatching { publicSearch(keyword,page-1,type) }.getOrElse { catalogTitleSearch(keyword,page-1,type,progress) }
            }
        }
        val website=synchronized(websiteSearches) {
            websiteSearches.entries.removeAll { clock()-it.value>300_000 || (page==1 && it.key==key) }
            key in websiteSearches
        }
        if(!website) try {
            val result=appSearch(keyword,page,type)
            if(result.items.isNotEmpty() || page > 1) return result
            val public=runCatching { publicSearch(keyword,page,type) }.getOrNull()
            if(public!=null) {
                if(public.hasMore) synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),0) }
                return public
            }
            return catalogTitleSearch(keyword,page,type,progress)
        } catch (e: Exception) {
            RequestScope.ensureActive()
            if(e is EmptySearchResponseException) {
                if(page==1) {
                    val result=runCatching { publicSearch(keyword,page,type) }.getOrNull()
                    if(result!=null) {
                        if(result.hasMore) synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),0) }
                        return result
                    }
                    return catalogTitleSearch(keyword,page,type,progress)
                }
                synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),1) }
                return runCatching { publicSearch(keyword,page-1,type) }.getOrElse { catalogTitleSearch(keyword,page-1,type,progress) }
            }
            if(e is SearchSessionExpiredException) throw e
            if(page>1) {
                synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),1) }
                return runCatching { publicSearch(keyword,page-1,type) }.getOrElse { catalogTitleSearch(keyword,page-1,type,progress) }
            }
            val public=runCatching { publicSearch(keyword,page,type) }.getOrNull()
            if(public!=null) {
                if(public.hasMore) synchronized(publicFallbacks) { publicFallbacks[key]=PublicFallback(clock(),0) }
                return public
            }
            return catalogTitleSearch(keyword,page,type,progress)
        }
        val data=router("$site/search/${Signer.encode(keyword)}?page=$page")
        val section=data.optJSONObject("search_(keyword)/page") ?: data.optJSONObject("search_page") ?: throw IOException("搜索数据暂不可用")
        val rows=section.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
        val items=valid(rows.objects().map(::card))
        synchronized(websiteSearches) {
            websiteSearches[key]=clock()
            while(websiteSearches.size>6) websiteSearches.remove(websiteSearches.keys.first())
        }
        val totalPages=section.optJSONObject("pagination")?.optInt("totalPages",100) ?: 100
        return CatalogPage(items,items.isNotEmpty() && page<minOf(totalPages,100))
    }
    fun searchSupplement(keyword: String,page: Int,type: ContentType): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..MAX_CATALOG_PAGES)
        return publicSearch(keyword,page,type,quick=true)
    }
    private fun publicSearch(keyword: String,page: Int,type: ContentType,quick: Boolean=false): CatalogPage {
        require(page in 1..MAX_CATALOG_PAGES)
        if (clock() < websiteSearchBlockedUntil) throw WebsiteSearchBlockedException()
        // The public endpoint intermittently serves a cached 502 for the bare page URL;
        // keep the documented web client marker in the cache key.
        val response=try {
            text("$site/api/search/result/?query=${Signer.encode(keyword)}&page=$page&client=web",
                client=if(quick) supplementHttp else http,retry=!quick)
        } catch (error: HttpStatusException) {
            if (error.status == 403 || error.status == 444) {
                websiteSearchBlockedUntil = clock() + 600_000L
                throw WebsiteSearchBlockedException()
            }
            throw error
        }
        return runCatching {
            val data=JSONObject(response)
            val rows=data.optJSONArray("searchList") ?: throw IOException("官网关键词搜索暂不可用")
            val genre=if(type==ContentType.COMIC) "205" else "203"
            val items=valid(rows.objects().filter { (it.optJSONObject("video_data") ?: it).str("genre")==genre }.map(::card))
            val totalPages=minOf(data.optInt("totalPages",page),MAX_CATALOG_PAGES)
            CatalogPage(items,data.optBoolean("hasMore",page<totalPages) && page<totalPages,
                notice="官网关键词搜索（公开接口）",foundCount=data.optInt("totalCount",items.size),totalPages=totalPages)
        }.getOrElse {
            val data=extractRouter(response).getJSONObject("loaderData")
            val section=data.optJSONObject("search_(keyword)/page") ?: data.optJSONObject("search_page") ?: throw IOException("搜索数据暂不可用")
            val rows=section.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
            val genre=if(type==ContentType.COMIC) "205" else "203"
            val items=valid(rows.objects().filter { (it.optJSONObject("video_data") ?: it).str("genre").let { value -> value.isBlank() || value==genre } }.map(::card))
            val totalPages=minOf(section.optJSONObject("pagination")?.optInt("totalPages",page) ?: page,MAX_CATALOG_PAGES)
            CatalogPage(items,items.isNotEmpty() && page<totalPages,notice="官网关键词搜索",totalPages=totalPages)
        }
    }
    private fun websiteKeywordCandidates(keyword: String,type: ContentType): List<Series> {
        return runCatching { publicSearch(keyword,1,type).items }.getOrElse {
            val data=router("$site/search/${Signer.encode(keyword)}?page=1")
            val section=data.optJSONObject("search_(keyword)/page") ?: data.optJSONObject("search_page") ?: throw IOException("搜索数据暂不可用")
            if(section.has("isSuccess") && !section.optBoolean("isSuccess")) throw IOException("官网关键词搜索暂不可用")
            val rows=section.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
            val genre=if(type==ContentType.COMIC) "205" else "203"
            valid(rows.objects().filter { (it.optJSONObject("video_data") ?: it).str("genre")==genre }.map(::card))
        }
    }
    @Synchronized private fun catalogTitleSearch(keyword: String,page: Int,type: ContentType,progress: ((Int)->Unit)?): CatalogPage {
        val key=type to keyword
        val supplement=synchronized(catalogSearches) { catalogSearches[key] } ?: try {
            CatalogSearch(clock(),websiteKeywordCandidates(keyword,type),true)
        } catch(e: Exception) {
            RequestScope.ensureActive(); CatalogSearch(clock(),emptyList(),false)
        }
        val index=titleCatalogs[type]?.takeIf { clock()-it.touched in 0..600_000 }
            ?: TitleCatalog(clock()).also { titleCatalogs[type]=it }
        while(!index.complete) {
            if(index.sourceSlugs==null) index.sourceSlugs=listOf("")
            if(index.sourceIndex>=index.sourceSlugs!!.size) {
                val discovered=categorySlugs[type].orEmpty()
                index.sourceSlugs=(listOf("")+discovered).distinct()
            }
            if(index.sourceIndex>=index.sourceSlugs!!.size) { index.complete=true; break }
            if(index.nextPage>MAX_CATALOG_PAGES) throw IOException("官网片库超过安全分页上限，请缩小关键词范围后重试")
            RequestScope.ensureActive()
            val slug=index.sourceSlugs!![index.sourceIndex]
            val result=try { category(index.nextPage,type,slug.ifBlank { null }) } catch(e: Exception) {
                RequestScope.ensureActive()
                if(slug.isBlank()) throw e
                index.notice="部分分类暂不可用，已跳过并继续搜索；刷新可重试"
                index.sourceIndex++; index.nextPage=1; index.complete=index.sourceIndex>=index.sourceSlugs!!.size
                continue
            }
            if(result.items.isEmpty()) {
                if(index.sourceSlugs!!.size==1) {
                    val discovered=categorySlugs[type].orEmpty()
                    index.sourceSlugs=(listOf("")+discovered).distinct()
                }
                if(!result.hasMore) { index.sourceIndex++; index.nextPage=1; index.complete=index.sourceIndex>=index.sourceSlugs!!.size; continue }
                throw IOException("官网片库数据不完整，请稍后重试")
            }
            RequestScope.ensureActive()
            result.items.forEach { index.items.putIfAbsent(it.id,it) }
            if(index.sourceSlugs!!.size==1) {
                val discovered=categorySlugs[type].orEmpty()
                index.sourceSlugs=(listOf("")+discovered).distinct()
            }
            index.nextPage++
            if(!result.hasMore) { index.sourceIndex++; index.nextPage=1 }
            index.complete=index.sourceIndex>=index.sourceSlugs!!.size
            index.touched=clock()
            progress?.invoke(index.items.size)
        }
        val items=index.items.values.toList()
        // Keyword search can find new seasons absent from category pages and abbreviated titles.
        val matches=valid(supplement.candidates+items.filter { SearchCatalog.relevance(it,keyword)<4 })
            .sortedBy { SearchCatalog.relevance(it,keyword) }
        synchronized(catalogSearches) {
            catalogSearches[key]=supplement.copy(touched=clock())
            while(catalogSearches.size>6) catalogSearches.remove(catalogSearches.keys.first())
        }
        return CatalogPage(matches.drop((page-1)*24).take(24),page*24<matches.size,
            notice=listOf(if(supplement.keywordAvailable) "官网关键词搜索＋公开片库" else "关键词搜索暂不可用 · 官网片库", "已检索 ${items.size} 部", index.notice).filter { it.isNotBlank() }.joinToString(" · "))
    }
    private fun appSearch(keyword: String, page: Int, type: ContentType): CatalogPage {
        RequestScope.ensureActive()
        var identity = playbackSession.profile(searchHttp)
        val cursor = synchronized(searchCursors) {
            val now = clock()
            searchCursors.entries.removeAll {
                now - it.value.updatedAt !in 0..300_000 || it.value.identity !== identity ||
                    (page == 1 && it.key.first == type && it.key.second == keyword)
            }
            searchCursors[Triple(type, keyword, page - 1)]
        }
        if (page > 1 && cursor == null) throw SearchSessionExpiredException()
        if (cursor != null && !cursor.hasMore) {
            synchronized(searchCursors) {
                searchCursors[Triple(type, keyword, page)] = cursor.copy(updatedAt = clock())
                while (searchCursors.size > 100) searchCursors.remove(searchCursors.keys.first())
            }
            return CatalogPage(emptyList(), false)
        }
        fun requestAppSearch(profile: PlaybackDeviceSession.Profile): String {
            val values = profile.values.toMutableMap()
            for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) values[k] = "72232"
            values["version_name"] = "7.2.2.32"
            val activeSigner = synchronized(searchCursors) {
                searchSigner?.takeIf { it.first === profile }?.second
                    ?: Signer(clock).also { searchSigner = profile to it }
            }
            values.putAll(
                linkedMapOf(
                    "query" to keyword,
                    "count" to "20",
                    "offset" to (cursor?.offset ?: ((page - 1) * 20)).toString(),
                    "tab_type" to type.searchTab.toString(),
                    "bookshelf_search_plan" to "4",
                    "use_correct" to "true",
                    "user_is_login" to "0",
                )
            )
            cursor?.let {
                if (it.searchId.isNotBlank()) values["search_id"] = it.searchId
                if (it.passback.isNotBlank()) values["passback"] = it.passback
            }
            val signed = activeSigner.sign("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v", values)
            return text(signed.url, signed, client = searchHttp, cookieHeader = profile.cookie)
        }
        var response = requestAppSearch(identity)
        if (response.isBlank() && page == 1) {
            val refreshed = playbackSession.refresh(searchHttp, identity)
            if (refreshed !== identity) {
                identity = refreshed
                response = requestAppSearch(identity)
            }
        }
        if (response.isBlank()) throw EmptySearchResponseException()
        val data = try { JSONObject(response) } catch (e: org.json.JSONException) { throw IOException("搜索接口返回了无法读取的数据，请稍后重试", e) }
        if (data.optInt("code", -1) != 0) throw IOException("搜索接口暂不可用")
        val tabs = data.optJSONArray("search_tabs") ?: data.optJSONObject("data")?.optJSONArray("search_tabs") ?: throw IOException("搜索格式异常")
        val tab = tabs.objects().firstOrNull { it.optInt("tab_type") == type.searchTab } ?: throw IOException("${type.label}搜索暂不可用")
        val list = mutableListOf<Series>()
        for (cell in (tab.optJSONArray("data") ?: JSONArray()).objects()) {
            val cells = mutableListOf(cell)
            runCatching { JSONObject(cell.str("lynx_data")).optJSONArray("cell_data")?.objects() }.getOrNull()?.let { cells.addAll(it) }
            for (row in cells) {
                val videos = row.optJSONArray("video_data")?.objects() ?: row.optJSONObject("video_data")?.let { listOf(it) } ?: emptyList()
                for (video in videos) {
                    val id = video.str("series_id_str").ifEmpty { video.str("series_id").ifEmpty { row.str("book_id_str").ifEmpty { row.str("book_id").ifEmpty { row.str("search_result_id") } } } }
                    val title = video.str("series_name").ifEmpty { video.str("series_title").ifEmpty { video.str("title").ifEmpty {
                        if (videos.size == 1) row.optJSONObject("search_high_light")?.optJSONObject("title")?.str("text").orEmpty().ifEmpty { row.str("cell_name") } else ""
                    } } }
                    val count = video.optInt("episode_cnt")
                    val tags = video.str("sub_title").ifEmpty { video.str("category") }
                    val cleanTitle = if ('<' !in title && '&' !in title && !title.contains("  ") && '\n' !in title && '\r' !in title && '\t' !in title) {
                        title.trim()
                    } else {
                        org.jsoup.Jsoup.parse(title).text().trim()
                    }
                    list += Series(
                        id,
                        cleanTitle,
                        cleanUrl(video.str("cover").ifEmpty { video.str("cover_url").ifEmpty { video.str("series_cover") } }),
                        video.str("video_desc").ifEmpty { video.str("series_intro") },
                        if (count > 0) "全 $count 集" else video.str("rec_text"),
                        tags,
                    )
                }
            }
        }
        val hasMore = tab.optBoolean("has_more", false)
        synchronized(searchCursors) {
            searchCursors[Triple(type, keyword, page)] = SearchCursor(
                tab.str("search_id"),
                tab.str("passback"),
                tab.str("next_offset").toIntOrNull(),
                clock(),
                hasMore,
                identity,
            )
            while (searchCursors.size > 100) searchCursors.remove(searchCursors.keys.first())
        }
        return CatalogPage(valid(list), hasMore && page < MAX_CATALOG_PAGES)
    }
    private fun Throwable.isBlockedWebsitePage(): Boolean =
        this is WebsitePageException || (this is HttpStatusException && (status == 403 || status == 444))

    private fun Series.listedEpisodeCount(): Int =
        LISTED_EPISODE_PATTERN.find(badge)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun detail(series: Series, force: Boolean = false): Detail = detail(series.id, series, force)

    /**
     * Queries Hongguo's authoritative `single_col_same_ip_series` (`系列剧`) table for [id].
     * Returns ONLY the official seasons belonging to the exact same production (including [id] itself
     * with its exact `season_index`), or an empty list when [id] is a standalone single-season work.
     */
    fun seriesSeasons(id: String, force: Boolean = false): List<RelatedWork> {
        require(isNumericId(id))
        if (!force) {
            synchronized(seriesSeasonsCache) {
                seriesSeasonsCache[id]?.takeIf { clock() - it.first in 0..1_800_000L }?.second
            }?.let { return it }
        }
        var failure: Exception? = null
        val values = VendorConstants.device.toMutableMap().apply {
            for (key in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
                put(key, "73532")
            }
            put("version_name", "7.3.5.32")
            putAll(
                mapOf(
                    "scene" to "10",
                    "from" to "single_col_same_ip_series",
                    "offset" to "0",
                    "limit" to "0",
                    "total_chapter_num" to "0",
                    "current_chapter_num" to "0",
                    "post_id" to "0",
                    "is_horizontal_screen" to "false",
                    "bookstore_tab" to "0",
                    "bookstore_tab_type" to "0",
                    "book_id" to id,
                    "filter_ids" to id,
                )
            )
        }
        for (host in listOf(
            "api5-normal-sinfonlinec.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
        )) {
            RequestScope.ensureActive()
            try {
                val request = signer.sign("https://$host/reading/bookapi/plan/v:version/", values)
                val raw = text(request.url, request, client = playbackModelHttp)
                if (raw.isBlank()) {
                    failure = IOException("系列剧接口暂无响应")
                    continue
                }
                val rows = RelatedWorks.parseSeriesSeasons(raw)
                synchronized(seriesSeasonsCache) {
                    seriesSeasonsCache.remove(id)
                    while (seriesSeasonsCache.size >= 32) seriesSeasonsCache.remove(seriesSeasonsCache.keys.first())
                    seriesSeasonsCache[id] = clock() to rows
                }
                return rows
            } catch (problem: Exception) {
                RequestScope.ensureActive()
                failure = problem
            }
        }
        throw failure ?: IOException("系列剧暂不可用")
    }

    data class ResolvedCollection(
        val collection: SeasonCollection?,
        val authoritative: Boolean,
    )

    data class DetailWithSeasons(
        val detail: Detail,
        val collection: ResolvedCollection?,
    )

    /**
     * Fetches [detail] and [resolveSeasonCollection] concurrently under a linked scope.
     * If [detail] fails, the in-flight seasons lookup is cancelled immediately.
     * If [resolveSeasonCollection] fails with a non-cancellation I/O error, [DetailWithSeasons.collection]
     * degrades cleanly to null rather than failing detail load.
     */
    fun detailWithSeasons(series: Series, force: Boolean = false): DetailWithSeasons {
        require(isNumericId(series.id))
        RequestScope.ensureActive()
        val callerScope = RequestScope.current()
        val seasonsScope = callerScope?.child() ?: RequestScope()
        val seasonsFuture: Future<Result<ResolvedCollection>>? = try {
            feedExecutor.submit<Result<ResolvedCollection>> {
                runCatching {
                    seasonsScope.run {
                        resolveSeasonCollection(
                            series = series,
                            currentEpisodeCount = series.listedEpisodeCount(),
                            force = force,
                        )
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            seasonsScope.detachFromParent()
            null
        }
        var completed = false
        var timedOut = false
        try {
            val detailResult = detail(series, force)
            val seasonsResult: Result<ResolvedCollection>? = if (seasonsFuture == null) {
                null
            } else {
                var fetched: Result<ResolvedCollection>? = null
                val waitDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DETAIL_SEASONS_WAIT_CAP_MS)
                while (fetched == null) {
                    RequestScope.ensureActive()
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(waitDeadlineNanos - System.nanoTime())
                    if (remainingMs <= 0L) {
                        timedOut = true
                        break
                    }
                    try {
                        fetched = seasonsFuture.get(minOf(50L, remainingMs), TimeUnit.MILLISECONDS)
                    } catch (_: TimeoutException) {
                        // Re-check cancellation and cap deadline cleanly.
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("请求已取消", e)
                    } catch (e: Exception) {
                        fetched = Result.failure(e)
                    }
                }
                fetched
            }
            if (seasonsResult != null && seasonsResult.isFailure) {
                RequestScope.ensureActive()
            }
            val resolved = seasonsResult?.getOrNull()?.let { rc ->
                val col = rc.collection
                if (col != null && detailResult.episodes.isNotEmpty()) {
                    val patched = col.seasons.map { work ->
                        if (work.series.id == detailResult.series.id) {
                            work.copy(episodeCount = detailResult.episodes.size)
                        } else {
                            work
                        }
                    }
                    rc.copy(collection = col.copy(seasons = patched))
                } else {
                    rc
                }
            }
            completed = true
            return DetailWithSeasons(detailResult, resolved)
        } finally {
            if (!completed || timedOut) {
                seasonsFuture?.cancel(true)
                if (cancelExecutorLazy.isInitialized()) seasonsScope.cancelAsync(cancelExecutor) else seasonsScope.cancel()
            } else {
                seasonsScope.detachFromParent()
            }
        }
    }

    /**
     * Resolves the official [SeasonCollection] for [series] using `系列剧` first so same-IP remakes
     * sharing the same title stem never contaminate the collection or auto-next playback.
     * Falls back to hardened `related()` only if `seriesSeasons()` fails with an I/O error.
     */
    fun resolveSeasonCollection(series: Series, currentEpisodeCount: Int = 0, force: Boolean = false): ResolvedCollection {
        return try {
            val official = seriesSeasons(series.id, force = force)
            ResolvedCollection(
                collection = RelatedWorks.fromOfficialSeasons(series, official, currentEpisodeCount),
                authoritative = true,
            )
        } catch (primaryFailure: Exception) {
            RequestScope.ensureActive()
            val fallbackRows = related(series.id, force = force)
            ResolvedCollection(
                collection = RelatedWorks.seasonCollection(series, fallbackRows, currentEpisodeCount),
                authoritative = false,
            )
        }
    }

    fun related(id: String, force: Boolean = false): List<RelatedWork> {
        require(isNumericId(id))
        if (!force) {
            synchronized(relatedCache) {
                relatedCache[id]?.takeIf { clock() - it.first in 0..1_800_000L }?.second
            }?.let { return it }
        }
        var failure: Exception? = null
        val values = VendorConstants.device.toMutableMap().apply {
            for (key in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
                put(key, "72232")
            }
            put("version_name", "7.2.2.32")
            putAll(
                mapOf(
                    "scene" to "10",
                    "from" to "detail_page_more_related",
                    "book_id" to id,
                    "new_search_middle_page" to "false",
                    "bookstore_tab_type" to "0",
                    "bookstore_tab" to "0",
                    "search_middle_page_version" to "0",
                    "pad_column_detail" to "0",
                    "hot_word_exchange" to "false",
                    "device_level" to "3",
                    "limit" to "0",
                    "offset" to "0",
                    "is_horizontal_screen" to "false",
                    "reader_single_col_from_ip_strategy" to "false",
                )
            )
        }
        for (host in listOf(
            "api5-normal-sinfonlinec.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
        )) {
            RequestScope.ensureActive()
            try {
                val request = signer.sign("https://$host/reading/bookapi/plan/v:version/", values)
                val raw = text(request.url, request, client = playbackModelHttp)
                if (raw.isBlank()) {
                    failure = IOException("相关作品接口暂无响应")
                    continue
                }
                val rows = RelatedWorks.parse(raw, id)
                synchronized(relatedCache) {
                    relatedCache.remove(id)
                    while (relatedCache.size >= 16) relatedCache.remove(relatedCache.keys.first())
                    relatedCache[id] = clock() to rows
                }
                return rows
            } catch (problem: Exception) {
                RequestScope.ensureActive()
                failure = problem
            }
        }
        throw failure ?: IOException("相关作品暂不可用")
    }

    fun detail(id: String): Detail = detail(id, Series(id, ""), force = false)

    private fun cacheDetail(id: String, result: Detail): Detail {
        synchronized(detailCache) {
            detailCache.remove(id)
            while (detailCache.size >= 24) detailCache.remove(detailCache.keys.first())
            detailCache[id] = clock() to result
        }
        return result
    }

    private fun detail(id: String, selected: Series, force: Boolean = false): Detail {
        require(isNumericId(id))
        val minExpected = selected.listedEpisodeCount()
        if (!force) {
            synchronized(detailCache) {
                detailCache[id]?.takeIf { clock() - it.first in 0..1_800_000L }?.second
            }?.let { cached ->
                if (cached.episodes.size >= minExpected) {
                    return if (cached.series.title.isBlank() && selected.title.isNotBlank()) {
                        cached.copy(series = selected.copy(id = id))
                    } else cached
                }
            }
        }
        if (clock() < websiteDetailBlockedUntil) {
            try {
                return cacheDetail(id, Detail(selected.copy(id = id), directoryEpisodes(id, minExpected)))
            } catch (directoryFailure: Exception) {
                RequestScope.ensureActive()
                try { return cacheDetail(id, appDetail(id)) } catch (fallbackFailure: Exception) {
                    RequestScope.ensureActive()
                    throw IOException("官网和备用详情接口均暂不可用，请稍后重试", directoryFailure).also {
                        it.addSuppressed(fallbackFailure)
                    }
                }
            }
        }
        try {
            val o=router("$site/detail?series_id=$id").optJSONObject("detail_page")?.optJSONObject("seriesDetail") ?: throw IOException("剧集详情暂不可用")
            if(o.str("series_id").let { it.isNotEmpty() && it!=id }) throw IOException("剧集信息不匹配")
            val expectedCount=maxOf(o.optInt("episode_cnt"),o.optJSONObject("series_episode_info")?.optInt("episode_cnt") ?: 0)
            val webIds=o.optJSONArray("vid_list")?.let { raw -> (0 until raw.length()).map { raw.optString(it) } }.orEmpty()
            val episodes=webIds.takeIf { validEpisodeIds(it,expectedCount) } ?: directoryEpisodes(id,expectedCount)
            return cacheDetail(id, Detail(card(o).copy(id=id),episodes))
        } catch(websiteFailure: Exception) {
            RequestScope.ensureActive()
            if (websiteFailure.isBlockedWebsitePage()) {
                websiteDetailBlockedUntil = clock() + 600_000L
                try {
                    return cacheDetail(id, Detail(selected.copy(id=id), directoryEpisodes(id, minExpected)))
                } catch(directoryFailure: Exception) {
                    RequestScope.ensureActive()
                    try { return cacheDetail(id, appDetail(id)) } catch(fallbackFailure: Exception) {
                        RequestScope.ensureActive()
                        throw IOException("官网和备用详情接口均暂不可用，请稍后重试", directoryFailure).also {
                            it.addSuppressed(websiteFailure)
                            it.addSuppressed(fallbackFailure)
                        }
                    }
                }
            }
            try { return cacheDetail(id, appDetail(id)) } catch(fallbackFailure: Exception) {
                RequestScope.ensureActive()
                try {
                    return cacheDetail(id, Detail(selected.copy(id=id), directoryEpisodes(id, minExpected)))
                } catch(directoryFailure: Exception) {
                    RequestScope.ensureActive()
                    throw IOException("官网和备用详情接口均暂不可用，请稍后重试", fallbackFailure).also {
                        it.addSuppressed(websiteFailure)
                        it.addSuppressed(directoryFailure)
                    }
                }
            }
        }
    }
    private fun validEpisodeIds(ids: List<String>, expectedCount: Int): Boolean =
        ids.isNotEmpty() && ids.size>=expectedCount && ids.distinct().size==ids.size && ids.all { isNumericId(it) }

    private fun directoryEpisodes(id: String, expectedCount: Int): List<String> {
        // The website can expose only preview tokens; keep its metadata and get the full ordered directory.
        var failure: IOException?=null
        var unavailable101104 = false
        for(host in listOf("api5-normal-sinfonlinea.fqnovel.com","api5-normal-sinfonlineb.fqnovel.com")) {
            RequestScope.ensureActive()
            val request=signer.sign("https://$host/reading/bookapi/directory/all_items/v/",
                VendorConstants.device+mapOf("book_id" to id,"need_version" to "true"))
            try {
                val body=text(request.url,request,client=playbackModelHttp,retry=false)
                val root=try { JSONObject(body) } catch(error: org.json.JSONException) { throw IOException("完整分集响应格式异常",error) }
                val code=root.optInt("code",root.optInt("Code",-1))
                val data=root.optJSONObject("data") ?: run {
                    if (code == 101104) unavailable101104 = true
                    throw IOException(if (code == 101104) "当前剧集完整目录暂不可用（代码 101104）" else "完整分集为空")
                }
                if(code!=0 || data.str("book_id").let { it.isNotEmpty() && it!=id }) {
                    if (code == 101104) unavailable101104 = true
                    throw IOException(if (code == 101104) "当前剧集完整目录暂不可用（代码 101104）" else "完整分集与所选剧集不匹配")
                }
                val rows=data.optJSONArray("item_data_list") ?: throw IOException("完整分集为空")
                val ids=(0 until rows.length()).map { rows.optJSONObject(it)?.str("item_id").orEmpty() }
                if(!validEpisodeIds(ids,expectedCount)) throw IOException("完整分集数据缺失或异常")
                return ids
            } catch(error: IOException) {
                RequestScope.ensureActive()
                if(error is HttpStatusException && !NetworkRetry.isTransient(error)) throw error
                failure=error
            }
        }
        if (unavailable101104) throw IOException("当前剧集完整目录暂不可用（代码 101104），请返回重试或选择其他剧集", failure)
        throw IOException("完整分集暂不可用",failure)
    }
    private fun appDetail(id: String): Detail {
        val biz=JSONObject("""{"detail_page_version":0,"disable_digg_stat":false,"image_shrink_datas_str":"W3siaW1hZ2VfdHlwZSI6MywiaW1hZ2Vfd2lkdGgiOjkwMCwic2hyaW5rX3R5cGUiOjN9LHsiaW1hZ2VfdHlwZSI6NCwiaW1hZ2Vfd2lkdGgiOjcyLCJzaHJpbmtfdHlwZSI6NH1d\n","need_all_video_definition":false,"need_mp4_align":false,"screen_width_px":"900","source":7,"use_os_player":false,"use_server_dns":false}""")
        val payload=JSONObject().put("biz_param",biz).put("dr_scene","preload").put("series_id",id).toString().toByteArray()
        val signed=signer.sign("https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_detail/preload/v1",VendorConstants.device,payload)
        val data=JSONObject(text(signed.url,signed))
        if(data.optInt("code",data.optInt("Code",-1))!=0) throw IOException("备用详情接口未返回可用数据")
        val video=data.optJSONObject("data")?.optJSONObject(id)?.optJSONObject("video_data") ?: throw IOException("备用接口未返回所选剧集")
        val series=card(video)
        if(series.id!=id || series.title.isBlank() || video.str("series_id_str").let { it.isNotEmpty() && it!=id }) throw IOException("备用剧集信息不匹配")
        val rows=(video.optJSONArray("video_list") ?: throw IOException("备用分集列表为空")).objects().sortedBy { it.optInt("vid_index") }
        if(rows.isEmpty() || video.optInt("episode_cnt")!=rows.size || rows.withIndex().any { (index,row) -> row.optInt("vid_index")!=index+1 || row.str("series_id")!=id }) throw IOException("备用分集数据不完整")
        val episodes=rows.map { it.str("vid") }
        if(episodes.any { !isNumericId(it) } || episodes.distinct().size!=episodes.size) throw IOException("备用分集数据异常")
        return Detail(series,episodes)
    }
    fun stream(id: String, maxQuality: Int = 1080): StreamInfo {
        var failure: IOException?=null
        repeat(3) {
            try { return streamOnce(id,maxQuality) }
            catch(e: ProviderPlaybackException) { throw e }
            catch(e: IOException) {
                if(!e.message.orEmpty().contains("没有播放资源")) throw e
                failure=e
            }
        }
        throw failure ?: IOException("没有播放资源")
    }
    private fun streamOnce(id: String, maxQuality: Int): StreamInfo {
        require(isNumericId(id))
        val identity=playbackSession.freshProfile(http)
        var model: JSONObject?=null
        var primaryFailure: IOException?=null
        var sawEmptyPrimary=false
        for(host in MULTI_VIDEO_MODEL_HOSTS) {
            RequestScope.ensureActive()
            try {
                val candidate=readPlaybackModel(playbackRequest(identity,id,host),id)
                if(candidate!=null) {
                    model=candidate
                    break
                }
                sawEmptyPrimary=true
                break
            } catch(error: IOException) {
                RequestScope.ensureActive()
                if(!NetworkRetry.isTransient(error)) throw error
                if(primaryFailure==null) primaryFailure=error
                else if(error!==primaryFailure) primaryFailure.addSuppressed(error)
            }
        }
        if(model==null) {
            if(sawEmptyPrimary) {
                val renewed=playbackSession.freshProfile(http)
                return singleEpisodePlayback(renewed,id,maxQuality)
            }
            // A transport failure does not invalidate the registered playback identity.
            val failure=primaryFailure ?: IOException("播放接口暂不可用")
            return try { singleEpisodePlayback(identity,id,maxQuality) } catch(backupFailure: IOException) {
                if(backupFailure!==failure) backupFailure.addSuppressed(failure)
                throw backupFailure
            }
        }
        return try { streamFromModel(model,maxQuality) } catch(_: IncompatiblePlaybackCodecException) {
            singleEpisodePlayback(identity,id,maxQuality)
        }
    }

    private fun readPlaybackModel(request: Signer.Request, id: String, singleEpisode: Boolean=false): JSONObject? {
        RequestScope.ensureActive()
        val response=text(request.url,request,client=playbackModelHttp,retry=false,honorEmptyBackoff=true)
        if(response.isBlank()) return null
        val result=try { JSONObject(response) }
        catch(error: org.json.JSONException) { throw IOException("播放接口返回格式异常",error) }
        return playbackModel(result,id,singleEpisode)
    }
    private fun playbackModel(result: JSONObject, id: String, singleEpisode: Boolean=false): JSONObject {
        val sourceCode=result.optInt("Code",result.optInt("code",0))
        if(sourceCode!=0) throw ProviderPlaybackException(sourceCode)
        val outer=result.optJSONObject("data") ?: throw IOException("播放信息为空")
        val map=outer.optJSONObject("1004") ?: outer.optJSONObject("video_model_data") ?: outer
        val entry=if(singleEpisode && outer.has("video_model")) outer else map.optJSONObject(id)
        if(entry==null || listOf("video_id","vid").any { key -> entry.str(key).let { it.isNotEmpty() && it!=id } })
            throw IOException("片源未返回所选分集，请稍后重试")
        return when(val rawModel=entry.opt("video_model")) {
            is JSONObject -> rawModel
            is String -> runCatching { JSONObject(rawModel) }.getOrElse { throw IOException("播放模型格式异常",it) }
            else -> throw IOException("片源未返回所选分集，请稍后重试")
        }
    }
    private fun singleEpisodePlayback(identity: PlaybackDeviceSession.Profile, id: String, maxQuality: Int): StreamInfo {
        RequestScope.ensureActive()
        // The current single-episode request follows N3urda/hongguoTV Kotlin 0.16.30.
        val payload="""{"video_id":"$id","video_id_type":0,"device_level":4,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"video_platform":1024,"source":4,"from_video_id":""}""".toByteArray(Charsets.UTF_8)
        val compressed=java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(payload) }
        }.toByteArray()
        fun requestModel(host: String): JSONObject? {
            RequestScope.ensureActive()
            val signed=playbackSigner.signPost(
                "https://$host/novel/player/video_model/v1/",
                playbackProfile(identity),compressed,
            ).let { it.copy(headers=it.headers+mapOf(
                "User-Agent" to playbackUserAgent,
                "Accept" to "application/json", "Content-Encoding" to "gzip",
            )) }
            return readPlaybackModel(signed,id,singleEpisode=true)
        }
        var preloadFailure: IOException?=null
        var resolvedModel: JSONObject?=null
        for(host in SINGLE_VIDEO_MODEL_HOSTS) {
            RequestScope.ensureActive()
            try {
                val candidate=requestModel(host)
                if(candidate!=null) {
                    resolvedModel=candidate
                    break
                }
            } catch(error: IOException) {
                RequestScope.ensureActive()
                if(!NetworkRetry.isTransient(error)) {
                    preloadFailure?.takeIf { it!==error }?.let(error::addSuppressed)
                    throw error
                }
                if(preloadFailure==null) preloadFailure=error
                else if(error!==preloadFailure) preloadFailure.addSuppressed(error)
            }
        }
        val model=resolvedModel ?: throw (preloadFailure ?: IOException("播放接口返回为空，请稍后重试"))
        return try {
            try { streamFromModel(model,maxQuality) }
            catch(_: IncompatiblePlaybackCodecException) { compatibleVod(model,maxQuality) }
        } catch(error: IOException) {
            RequestScope.ensureActive()
            // A model without a compatible rendition must not restart the model requests.
            throw IOException("兼容接口仍未提供电视可播放的清晰度，请稍后重试或选择其他剧集",error)
        }
    }

    private fun vodEndpoints(model: JSONObject): List<okhttp3.HttpUrl> {
        val raw=model.opt("fallback_api")
        val urls=when(raw) {
            is JSONObject -> listOf(raw.str("fallback_api"))
            is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
            is String -> listOf(runCatching { JSONObject(raw).str("fallback_api") }.getOrDefault(raw))
            else -> emptyList()
        }
        return urls.mapNotNull { cleanUrl(it).toHttpUrlOrNull() }
            .filter { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
    }

    private fun vodModel(url: okhttp3.HttpUrl, client: OkHttpClient = playbackModelHttp): JSONObject? =
        JSONObject(text(url.toString(), client = client, retry = false)).optJSONObject("video_info")?.optJSONObject("data")

    private fun compatibleVod(model: JSONObject, maxQuality: Int, opportunistic: Boolean = false): StreamInfo {
        val endpoint=vodEndpoints(model).firstOrNull() ?: throw IncompatiblePlaybackCodecException()
        val client=if(opportunistic) supplementHttp else playbackModelHttp
        for(codec in listOf("1","3")) {
            RequestScope.ensureActive()
            val url=endpoint.newBuilder().setQueryParameter("codec_type",codec).build()
            val data=try { vodModel(url, client) }
            catch(error: org.json.JSONException) { throw IOException("兼容播放信息格式异常",error) }
            if(data==null) continue
            try { return streamFromModel(data,maxQuality,fromVod=true) }
            catch(_: IncompatiblePlaybackCodecException) { continue }
        }
        throw IncompatiblePlaybackCodecException()
    }

    private fun streamFromModel(model: JSONObject, maxQuality: Int, fromVod: Boolean=false): StreamInfo {
        val inlineList=model.opt("video_list")
        val inlineRows=when(val list=inlineList) {
            is JSONArray -> list.objects()
            is JSONObject -> list.keys().asSequence()
                .sortedWith(compareBy<String>({ it.substringAfterLast('_').toIntOrNull() ?: Int.MAX_VALUE }, { it }))
                .mapNotNull { list.optJSONObject(it) }
                .toList()
            else -> emptyList()
        }
        val completeInline=inlineRows.size==when(inlineList) {
            is JSONArray -> inlineList.length()
            is JSONObject -> inlineList.length()
            else -> 0
        }
        val inline=inlineRows.isNotEmpty()
        var info: JSONObject?=if(inline) {
            JSONObject().put("key_seed",model.str("key_seed")).put("video_list",JSONObject().apply {
                inlineRows.forEachIndexed { index,row -> put("video_$index",row) }
            })
        } else null
        var fallbackFailure: Throwable?=null
        if(info==null && !fromVod) {
            for(fallback in vodEndpoints(model)) {
                try {
                    info=vodModel(fallback)
                    if(info!=null) break
                } catch(e: Exception) {
                    RequestScope.ensureActive()
                    fallbackFailure=e
                }
            }
        }
        val videoInfo=info ?: throw IOException("没有播放资源",fallbackFailure)
        val videoList=videoInfo.optJSONObject("video_list") ?: throw IOException("没有可用清晰度")
        // ByteVC2 resources can expose playable audio but no video track in Android's MP4 extractor.
        // Keep missing legacy codec labels usable, but never select a known incompatible variant.
        val entries=videoList.keys().asSequence()
            .sortedWith(compareBy<String>({ it.substringAfterLast('_').toIntOrNull() ?: Int.MAX_VALUE }, { it }))
            .mapNotNull { k -> videoList.optJSONObject(k)?.let { k to it } }
            .toList()
        fun incompatible(item: JSONObject): Boolean {
            val codec=listOf(item.str("codec_type"),item.str("gear_des_key"),item.optJSONObject("video_meta")?.str("codec_type").orEmpty()).joinToString(" ").lowercase()
            return codec.contains("bytevc2") || BVC2_PATTERN.containsMatchIn(codec)
        }
        val compatible=entries.filterNot { incompatible(it.second) }
        val byteVc2Only=entries.isNotEmpty() && compatible.isEmpty() && entries.size==videoList.length() &&
            (!inline || completeInline) && entries.all { it.second.str("main_url").isNotEmpty() }
        // Validate the same URL/key requirements before classifying an otherwise usable
        // model as codec-incompatible. Invalid metadata alone must not start another request.
        data class ParsedRow(
            val quality: Int,
            val keyName: String,
            val item: JSONObject,
            val codec: String,
            val bitrate: Int,
            val width: Int,
            val height: Int,
            val size: Long,
        )
        val rows=(if(byteVc2Only) entries else compatible).filter { it.second.str("main_url").isNotEmpty() }.map { (k,o) ->
            val meta=o.optJSONObject("video_meta")
            val dimensions=listOfNotNull(o,meta).flatMap { m ->
                listOf(m.optInt("vwidth") to m.optInt("vheight"),m.optInt("width") to m.optInt("height"))
            }.firstOrNull { (width,height) -> width>0 && height>0 }
            val quality=dimensions?.let { (width,height) -> minOf(width,height) }
                ?: qualityNumber(o.str("quality_desc").ifEmpty { o.str("height").ifEmpty { o.str("vheight").ifEmpty { o.str("quality").ifEmpty { meta?.str("definition").orEmpty().ifEmpty { k } } } } })
            val codec=o.str("codec_type").ifEmpty { meta?.str("codec_type").orEmpty() }
            val bitrate=o.optInt("bitrate").takeIf { it>0 }
                ?: meta?.optInt("bitrate")?.takeIf { it>0 }
                ?: o.optInt("real_bitrate").takeIf { it>0 }
                ?: meta?.optInt("real_bitrate")?.takeIf { it>0 }
                ?: 0
            val size=o.optLong("size").takeIf { it>0L } ?: meta?.optLong("size")?.takeIf { it>0L } ?: 0L
            ParsedRow(quality,k,o,codec,bitrate,dimensions?.first ?: 0,dimensions?.second ?: 0,size)
        }.sortedByDescending { it.quality }.toList()
        data class Variant(val resolution: Int,val candidate: StreamCandidate)
        fun candidateUrls(item: JSONObject): List<String> {
            val urls=mutableListOf<String>()
            fun add(value: String) { if(value.isNotBlank()) urls+=cleanUrl(value) }
            add(item.str("main_url"))
            add(item.str("backup_url"))
            add(item.str("backup_url_1"))
            when(val raw=item.opt("backup_url_list")) {
                is JSONArray -> (0 until raw.length()).forEach { index -> add(raw.optString(index,"")) }
                is String -> {
                    val text=raw.trim()
                    if(text.startsWith("[")) runCatching { JSONArray(text) }.getOrNull()?.let { array ->
                        (0 until array.length()).forEach { index -> add(array.optString(index,"")) }
                    } ?: add(text)
                    else add(text)
                }
            }
            return urls
        }
        fun variants(row: ParsedRow): List<Variant> {
            val item=row.item; val seed=videoInfo.str("key_seed")
            val quality=if(row.quality>0) "${row.quality}P"+(if(row.quality>maxQuality) "（兼容资源）" else "") else "自动"
            val encryption=item.optJSONObject("encrypt_info")
            val spade=item.str("spade_a").ifEmpty { encryption?.str("spade_a").orEmpty() }
            val encrypt=encryption?.opt("encrypt") ?: item.opt("encrypt")
            if((inline && !fromVod || encrypt != null) && encrypt !in listOf(false,0,"0","false") && spade.isEmpty()) return emptyList()
            val key=try { spade.takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey) }
                catch(error: IllegalArgumentException) { throw IOException("内容密钥格式异常",error) }
            return candidateUrls(item).mapNotNull { raw ->
                runCatching {
                    val url=if(seed.isNotEmpty()) {
                        cleanUrl(MediaCrypto.decryptUrl(raw,decode64(seed))).toHttpUrlOrNull()
                    } else {
                        raw.toHttpUrlOrNull() ?: cleanUrl(String(decode64(raw),Charsets.UTF_8)).toHttpUrlOrNull()
                    } ?: return@runCatching null
                    if(url.username.isNotEmpty() || url.password.isNotEmpty()) return@runCatching null
                    Variant(
                        row.quality,
                        StreamCandidate(url.toString(),key,quality,row.codec,row.bitrate,row.width,row.height,row.size),
                    )
                }.getOrNull()
            }
        }
        val orderedRows=rows.sortedWith(compareBy<ParsedRow>({ if(it.quality>maxQuality) 1 else 0 },{ kotlin.math.abs(it.quality-maxQuality) },{ -it.quality }))
        val seenUrls=mutableSetOf<String>()
        val ordered=orderedRows.flatMap(::variants).filter { seenUrls.add(it.candidate.url) }
        val selected=ordered.firstOrNull() ?: throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        if(byteVc2Only) throw IncompatiblePlaybackCodecException()
        if(!fromVod && inline && maxQuality<1080 && ordered.none { it.resolution in 1..maxQuality } && vodEndpoints(model).isNotEmpty()) {
            try {
                return compatibleVod(model,maxQuality,opportunistic=true)
            } catch(_: Exception) {
                RequestScope.ensureActive()
            }
        }
        return StreamInfo(
            selected.candidate.url,
            selected.candidate.key,
            selected.candidate.quality,
            ordered.drop(1).map { it.candidate },
            selected.candidate.codec,
            selected.candidate.bitrate,
            selected.candidate.width,
            selected.candidate.height,
            selected.candidate.size,
        )
    }
    private val playbackUserAgent get() = System.getProperty("http.agent", "okhttp/4.12.0")

    private fun playbackProfile(identity: PlaybackDeviceSession.Profile) = linkedMapOf(
        "aid" to "8662", "app_name" to "novelread",
        "version_code" to "74732", "version_name" to "7.4.7.32", "update_version_code" to "74732",
        "manifest_version_code" to "74732", "os" to "android", "ssmix" to "a",
        "channel" to "update_64", "device_platform" to "android", "device_type" to "25053RT47C",
        "device_brand" to "Redmi", "os_version" to "16", "os_api" to "36",
        "ac" to "wifi", "language" to "zh", "host_abi" to "arm64-v8a",
        "iid" to identity.values.getValue("iid"), "cdid" to identity.values.getValue("cdid"),
        "device_id" to identity.values.getValue("device_id"),
    )

    private fun playbackRequest(
        identity: PlaybackDeviceSession.Profile,
        id: String,
        host: String = MULTI_VIDEO_MODEL_HOSTS.first(),
    ): Signer.Request {
        // Sign MD5(empty bytes) and send the final V5 query without a GET body.
        val values=playbackProfile(identity)+linkedMapOf(
            "video_id" to id, "video_id_type" to "0", "device_level" to "1",
            "need_all_video_definition" to "1", "need_mp4_align" to "0", "use_os_player" to "0",
            "video_platform" to "1024", "source" to "0", "from_video_id" to "",
        )
        val signed=playbackSigner.signGet(
            "https://$host/reading/bookapi/video_tab/multi_video_model/v1/",values,
        )
        return signed.copy(headers=signed.headers+mapOf(
            "User-Agent" to playbackUserAgent, "Accept" to "application/json; charset=utf-8",
        ))
    }
    companion object {
        private const val DETAIL_SEASONS_WAIT_CAP_MS = 1_500L
        internal val MULTI_VIDEO_MODEL_HOSTS = listOf(
            "api5-normal-sinfonlineb.fqnovel.com",
            "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
        )
        internal val SINGLE_VIDEO_MODEL_HOSTS = listOf(
            "api5-normal-lf.fqnovel.com",
            "api5-normal-sinfonlinec.fqnovel.com",
            "reading.snssdk.com",
        )
        private val SLUG_PATTERN = Regex("[a-z0-9-]+")
        private val LISTED_EPISODE_PATTERN = Regex("""全\s*(\d+)\s*集""")
        private val BVC2_PATTERN = Regex("(^|[^a-z0-9])bvc2([^a-z0-9]|$)")
        private val QUALITY_PATTERN = Regex("2160|1440|1080|720|576|540|480|360")
        fun extractRouter(html: String): JSONObject {
            val marker=html.indexOf("_ROUTER_DATA"); if(marker<0) throw WebsitePageException()
            val first=html.indexOf('{',marker); if(first<0) throw IOException("页面数据格式错误")
            var depth=0; var quoted=false; var escaped=false
            for(i in first until html.length) {
                val ch=html[i]
                if(quoted) { if(escaped) escaped=false else if(ch=='\\') escaped=true else if(ch=='"') quoted=false; continue }
                when(ch) { '"' -> quoted=true; '{','[' -> depth++; '}',']' -> { depth--; if(depth==0) return JSONObject(html.substring(first,i+1)) } }
            }
            throw IOException("页面数据不完整")
        }
        fun qualityNumber(value: String): Int = QUALITY_PATTERN.find(value)?.value?.toInt() ?: mapOf("1920" to 1080,"1280" to 720,"1024" to 576,"854" to 480,"640" to 360)[value] ?: value.toIntOrNull() ?: 0
    }
}
