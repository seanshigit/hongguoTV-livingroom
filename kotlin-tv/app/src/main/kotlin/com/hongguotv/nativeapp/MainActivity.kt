// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Typeface
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.widget.*
import android.text.TextUtils
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.*
import java.io.File
import java.util.concurrent.Executors

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity: Activity() {
    companion object {
        @Volatile private var sharedPlaybackCache: PlaybackCache? = null
        private fun sharedPlaybackCache(context: Context): PlaybackCache =
            sharedPlaybackCache ?: synchronized(this) {
                sharedPlaybackCache ?: PlaybackCache(File(context.applicationContext.cacheDir,"playback-v1")).also {
                    sharedPlaybackCache=it
                }
            }
    }
    private val bg=TvStyle.background; private val surface=TvStyle.surface
    private val accent=TvStyle.accent; private val white=TvStyle.text; private val muted=TvStyle.muted
    private val main=Handler(Looper.getMainLooper())
    private val io=Executors.newFixedThreadPool(3,TvStyle.bgThreadFactory("hongguotv-io"))
    private val repository=ContentRepository(playbackSession=PlaybackDeviceSession.shared)
    private var searchCatalog=newSearchCatalog()
    private var searchStatus: TextView?=null
    private fun newSearchCatalog()=SearchCatalog({ keyword,page,type ->
        val ticket=generation
        repository.search(keyword,page,type) { count -> main.post {
            if(generation==ticket && screen=="catalog" && tab==NavTab.SEARCH) searchStatus?.text="正在查找“$keyword” · 已检索官网片库 $count 部"
        } }
    },supplement={ keyword,page,type -> repository.searchSupplement(keyword,page,type) })
    private fun bgExecutor(name: String)=Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        },name)
    }
    private val prefetchWorker=bgExecutor("hongguotv-prefetch")
    private val cachePrefetchWorker=bgExecutor("hongguotv-cache-ahead")
    private val prefetchHttp by lazy {
        repository.http.newBuilder()
            .connectTimeout(8,java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15,java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(20,java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }
    private val cachePrefetchHttp by lazy {
        repository.http.newBuilder()
            .connectTimeout(8,java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15,java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(25,java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }
    private val profilePrewarmHttp by lazy {
        repository.http.newBuilder()
            .connectTimeout(3,java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4,java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(5,java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
    private val prefetchRepository by lazy { ContentRepository(prefetchHttp,playbackSession=PlaybackDeviceSession.shared) }
    private val preparedNext=PreparedSlot<RemoteVideo>(
        { android.os.SystemClock.elapsedRealtime() },
        ttl=600_000L,
        closer={ r ->
            if(Looper.myLooper()==Looper.getMainLooper()) {
                player?.let { retirePlaylistVideo(it,r) } ?: closeVideoAsync(r)
            } else {
                closeVideoAsync(r)
            }
        },
    )
    private data class PreloadOwner(val key: String,val ticket: Long)
    // Non-data class with explicit acyclic equals/hashCode/toString: MediaItem.LocalConfiguration.tag points to this
    // entry while preloadItem points back to that MediaItem. Never include preloadItem in hashCode/equals/toString
    // (fixes StackOverflowError in MediaItem.hashCode() and prevents HashMap key mutation when preloadItem resets).
    internal class QueuedEntry(
        val seriesId: String,
        val episodeId: String,
        val episodeIndex: Int,
        val quality: Int,
        val remote: RemoteVideo,
        val nextSeasonDetail: Detail?=null,
        var preloadItem: MediaItem?=null,
        val preloadKey: String="",
        val preloadTicket: Long=-1L,
    ) {
        override fun equals(other: Any?): Boolean {
            if(this===other) return true
            if(other !is QueuedEntry) return false
            return seriesId==other.seriesId &&
                episodeId==other.episodeId &&
                episodeIndex==other.episodeIndex &&
                quality==other.quality &&
                remote===other.remote &&
                preloadKey==other.preloadKey &&
                preloadTicket==other.preloadTicket
        }
        override fun hashCode(): Int {
            var h=seriesId.hashCode()
            h=31*h+episodeId.hashCode()
            h=31*h+episodeIndex
            h=31*h+quality
            h=31*h+System.identityHashCode(remote)
            h=31*h+preloadKey.hashCode()
            h=31*h+preloadTicket.hashCode()
            return h
        }
        override fun toString(): String =
            "QueuedEntry(seriesId=$seriesId,episodeId=$episodeId,episodeIndex=$episodeIndex,quality=$quality,preloadKey=$preloadKey,preloadTicket=$preloadTicket)"
    }
    private data class NextTarget(
        val seriesId: String,
        val episodeId: String,
        val episodeIndex: Int,
        val quality: Int,
        val nextSeasonDetail: Detail?=null,
    )
    private val videoCloseLock=Any()
    private val ownedVideos=LinkedHashSet<RemoteVideo>()
    private val pendingCloseVideos=LinkedHashSet<RemoteVideo>()
    private var activeEntry: QueuedEntry?=null
    private var activeDurationMs=0L
    private var capturedOutgoingPosMs=0L
    private var playerGeneration=0
    private var prefetchMediaItem: MediaItem?=null
    private var preloadCompletedItem: MediaItem?=null
    private var bufferingIndicator: LinearLayout?=null
    private var currentLoadStartedAt=0L
    private var currentLoadPrefetched=false
    private var currentLoadMedia3Source=false
    private var currentLoadReused=false
    private var firstReadyLogged=false
    private var firstFrameLogged=false
    private var prefetchJob: java.util.concurrent.Future<*>?=null
    private var profilePrewarmJob: java.util.concurrent.Future<*>?=null
    private var cachePrefetchJob: java.util.concurrent.Future<*>?=null
    private var prefetchScope: RequestScope?=null
    private var profilePrewarmScope: RequestScope?=null
    private var cachePrefetchScope: RequestScope?=null
    private var prefetchedFor=""
    private var prewarmedProfileKey=""
    private var cachePrefetchKey=""
    @Volatile private var cacheCompleteKey=""
    private var readySince=0L
    private lateinit var artwork: ArtworkLoader
    private data class DeferredUi(val apply: ()->Unit,val discard: ()->Unit={})
    private var deferredWork: DeferredUi?=null
    private var initialCatalogPending=true
    private var restoreStoppedPage=false
    private var pendingDetail: Series?=null
    private var detailAutoplay=true
    private var libraryLoadError: Throwable?=null
    private var workScope: RequestScope?=null
    private var workJob: java.util.concurrent.Future<*>?=null
    private var playerListener: Player.Listener?=null
    private lateinit var playbackTitle: TextView
    private var directPlayback=false
    private var collection: String?=null
    private var collectionReturn: CatalogState?=null
    private var collectionFocus=""
    private var collectionBack: View?=null
    private var homePosition: HomeScreen.Position?=null
    private var prefetchAttemptAt=0L
    private var prefetchAttempts=0
    private val sharedCardPool by lazy { RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0,18) } }
    private var catalogShell: LinearLayout?=null
    private var catalogShellTopRow: LinearLayout?=null
    private var catalogTypeRow: LinearLayout?=null
    private var catalogTypeDock: LinearLayout?=null
    private var catalogTypeHint: TextView?=null
    private var catalogTabHost: FrameLayout?=null
    private var catalogShellFontScale=0f
    private var catalogShellWidthPx=0
    private var homeScreen: HomeScreen?=null
    private var categoryPane: LinearLayout?=null
    private var categoryWaterfall: PosterWaterfallView?=null
    private var categoryPreview: SeriesPreview?=null
    private var categoryRailScroll: ScrollView?=null
    private var categoryRail: LinearLayout?=null
    private var categoryRailBuiltLib: CategoryLibrary?=null
    private var rankingPane: LinearLayout?=null
    private var rankingTitleView: TextView?=null
    private var rankingBoardRow: LinearLayout?=null
    private var rankingBoardBuiltGroup: RankGroup?=null
    private var rankingWaterfall: PosterWaterfallView?=null
    private var rankingPreview: SeriesPreview?=null
    private var searchPane: LinearLayout?=null
    private var searchWaterfall: PosterWaterfallView?=null
    private var searchPreview: SeriesPreview?=null
    private var searchSummaryView: TextView?=null
    private var favoritesPane: LinearLayout?=null
    private var favoritesHeaderRow: LinearLayout?=null
    private var favoritesWaterfall: PosterWaterfallView?=null
    private var favoritesPreview: SeriesPreview?=null
    private var historyPane: LinearLayout?=null
    private var historyHeaderRow: LinearLayout?=null
    private var historyAccountHint: TextView?=null
    private var historyWaterfall: PosterWaterfallView?=null
    private var historyPreview: SeriesPreview?=null
    private var settingsPane: ScrollView?=null
    private var collectionPane: LinearLayout?=null
    private var collectionWaterfall: PosterWaterfallView?=null
    private var collectionPreview: SeriesPreview?=null
    private var collectionTitleView: TextView?=null
    private var activeWaterfall: PosterWaterfallView?=null
    private val feedCursors=mutableMapOf<String,WaterfallCursor>()
    private fun cursorFor(key: String)=feedCursors.getOrPut(key) { WaterfallCursor() }
    private var activeFeedKey=""
    private var renderedCategoryKey=""
    private var renderedRankingKey=""
    private var activeMoreCursor: WaterfallCursor?=null
    private var homePrewarmStarted=false
    private var coldSwitchRunnable: Runnable?=null
    private var feedWorkScope: RequestScope?=null
    private var feedWorkJob: java.util.concurrent.Future<*>?=null
    private var moreWorkScope: RequestScope?=null
    private var moreWorkJob: java.util.concurrent.Future<*>?=null
    private var homeHydrateScope: RequestScope?=null
    private var homeHydrateJob: java.util.concurrent.Future<*>?=null
    private val searchSeenIds=LinkedHashSet<String>()
    private var searchNextPage=1
    private var searchLoadingMore=false
    private var seasonResolvedForId=""
    private var selectionPreview: SeriesPreview?=null
    private var homeFromCache=false
    private var homeUpdateCount=0
    private var launchStarted=android.os.SystemClock.elapsedRealtime()
    private val activityStarted=launchStarted
    private var homeContentLogged=false
    private lateinit var library: Library
    private lateinit var account: OfficialAccountManager
    private var accountRestoreStarted=false
    private var accountReady=false
    private var pendingAccountRefresh=false
    private var accountButton: TextView?=null
    private lateinit var playbackCache: PlaybackCache
    private var cacheUiSerial=0L
    private lateinit var tvTools: TvTools
    private lateinit var updater: AppUpdater
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer=SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped=false
    private var playerView: PlayerView?=null
    private lateinit var danmaku: TvDanmaku
    private var currentCollection: SeasonCollection? = null
    private var seasonStripContainer: LinearLayout? = null
    private var relatedTask: java.util.concurrent.Future<*>? = null
    private var relatedScope: RequestScope? = null
    private var nextSeasonDetail: Detail? = null
    private var nextSeasonWarmTask: java.util.concurrent.Future<*>? = null
    private var nextSeasonWarmScope: RequestScope? = null
    private var nextSeasonWarmId = ""
    private lateinit var favoriteMonitor: FavoriteMonitor
    private var favoriteStatus: TextView?=null
    private var favoriteCheck: TextView?=null
    private var favoriteFolderButton: TextView?=null
    private var tabAccountButton: TextView?=null
    private var favoriteFolderFilter: String?=null
    private var episodePanel: EpisodePanel?=null
    private val recovery=RecoveryBudget()
    private var retryPending=false
    private var autoRecovery=false
    private var startPosition=0L
    private var retryPosition=0L
    private var requestedAutoplay=true
    private var retryAutoplay=true
    private var foreground=false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered=false
    @Volatile private var cachedNetOnline=true
    @Volatile private var cachedNetMetered=false
    @Volatile private var cachedNetCellular=false
    private fun refreshNetworkSnapshot(caps: NetworkCapabilities?=null) {
        val resolved=caps ?: runCatching { connectivity.getNetworkCapabilities(connectivity.activeNetwork) }.getOrNull()
        cachedNetOnline=resolved?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
        cachedNetMetered=resolved!=null && !resolved.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        cachedNetCellular=resolved?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)==true
    }
    private val networkCallback=object: ConnectivityManager.NetworkCallback() {
        private fun changed(caps: NetworkCapabilities?=null) {
            refreshNetworkSnapshot(caps)
            main.post {
                if(networkCellular() || !networkAvailable()) cancelPrefetch()
                if(networkMetered() || !networkAvailable()) cancelCachePrefetch(resetCompleted=false)
                if(foreground && screen=="player" && playError && autoRecovery) scheduleRecovery()
            }
        }
        override fun onAvailable(network: Network) { changed() }
        override fun onLost(network: Network) { changed() }
        override fun onCapabilitiesChanged(network: Network,capabilities: NetworkCapabilities) { changed(capabilities) }
        override fun onBlockedStatusChanged(network: Network,blocked: Boolean) { changed() }
    }
    private val retryRunnable=Runnable {
        retryPending=false
        if(foreground && screen=="player" && playError && autoRecovery) {
            if(!networkAvailable()) scheduleRecovery()
            else if(recovery.consume()) {
                android.util.Log.i("HongguoTV","Automatic playback recovery ${recovery.attempts}/3 at ${retryPosition}ms")
                playEpisode(episodeIndex,retryPosition,retryAutoplay,recovering=true)
            }
        }
    }
    private enum class NavTab(val label: String) {
        HOME("首页"),
        CATEGORY("分类"),
        SEARCH("搜索"),
        RANKING("排行榜"),
        FAVORITES("收藏"),
        HISTORY("最近观看"),
        SETTINGS("设置"),
    }
    private lateinit var root: FrameLayout
    private var generation=0
    private var screen="catalog"
    private var tab=NavTab.HOME
    private var page=1
    private var query=""
    private var catalog=emptyList<Series>()
    private var hasMore=false
    private var catalogFocus=""
    private var loadedPages=1
    private var catalogNotice=""
    private var foundCount=0
    private data class CatalogState(val page: Int,val items: List<Series>,val hasMore: Boolean,val ranking: ComicRanking?,val loadedPages: Int=1,val notice: String="",val foundCount: Int=items.size,val totalPages: Int?=null)
    private var committedSearchState: CatalogState?=null
    private var ranking: ComicRanking?=null
    private var rankRefresh: View?=null
    private var rankSubtitle: TextView?=null
    private var selectedRankBoard: RankBoard=CatalogTaxonomy.DEFAULT_COMIC_RANK
    private var rankBoardInitialized=false
    private val lastRankBoardByGroup=mutableMapOf<RankGroup,RankBoard>()
    private val rankGroupButtons=mutableMapOf<RankGroup,TextView>()
    private val rankBoardButtons=mutableMapOf<String,TextView>()
    private var categoryLibrary=CategoryLibrary.COMIC
    private var categoryLibraryInitialized=false
    private var selectedCategorySlug: String?=null
    private var categoryTotalPages: Int?=null
    private val categoryLibraryButtons=mutableMapOf<CategoryLibrary,TextView>()
    private val categoryRailButtons=linkedMapOf<String,TextView>()
    private var categoryRefresh: View?=null
    private var categoryStatus: TextView?=null
    private val tabState=mutableMapOf<NavTab,CatalogState>()
    private val tabFocus=mutableMapOf<NavTab,String>()
    private val nav=mutableListOf<View>()
    private val typeButtons=mutableMapOf<ContentType,View>()
    private var searchInput: View?=null
    private var searchButton: View?=null
    private val searchActions=mutableListOf<View>()
    private var historyManage: View?=null
    private var detail: Detail?=null
    private var episodeIndex=0
    private var group=0
    private var synopsisExpanded=false
    private var player: ExoPlayer?=null
    private var preloadManager: DefaultPreloadManager?=null
    private var video: RemoteVideo?=null
    private var playbackReady=false
    private var pausedForLifecycle=false
    private lateinit var hud: LinearLayout
    private lateinit var playbackText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var controls: LinearLayout
    private var panel=false
    private var transportPlay: TextView?=null
    private var sleepButton: TextView?=null
    private var speedDialog: AlertDialog?=null
    private var activeModal: AlertDialog?=null
    private var switchingSeason=false
    private var pendingSeek: Long?=null
    private var pendingSeekDirection=0
    private var decoderFallbackQuality: Int?=null
    private var decoderFallbackSoftware=false
    private var enhanceSessionFallback: VideoEnhanceMode?=null
    private var activeEnhanceController: DynamicEnhanceController?=null
    private var enhanceWatchdogGraceUntilMs=0L
    private var enhanceSurfaceCapActive=false
    private var enhanceSurfaceLayoutListener: View.OnLayoutChangeListener?=null
    private var activeDecoderLabel=""
    private var playerAnalyticsListener: AnalyticsListener?=null
    private var droppedWindowStartMs=0L
    private var droppedFramesInWindow=0
    private var consecutiveDropWindows=0
    private var pendingCatalogRefreshAfterModal=false
    private var prewarmScheduled=false
    private var deferredTransitionGen=-1
    private var pendingCrossSeasonPrune=false
    private var pendingCrossSeasonDetail: Detail?=null
    private var pendingTransitionSave: WatchProgress?=null
    private val pendingPreloadRemoves=mutableListOf<MediaItem>()
    private val deferredTransitionCleanupRunnable=Runnable { flushDeferredTransitionCleanup() }
    private val earlyPrefetchRunnable=Runnable {
        if(foreground && !isDestroyed && screen=="player") maybePrefetch()
    }
    private val delayedPrewarmRunnable=Runnable {
        prewarmScheduled=false
        if(homePrewarmStarted || isDestroyed || !foreground || screen!="catalog" || !library.isLoaded || networkMetered() || !networkAvailable()) return@Runnable
        homePrewarmStarted=true
        val catLib=if(categoryLibraryInitialized) categoryLibrary else CategoryLibrary.fromContentType(library.contentType)
        val rankGroup=if(rankBoardInitialized) selectedRankBoard.group else CatalogTaxonomy.defaultBoard(library.contentType).group
        repository.prewarmCatalogFeeds(library.contentType,catLib,rankGroup,maxCategories=1,maxRankBoards=1)
    }
    private val delayedFavCheckRunnable=Runnable {
        if(foreground && !isDestroyed && library.isLoaded && accountReady && screen=="catalog" && !favoriteMonitor.running) {
            favoriteMonitor.check()
        }
    }
    private val mp4ExtractorsFactory=GaplessPlayback.createExtractorsFactory()
    private var playError=false
    private var lastSaved=0L
    private var quality=""
    private val tick=object: Runnable {
        override fun run() {
            if(!foreground || isDestroyed) return
            if(screen=="player") {
                if(sleepTimer.poll()) stopForSleep()
                if(hud.visibility==View.VISIBLE) updatePlaybackText()
                maybePrefetch()
                val now=android.os.SystemClock.elapsedRealtime()
                if(player?.isPlaying==true && now-lastSaved>15000) { saveProgress(); lastSaved=now }
            }
            main.postDelayed(this,1000)
        }
    }
    private val hideHud=Runnable { if(screen=="player" && !panel && !switchingSeason && player?.isPlaying==true && !playError) hidePlaybackOverlay() }
    private val showBufferingRunnable=Runnable {
        if(foreground && screen=="player" && !playError && player?.playbackState==Player.STATE_BUFFERING) {
            bufferingIndicator?.visibility=View.VISIBLE
        }
    }
    private fun scheduleDeferredBuffering() {
        main.removeCallbacks(showBufferingRunnable)
        main.postDelayed(showBufferingRunnable,250L)
    }
    private fun cancelDeferredBuffering() {
        main.removeCallbacks(showBufferingRunnable)
        bufferingIndicator?.visibility=View.GONE
    }
    private fun scheduleEarlyPrefetch() {
        main.removeCallbacks(earlyPrefetchRunnable)
        main.postDelayed(earlyPrefetchRunnable,850L)
    }
    private fun cancelEarlyPrefetch() {
        main.removeCallbacks(earlyPrefetchRunnable)
    }
    private fun scheduleDelayedFavoriteCheck() {
        main.removeCallbacks(delayedFavCheckRunnable)
        main.postDelayed(delayedFavCheckRunnable,8_000L)
    }
    private fun cancelDelayedFavoriteCheck() {
        main.removeCallbacks(delayedFavCheckRunnable)
    }
    private fun cancelDelayedPrewarm() {
        prewarmScheduled=false
        main.removeCallbacks(delayedPrewarmRunnable)
    }
    private fun applySurfaceCapForView(sv: SurfaceView,active: Boolean) {
        if(active) {
            val w=sv.width.takeIf { it>0 } ?: resources.displayMetrics.widthPixels
            val h=sv.height.takeIf { it>0 } ?: resources.displayMetrics.heightPixels
            val capped=VideoEnhance.computeSurfaceCapDimensions(w,h)
            if(capped!=null) sv.holder.setFixedSize(capped.first,capped.second)
            else sv.holder.setSizeFromLayout()
        } else {
            sv.holder.setSizeFromLayout()
        }
    }
    private fun syncEnhanceSurfaceCap(view: PlayerView?,active: Boolean) {
        enhanceSurfaceCapActive=active
        val sv=view?.videoSurfaceView as? SurfaceView ?: return
        if(enhanceSurfaceLayoutListener==null) {
            val l=View.OnLayoutChangeListener { v,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom ->
                val target=v as? SurfaceView ?: return@OnLayoutChangeListener
                if((right-left!=oldRight-oldLeft || bottom-top!=oldBottom-oldTop) && enhanceSurfaceCapActive) {
                    applySurfaceCapForView(target,true)
                }
            }
            enhanceSurfaceLayoutListener=l
            sv.addOnLayoutChangeListener(l)
        }
        applySurfaceCapForView(sv,active)
    }
    private fun flushPendingTransitionSave() {
        val pending=pendingTransitionSave ?: return
        pendingTransitionSave=null
        library.save(pending)
        lastSaved=android.os.SystemClock.elapsedRealtime()
    }
    private fun scheduleDeferredTransitionCleanup(instanceGen: Int) {
        deferredTransitionGen=instanceGen
        main.removeCallbacks(deferredTransitionCleanupRunnable)
        main.postDelayed(deferredTransitionCleanupRunnable,450L)
    }
    private fun cancelDeferredTransitionCleanup() {
        flushPendingTransitionSave()
        main.removeCallbacks(deferredTransitionCleanupRunnable)
        deferredTransitionGen=-1
        pendingCrossSeasonPrune=false
        pendingCrossSeasonDetail=null
        pendingPreloadRemoves.clear()
    }
    private fun flushDeferredTransitionCleanup() {
        flushPendingTransitionSave()
        main.removeCallbacks(deferredTransitionCleanupRunnable)
        val expectedGen=deferredTransitionGen
        val crossSeasonPrune=pendingCrossSeasonPrune
        val crossSeasonDetail=pendingCrossSeasonDetail
        val removes=if(pendingPreloadRemoves.isNotEmpty()) pendingPreloadRemoves.toList() else emptyList()
        deferredTransitionGen=-1
        pendingCrossSeasonPrune=false
        pendingCrossSeasonDetail=null
        pendingPreloadRemoves.clear()
        val created=player ?: return
        if(isDestroyed || !foreground || expectedGen!=playerGeneration || screen!="player") return
        val cur=created.currentMediaItemIndex
        if(cur>=0) {
            if(crossSeasonPrune) {
                val activeSeriesId=detail?.series?.id
                var pruneEnd=0
                while(pruneEnd<cur) {
                    val entry=created.getMediaItemAt(pruneEnd).localConfiguration?.tag as? QueuedEntry
                    if(entry==null || entry.seriesId!=activeSeriesId) pruneEnd++ else break
                }
                if(pruneEnd>0) trimPlaylistRange(created,0,pruneEnd,parkNext=false)
            }
            val curAfterSeason=created.currentMediaItemIndex
            if(curAfterSeason>1) trimPlaylistRange(created,0,curAfterSeason-1,parkNext=false)
            val curAfter=created.currentMediaItemIndex
            if(curAfter>=0 && curAfter+2<created.mediaItemCount) {
                trimPlaylistRange(created,curAfter+2,created.mediaItemCount,parkNext=false)
            }
            if(curAfter>0) {
                (created.getMediaItemAt(curAfter-1).localConfiguration?.tag as? QueuedEntry)?.remote?.trimRamPrefix()
            }
        }
        for(item in removes) {
            preloadManager?.remove(item)
            if(preloadCompletedItem==item) preloadCompletedItem=null
        }
        syncMediaSession()
        if(crossSeasonDetail!=null && detail?.series?.id==crossSeasonDetail.series.id) {
            library.observeFavorite(
                crossSeasonDetail.series.id,
                trackedEpisodesFor(crossSeasonDetail.series.id,crossSeasonDetail.episodes.size,currentCollection),
                System.currentTimeMillis(),
                acknowledge=true,
            )
            loadSeasonCollection(crossSeasonDetail.series,crossSeasonDetail.episodes.size)
        }
    }
    private fun triggerProfilePrewarm() {
        if(isDestroyed || !foreground || networkCellular() || !networkAvailable()) return
        if(PlaybackDeviceSession.shared.hasPrewarmed()) return
        if(profilePrewarmJob?.isDone==false) return
        profilePrewarmScope?.cancelAsync(io)
        val scope=RequestScope(); profilePrewarmScope=scope
        profilePrewarmJob=io.submit {
            runCatching { scope.run { PlaybackDeviceSession.shared.prewarmFreshProfile(profilePrewarmHttp,maxPrewarm=1) } }
        }
    }
    private fun closeVideoAsync(remote: RemoteVideo) {
        synchronized(videoCloseLock) { pendingCloseVideos.remove(remote) }
        if(isDestroyed) remote.close() else remote.closeAsync(io)
    }
    private fun retirePlaylistVideo(p: ExoPlayer,remote: RemoteVideo) {
        synchronized(videoCloseLock) { pendingCloseVideos.add(remote) }
        try {
            p.createMessage { _,_ -> closeVideoAsync(remote) }.setLooper(p.playbackLooper).send()
        } catch(_: Exception) {
            closeVideoAsync(remote)
        }
    }
    private val seekRunnable=Runnable {
        val target=pendingSeek
        pendingSeek=null; pendingSeekDirection=0
        player?.let { p ->
            if(target!=null) {
                enhanceWatchdogGraceUntilMs=android.os.SystemClock.elapsedRealtime()+3_000L
                p.seekTo(target)
            }
            if(p.isScrubbingModeEnabled) p.isScrubbingModeEnabled=false
        }
    }
    private fun cancelPendingSeek() {
        main.removeCallbacks(seekRunnable)
        pendingSeek=null; pendingSeekDirection=0
        player?.let { if(it.isScrubbingModeEnabled) it.isScrubbingModeEnabled=false }
    }
    private fun dismissModals() {
        val modal=activeModal; activeModal=null; modal?.dismiss()
        val speed=speedDialog; speedDialog=null; speed?.dismiss()
        if(::danmaku.isInitialized) danmaku.dismissSettings()
    }
    private fun showTrackedModal(dialog: AlertDialog, anchor: View?=null, onDismiss: ()->Unit={}) {
        activeModal?.let { old -> activeModal=null; old.dismiss() }
        speedDialog?.let { old -> speedDialog=null; old.dismiss() }
        activeModal=dialog
        dialog.setOnDismissListener {
            if(activeModal===dialog) {
                activeModal=null
                onDismiss()
                if(foreground && anchor?.isAttachedToWindow==true) anchor.requestFocus()
            }
        }
        dialog.show()
        tvTools.styleDialog(dialog)
    }
    private fun dp(value: Number)=(value.toFloat()*resources.displayMetrics.density).toInt()
    private fun widthDp()=resources.displayMetrics.widthPixels/resources.displayMetrics.density
    private fun lp(w: Int=LinearLayout.LayoutParams.MATCH_PARENT,h: Int=LinearLayout.LayoutParams.WRAP_CONTENT)=LinearLayout.LayoutParams(w,h)
    private fun rounded(color: Int,border: Int=Color.TRANSPARENT)=TvStyle.shape(this,color,border)
    private fun text(value: String,size: Float=16f,color: Int=white)=TextView(this).apply { text=value; textSize=size; setTextColor(color); includeFontPadding=false }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun row()=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
    private fun focusStyle(view: View,selected: Boolean=false) {
        view.id=View.generateViewId(); view.isFocusable=true; view.isFocusableInTouchMode=true
        view.isSelected=selected
        view.background=TvStyle.interactiveBackground(this)
        view.setOnFocusChangeListener { _,focused -> TvStyle.applyFocusElevation(view,focused) }
    }
    private fun button(label: String,selected: Boolean=false,onClick: ()->Unit): TextView = text(label,15f).apply {
        gravity=Gravity.CENTER; setPadding(dp(14),dp(10),dp(14),dp(10)); minHeight=dp(42); focusStyle(this,selected); setOnClickListener { onClick() }
    }
    private fun addButton(parent: LinearLayout,label: String,selected: Boolean=false,onClick: ()->Unit): TextView {
        val view=button(label,selected,onClick); parent.addView(view,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT; rightMargin=dp(8) }); return view
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        library=Library(this); playbackCache=sharedPlaybackCache(this); artwork=ArtworkLoader(this); tvTools=TvTools(this); root=FrameLayout(this).apply { setBackgroundColor(bg) }; setContentView(root)
        TvDeviceTier.probeAsync(this,io)
        tvTools.onModalClosed={
            if(pendingCatalogRefreshAfterModal && !tvTools.showing && foreground && screen=="catalog") {
                pendingCatalogRefreshAfterModal=false
                refreshAccountHistory()
            }
        }
        var lastAccountSignedIn=false
        account=OfficialAccountManager(this,library,{
            tvTools.refreshAccount()
            val status=account.status()
            if(status.signedIn!=lastAccountSignedIn) {
                lastAccountSignedIn=status.signedIn
                if(::favoriteMonitor.isInitialized) favoriteMonitor.stop()
            }
            accountButton?.text=accountLabel()
            tabAccountButton?.text=if(status.signedIn) "红果账号 · ${status.name}" else "扫码登录同步"
            if(!status.signedIn || (favoriteFolderFilter!=null && favoriteFolderFilter!=CloudFavoritesState.UNFILED_FOLDER && favoriteFolderFilter !in status.folders)) {
                favoriteFolderFilter=null
            }
            if(tab==NavTab.FAVORITES) favoriteStatus?.text=favoriteStatusText()
        },::refreshAccountHistory)
        updater=AppUpdater(
            this,
            idle={ foreground && library.isLoaded && screen=="catalog" && !tvTools.showing && activeModal==null && speedDialog==null && !danmaku.showing },
            styleDialog=tvTools::styleDialog,
        )
        connectivity=getSystemService(ConnectivityManager::class.java)
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback); networkRegistered=true }
        io.execute { refreshNetworkSnapshot() }
        favoriteMonitor=FavoriteMonitor(library,repository) { refreshFavoriteLabels() }
        danmaku=TvDanmaku(
            this,
            repository.http,
            { player?.takeIf { playbackReady } },
            { val d=detail; val ep=d?.episodes?.getOrNull(episodeIndex); if(d!=null && ep!=null) d.series.id to ep else null },
            isForeground={ foreground },
            styleDialog=tvTools::styleDialog,
            cancelExecutor=io,
        )
        mediaSession=TvMediaSession(
            this,
            { if(foreground && screen=="player" && episodePanel==null) requestPlayback(true) },
            { if(foreground && screen=="player") requestPlayback(false) },
            { position -> if(foreground && screen=="player" && episodePanel==null) seekTo(position) },
            { direction -> if(foreground && screen=="player" && episodePanel==null) skipEpisode(direction) },
            { if(foreground && screen=="player") returnToDetail() },
        )
        message(base(),"正在读取本机记录…")
        loadLibrary()
    }
    private fun showLibraryError(problem: Throwable) {
        val body=base(); error(body,problem) { message(base(),"正在读取本机记录…"); loadLibrary() }
    }
    private fun loadLibrary() {
        libraryLoadError=null
        library.loadAsync(onFailure={ problem ->
            if(!isDestroyed) { libraryLoadError=problem; if(foreground) showLibraryError(problem) }
        }) {
            if(!isDestroyed && foreground && initialCatalogPending) {
                applyPlaybackCacheLimit()
                showCatalog(load=true)
            }
            if(!accountRestoreStarted) {
                accountRestoreStarted=true
                account.restore {
                    reconcileForegroundAfterReady(fromAccountRestore=true)
                }
            } else if(accountReady) {
                reconcileForegroundAfterReady(fromAccountRestore=false)
            }
        }
    }
    private fun restoreStoppedScreen(): Boolean {
        restoreStoppedPage=false
        return when(screen) {
            "player" -> { playEpisode(episodeIndex,startPosition,autoplay=false); false }
            "detail" -> { if(detail!=null) showDetail(false) else pendingDetail?.let { openDetail(it,directPlayback,autoplay=false) } ?: showCatalog(restoring=true); false }
            else -> { showCatalog(load=!localCatalog() && catalog.isEmpty() && tabNeedsInitialLoad(),restoring=true); true }
        }
    }
    private fun reconcileForegroundAfterReady(fromAccountRestore: Boolean) {
        accountReady=true
        if(fromAccountRestore) pendingAccountRefresh=true
        if(isDestroyed || !foreground || !library.isLoaded) return
        val needAccountRefresh=pendingAccountRefresh
        pendingAccountRefresh=false
        applyPlaybackCacheLimit()
        var rebuiltCatalog=false
        if(initialCatalogPending) {
            showCatalog(load=true)
            rebuiltCatalog=true
        } else if(restoreStoppedPage) {
            rebuiltCatalog=restoreStoppedScreen()
        } else {
            val waiting=deferredWork; deferredWork=null; waiting?.apply?.invoke()
        }
        if(needAccountRefresh && !rebuiltCatalog) refreshAccountHistory()
        if(screen=="catalog") {
            if(needAccountRefresh) favoriteMonitor.stop()
            scheduleDelayedFavoriteCheck()
        }
    }
    private fun accountLabel(): String = "红果账号  ·  " + if(account.status().signedIn) "已登录" else "扫码登录 / 手机号"
    private fun refreshAccountHistory() {
        if(!accountReady || !foreground || screen!="catalog") return
        if(tab==NavTab.HOME && collection==null) homeScreen?.updateShelves(homeShelves())
        else if(tab==NavTab.FAVORITES || tab==NavTab.HISTORY || collection=="resume" || collection=="updates") {
            if(tvTools.showing) {
                pendingCatalogRefreshAfterModal=true
            } else {
                showCatalog()
            }
        }
    }
    private fun applyPlaybackCacheLimit() {
        if(::playbackCache.isInitialized && ::library.isInitialized && library.isLoaded) {
            val targetBytes=library.playbackCacheMb*1024L*1024L
            if(playbackCache.maxBytes()!=targetBytes) {
                io.execute { playbackCache.setMaxBytes(targetBytes) }
            }
        }
    }
    private fun base(title: String?=null): LinearLayout {
        detachCatalogShell()
        root.removeAllViews(); root.setBackgroundColor(bg)
        val container=column(); val horizontal=dp(widthDp()*.05f); val vertical=(resources.displayMetrics.heightPixels*.05f).toInt()
        container.setPadding(horizontal,vertical,horizontal,vertical); root.addView(container,FrameLayout.LayoutParams(-1,-1))
        if(title!=null) { val heading=row(); addButton(heading,"‹ 返回") { goBack() }; heading.addView(text(title,22f).apply { setTypeface(null,Typeface.BOLD) },lp(0,dp(44)).apply { weight=1f }); container.addView(heading) }
        return container
    }
    private fun loadCover(view: ImageView,url: String) {
        var ancestor: View?=view
        var focused=false
        while(ancestor!=null && ancestor!==root) {
            if(ancestor.isFocused) { focused=true; break }
            ancestor=ancestor.parent as? View
        }
        artwork.load(view,url,if(focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE)
    }
    private fun loadCardCover(view: ImageView,url: String,priority: Int,widthPx: Int,heightPx: Int) {
        artwork.load(view,url,priority,widthPx,heightPx)
    }
    private fun clearCardCover(view: ImageView) {
        artwork.clear(view)
    }
    private fun clearPreviewCover(view: ImageView,wipeDrawable: Boolean) {
        if(wipeDrawable) artwork.clear(view) else artwork.unbind(view)
    }
    private fun cancelColdSwitch() {
        coldSwitchRunnable?.let { main.removeCallbacks(it) }
        coldSwitchRunnable=null
    }
    private fun cancelMoreWork(sync: Boolean=false) {
        if(sync) moreWorkScope?.cancel() else moreWorkScope?.cancelAsync(io)
        moreWorkScope=null; moreWorkJob?.cancel(true); moreWorkJob=null
        activeMoreCursor?.loadingMore=false; activeMoreCursor=null
        searchLoadingMore=false
    }
    private fun cancelFeedWork(sync: Boolean=false) {
        cancelColdSwitch()
        if(sync) {
            feedWorkScope?.cancel(); homeHydrateScope?.cancel()
        } else {
            feedWorkScope?.cancelAsync(io); homeHydrateScope?.cancelAsync(io)
        }
        feedWorkScope=null; feedWorkJob?.cancel(true); feedWorkJob=null
        homeHydrateScope=null; homeHydrateJob?.cancel(true); homeHydrateJob=null
        cancelMoreWork(sync)
        feedCursors.values.forEach { it.loadingMore=false }
    }
    private fun cancelWork(sync: Boolean=false) {
        cancelFeedWork(sync)
        deferredWork?.discard?.invoke(); deferredWork=null
        if(sync) workScope?.cancel() else workScope?.cancelAsync(io)
        workScope=null
        workJob?.cancel(true); workJob=null
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }
    private fun invalidatePage() {
        generation++; cancelWork(); artwork.cancelPage(clearMemory=false)
    }
    /** Detaches cached catalogShell from root without destroying Views (0 ghost View.GONE nodes in decorView). */
    private fun detachCatalogShell() {
        homeScreen?.let { homePosition=it.capturePosition() }
        val shell=catalogShell ?: return
        (shell.parent as? ViewGroup)?.removeView(shell)
    }
    private fun clearCachedCatalogViews() {
        detachCatalogShell()
        catalogTabHost?.removeAllViews()
        catalogShell=null; catalogShellTopRow=null; catalogTypeRow=null; catalogTypeDock=null; catalogTypeHint=null; catalogTabHost=null
        catalogShellFontScale=0f; catalogShellWidthPx=0
        renderedCategoryKey=""; renderedRankingKey=""
        homeScreen=null; selectionPreview=null; activeWaterfall=null
        categoryPane=null; categoryWaterfall=null; categoryPreview=null; categoryRailScroll=null; categoryRail=null; categoryRailBuiltLib=null
        rankingPane=null; rankingTitleView=null; rankingBoardRow=null; rankingBoardBuiltGroup=null; rankingWaterfall=null; rankingPreview=null
        searchPane=null; searchWaterfall=null; searchPreview=null; searchSummaryView=null
        favoritesPane=null; favoritesHeaderRow=null; favoritesWaterfall=null; favoritesPreview=null
        historyPane=null; historyHeaderRow=null; historyAccountHint=null; historyWaterfall=null; historyPreview=null
        settingsPane=null
        collectionPane=null; collectionWaterfall=null; collectionPreview=null; collectionTitleView=null
        nav.clear(); typeButtons.clear(); searchInput=null; searchButton=null; searchStatus=null; searchActions.clear()
        historyManage=null; rankRefresh=null; rankSubtitle=null; rankGroupButtons.clear(); rankBoardButtons.clear()
        categoryLibraryButtons.clear(); categoryRailButtons.clear(); categoryRefresh=null; categoryStatus=null
        collectionBack=null; favoriteStatus=null; favoriteCheck=null; favoriteFolderButton=null; tabAccountButton=null; accountButton=null
    }
    private fun releaseCatalogViews() {
        detachCatalogShell()
    }
    private fun <T> work(action: ()->T,done: (T)->Unit,failed: (Throwable)->Unit) {
        cancelWork()
        val ticket=generation; val scope=RequestScope(); workScope=scope
        workJob=io.submit {
            try {
                val result=scope.run(action)
                main.post {
                    val discard={ if(result is RemoteVideo) closeVideoAsync(result); Unit }
                    if(isDestroyed || generation!=ticket) discard()
                    else if(foreground) done(result)
                    else { deferredWork?.discard?.invoke(); deferredWork=DeferredUi({ done(result) },discard) }
                }
            } catch(e: Exception) {
                main.post {
                    if(!isDestroyed && generation==ticket) {
                        if(foreground) failed(e) else { deferredWork?.discard?.invoke(); deferredWork=DeferredUi({ failed(e) }) }
                    }
                }
            }
        }
    }
    private fun message(parent: LinearLayout,label: String) { parent.addView(text(label,17f,muted).apply { setPadding(0,dp(28),0,dp(18)) }) }
    private fun error(parent: LinearLayout,problem: Throwable,retry: ()->Unit): TextView {
        message(parent,"暂时无法加载，请检查网络后重试。")
        val detail=if(problem is java.net.UnknownHostException) "无法连接内容网站" else if(problem is java.net.SocketTimeoutException) "连接超时" else problem.message.orEmpty().replace(Regex("https?://\\S+"),"[地址]").take(160)
        parent.addView(text(detail,TvStyle.TEXT_META_SP,muted))
        return addButton(parent,"重试",onClick=retry).apply { requestFocus() }
    }
    private fun tabNeedsInitialLoad(target: NavTab=tab): Boolean = when(target) {
        NavTab.HOME,NavTab.CATEGORY,NavTab.RANKING -> true
        NavTab.SEARCH -> query.isNotBlank() && catalog.isEmpty()
        NavTab.FAVORITES,NavTab.HISTORY,NavTab.SETTINGS -> false
    }
    private fun activeCategoryName(): String {
        val slug=selectedCategorySlug ?: return "全部"
        return repository.categories(categoryLibrary).firstOrNull { it.slug==slug }?.name ?: slug
    }
    private fun categoryStatusText(loading: Boolean=false,loadedCount: Int=0): String {
        val activeName=activeCategoryName()
        return if(loading) "${categoryLibrary.label} · $activeName · 加载中…"
        else if(loadedCount>0) "${categoryLibrary.label} · $activeName · 已载入 $loadedCount 部"
        else "${categoryLibrary.label} · $activeName"
    }
    private fun saveCurrentTabState() {
        val currentToSave=if(tab==NavTab.SEARCH && catalog.isEmpty()) {
            committedSearchState ?: CatalogState(1,emptyList(),false,null)
        } else {
            CatalogState(page,catalog,hasMore,ranking,loadedPages,catalogNotice,foundCount,if(tab==NavTab.CATEGORY) categoryTotalPages else null)
        }
        tabState[tab]=currentToSave
        val capturedFocus=when {
            tab==NavTab.HOME && collection==null -> homeScreen?.capturePosition()?.also { homePosition=it }?.focus ?: catalogFocus
            activeWaterfall!=null -> activeWaterfall?.captureFocusedKey().orEmpty().ifBlank { catalogFocus }
            else -> catalogFocus
        }
        tabFocus[tab]=capturedFocus
        val renderedMatches=when {
            activeFeedKey.startsWith("cat:") -> renderedCategoryKey==activeFeedKey
            activeFeedKey.startsWith("rank:") -> renderedRankingKey==activeFeedKey
            else -> true
        }
        if(renderedMatches && activeFeedKey.isNotEmpty() && (activeWaterfall?.currentItemCount() ?: 0)>0) {
            cursorFor(activeFeedKey).apply {
                focusKey=capturedFocus
                scrollPos=activeWaterfall?.captureFocusedIndex() ?: scrollPos
            }
        }
    }
    private fun openCategoryBrowser(targetLibrary: CategoryLibrary) {
        leaveCollection()
        saveCurrentTabState()
        val libraryChanged=!categoryLibraryInitialized || categoryLibrary!=targetLibrary
        categoryLibrary=targetLibrary
        categoryLibraryInitialized=true
        tab=NavTab.CATEGORY
        if(libraryChanged) {
            selectedCategorySlug=null
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""; loadedPages=1; catalogNotice=""; foundCount=0; categoryTotalPages=null
            tabState.remove(NavTab.CATEGORY); tabFocus.remove(NavTab.CATEGORY)
            showCatalog(load=true,focusControl="grid")
        } else {
            val saved=tabState[NavTab.CATEGORY]
            page=saved?.page ?: 1; catalog=saved?.items ?: emptyList(); hasMore=saved?.hasMore ?: false; ranking=saved?.ranking; catalogFocus=tabFocus[NavTab.CATEGORY].orEmpty()
            loadedPages=saved?.loadedPages ?: 1; catalogNotice=saved?.notice.orEmpty(); foundCount=saved?.foundCount ?: 0; categoryTotalPages=saved?.totalPages
            showCatalog(load=true,focusControl="grid")
        }
    }
    private fun switchTab(next: NavTab) {
        leaveCollection()
        saveCurrentTabState()
        tab=next
        if(next==NavTab.CATEGORY && !categoryLibraryInitialized) {
            categoryLibrary=CategoryLibrary.fromContentType(library.contentType)
            categoryLibraryInitialized=true
        }
        if(next==NavTab.RANKING && !rankBoardInitialized) {
            selectedRankBoard=CatalogTaxonomy.defaultBoard(library.contentType)
            lastRankBoardByGroup[selectedRankBoard.group]=selectedRankBoard
            rankBoardInitialized=true
        }
        val saved=tabState[next]; page=saved?.page ?: 1; catalog=saved?.items ?: emptyList(); hasMore=saved?.hasMore ?: false; ranking=saved?.ranking; catalogFocus=tabFocus[next].orEmpty()
        loadedPages=saved?.loadedPages ?: 1; catalogNotice=saved?.notice.orEmpty(); foundCount=saved?.foundCount ?: 0
        if(next==NavTab.CATEGORY) categoryTotalPages=saved?.totalPages
        showCatalog(load=tabNeedsInitialLoad(next),focusNav=(next==NavTab.SETTINGS))
    }
    private fun switchContentType(type: ContentType) {
        if(library.contentType==type) return
        leaveCollection()
        (searchInput as? EditText)?.let { query=it.text.toString().trim() }
        library.contentType=type
        searchCatalog=newSearchCatalog()
        committedSearchState=null
        searchSeenIds.clear(); searchNextPage=1; searchLoadingMore=false
        for(targetTab in listOf(NavTab.HOME,NavTab.SEARCH)) { tabState.remove(targetTab); tabFocus.remove(targetTab) }
        page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""; homePosition=null
        showCatalog(load=(tab==NavTab.HOME || (tab==NavTab.SEARCH && query.isNotBlank())),focusType=true)
    }
    private fun leaveCollection() {
        if(collection==null) return
        collection=null
        collectionReturn?.let { page=it.page; catalog=it.items; hasMore=it.hasMore; ranking=it.ranking; loadedPages=it.loadedPages; catalogNotice=it.notice; foundCount=it.foundCount; categoryTotalPages=it.totalPages }
        catalogFocus=collectionFocus; collectionReturn=null
    }
    private fun showCollection(kind: String) {
        collectionReturn=CatalogState(page,catalog,hasMore,ranking,loadedPages,catalogNotice,foundCount,if(tab==NavTab.CATEGORY) categoryTotalPages else null); collectionFocus=catalogFocus
        collection=kind; page=1; catalogFocus=""; showCatalog()
    }
    private fun inlineContentFilters()=(tab==NavTab.HOME || tab==NavTab.SEARCH) && resources.configuration.fontScale<=1.5f && widthDp()>=900
    private fun localCatalog()=tab==NavTab.FAVORITES || tab==NavTab.HISTORY || collection!=null
    private fun localItems(): List<Series> = when(collection) {
        "hot" -> collectionReturn?.items.orEmpty().filterNot { it.id in library.hidden() }
        "later" -> library.later()
        "updates" -> library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0)>0 }
        "resume" -> library.history().filterNot { library.watched(it.series.id) }.map { it.series }
        else -> if(collection?.startsWith("topic:")==true) DiscoveryShelves.from(collectionReturn?.items.orEmpty().filterNot { it.id in library.hidden() }).firstOrNull { "topic:${it.key}"==collection }?.items.orEmpty()
            else if(tab==NavTab.FAVORITES) {
                val status=account.status()
                if(status.signedIn && favoriteFolderFilter!=null) account.favoritesForFolder(favoriteFolderFilter) else library.favorites()
            } else library.history().map { it.series }
    }
    private fun maybeStartPrewarm() {
        if(homePrewarmStarted || prewarmScheduled || networkMetered() || !networkAvailable()) return
        prewarmScheduled=true
        main.removeCallbacks(delayedPrewarmRunnable)
        main.postDelayed(delayedPrewarmRunnable,3_500L)
    }
    private fun ensureCatalogShell(): LinearLayout {
        val curScale=resources.configuration.fontScale
        val curWidth=resources.displayMetrics.widthPixels
        if(catalogShell!=null && (catalogShellFontScale!=curScale || catalogShellWidthPx!=curWidth)) {
            clearCachedCatalogViews()
        }
        val existing=catalogShell
        if(existing!=null) {
            if(existing.parent!==root) {
                root.removeAllViews(); root.setBackgroundColor(bg)
                root.addView(existing,FrameLayout.LayoutParams(-1,-1))
            }
            syncShellChrome()
            return existing
        }
        catalogShellFontScale=curScale; catalogShellWidthPx=curWidth
        val container=column()
        val horizontal=dp(widthDp()*.05f); val vertical=(resources.displayMetrics.heightPixels*.05f).toInt()
        container.setPadding(horizontal,vertical,horizontal,vertical)
        val largeTop=curScale>1.2f
        val top=row().apply { setPadding(0,0,0,dp(8)) }
        val brand=row()
        brand.addView(ImageView(this).apply { setImageResource(com.hongguotv.nativeapp.R.drawable.app_icon) },lp(dp(30),dp(30)).apply { rightMargin=dp(8) })
        brand.addView(text("红果客厅影院",if(largeTop) 14f else 17f).apply {
            typeface=Typeface.create("sans-serif-medium",Typeface.BOLD)
            maxLines=1; ellipsize=TextUtils.TruncateAt.END
        })
        top.addView(brand,lp(-2,dp(44)).apply { rightMargin=dp(if(largeTop) 8 else 12) })
        val navDock=row().apply { setPadding(dp(4),dp(4),dp(4),dp(4)); background=TvStyle.panelBackground(this@MainActivity,radiusDp=TvStyle.RADIUS_PANEL) }
        val tabs=NavTab.entries
        val navPadH=dp(if(largeTop) 8 else 12)
        nav.clear()
        tabs.forEachIndexed { index,navTab ->
            val selectedTab=navTab==tab
            val item=button(navTab.label,selectedTab) { switchTab(navTab) }
            item.isSelected=selectedTab
            item.textSize=if(largeTop) TvStyle.TEXT_META_SP else TvStyle.TEXT_CONTROL_SP
            item.maxLines=1; item.ellipsize=TextUtils.TruncateAt.END
            item.background=TvStyle.accentPillBackground(this,normalFill=Color.TRANSPARENT,radiusDp=8)
            item.setTextColor(TvStyle.accentFocusTextColor(defaultColor=muted,selectedColor=accent))
            item.typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
            item.setPadding(navPadH,dp(8),navPadH,dp(8)); item.minHeight=dp(TvStyle.MIN_TARGET_DP)
            item.setOnFocusChangeListener { _,focused ->
                TvStyle.applyFocusElevation(item,focused)
            }
            navDock.addView(item,lp(-2,-2).apply { if(index<tabs.lastIndex) rightMargin=dp(if(largeTop) 2 else 4) })
            nav+=item
        }
        top.addView(navDock,lp(-2,-2))
        top.addView(Space(this),lp(0,1).apply { weight=1f })
        container.addView(top)
        container.addView(View(this).apply { setBackgroundColor(TvStyle.outline) },lp(-1,dp(1)).apply { bottomMargin=dp(8) })

        val typeDock=row().apply { setPadding(dp(3),dp(3),dp(3),dp(3)); background=TvStyle.panelBackground(this@MainActivity,radiusDp=TvStyle.RADIUS_MD) }
        val entries=ContentType.entries
        val typePadH=dp(if(largeTop) 9 else 12)
        typeButtons.clear()
        entries.forEachIndexed { idx,type ->
            val selectedType=library.contentType==type
            val btn=button(type.label,selectedType) { switchContentType(type) }.apply {
                isSelected=selectedType
                textSize=TvStyle.TEXT_META_SP; maxLines=1; minHeight=dp(TvStyle.MIN_TARGET_DP); setPadding(typePadH,dp(8),typePadH,dp(8))
                background=TvStyle.accentPillBackground(this@MainActivity,normalFill=Color.TRANSPARENT,radiusDp=8)
                setTextColor(TvStyle.accentFocusTextColor(defaultColor=muted,selectedColor=accent))
                typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
            }
            typeDock.addView(btn,lp(-2,-2).apply { if(idx<entries.lastIndex) rightMargin=dp(3) })
            typeButtons[type]=btn
        }
        val typeRow=row().apply { setPadding(0,dp(6),0,dp(6)) }
        typeRow.addView(text("片库",TvStyle.TEXT_META_SP,muted),lp(-2,-2).apply { rightMargin=dp(10) })
        val typeHint=text("长按确认 · 管理片单",TvStyle.TEXT_META_SP,muted).apply { setPadding(dp(14),0,0,0) }
        val host=FrameLayout(this)
        container.addView(host,lp(-1,0).apply { weight=1f })

        catalogShell=container; catalogShellTopRow=top; catalogTypeRow=typeRow; catalogTypeDock=typeDock; catalogTypeHint=typeHint; catalogTabHost=host
        root.removeAllViews(); root.setBackgroundColor(bg)
        root.addView(container,FrameLayout.LayoutParams(-1,-1))
        syncShellChrome()
        return container
    }
    private fun syncShellChrome() {
        val shell=catalogShell ?: return
        val top=catalogShellTopRow ?: return
        val dock=catalogTypeDock ?: return
        val typeRow=catalogTypeRow ?: return
        val hint=catalogTypeHint ?: return
        NavTab.entries.forEachIndexed { idx,navTab ->
            val btn=nav.getOrNull(idx) as? TextView ?: return@forEachIndexed
            val selected=navTab==tab
            if(btn.isSelected!=selected) btn.isSelected=selected
        }
        ContentType.entries.forEach { type ->
            val btn=typeButtons[type] as? TextView ?: return@forEach
            val selected=library.contentType==type
            if(btn.isSelected!=selected) btn.isSelected=selected
            btn.nextFocusUpId=nav.getOrNull(tab.ordinal)?.id ?: btn.id
        }
        val showTypeDock=tab==NavTab.HOME || tab==NavTab.SEARCH
        (dock.parent as? ViewGroup)?.removeView(dock)
        (hint.parent as? ViewGroup)?.removeView(hint)
        (typeRow.parent as? ViewGroup)?.removeView(typeRow)
        if(showTypeDock) {
            if(inlineContentFilters()) {
                top.addView(dock,lp(-2,-2))
            } else {
                typeRow.addView(dock,lp(-2,-2))
                if(tab==NavTab.HOME) typeRow.addView(hint,lp(-2,-2))
                shell.addView(typeRow,2)
            }
            typeButtons[library.contentType]?.id?.let { typeId ->
                nav.forEach { it.nextFocusDownId=typeId }
            }
        }
    }
    private fun attachTabPane(pane: View) {
        val host=catalogTabHost ?: return
        if(host.childCount==1 && host.getChildAt(0)===pane) return
        host.removeAllViews()
        (pane.parent as? ViewGroup)?.removeView(pane)
        host.addView(pane,FrameLayout.LayoutParams(-1,-1))
    }
    private fun showCatalog(load: Boolean=false,focusNav: Boolean=false,focusType: Boolean=false,forceRefresh: Boolean=false,focusControl: String?=null,restoring: Boolean=false) {
        if(tab==NavTab.CATEGORY && !categoryLibraryInitialized) {
            categoryLibrary=CategoryLibrary.fromContentType(library.contentType)
            categoryLibraryInitialized=true
        }
        if(tab==NavTab.RANKING && !rankBoardInitialized) {
            selectedRankBoard=CatalogTaxonomy.defaultBoard(library.contentType)
            lastRankBoardByGroup[selectedRankBoard.group]=selectedRankBoard
            rankBoardInitialized=true
        }
        val wasRestoreStopped=restoreStoppedPage
        initialCatalogPending=false; restoreStoppedPage=false; pendingDetail=null
        val returningToCatalog=screen!="catalog" || restoring || wasRestoreStopped
        cancelFeedWork()
        cancelPrefetch()
        screen="catalog"
        if(::account.isInitialized) account.deferPeriodicSync=false
        ensureCatalogShell()
        if(foreground && library.isLoaded && accountReady && !favoriteMonitor.running) {
            scheduleDelayedFavoriteCheck()
        }
        if(collection!=null) {
            showCollectionTab(focusNav,returningToCatalog)
            return
        }
        when(tab) {
            NavTab.HOME -> showHomeTab(load,focusNav,focusType,forceRefresh,returningToCatalog)
            NavTab.CATEGORY -> showCategoryTab(load,focusNav,focusControl,forceRefresh,returningToCatalog)
            NavTab.RANKING -> showRankingTab(load,focusNav,focusControl,forceRefresh,returningToCatalog)
            NavTab.SEARCH -> showSearchTab(load,focusNav,focusType,returningToCatalog)
            NavTab.FAVORITES -> showFavoritesTab(focusNav,returningToCatalog)
            NavTab.HISTORY -> showHistoryTab(focusNav,returningToCatalog)
            NavTab.SETTINGS -> showSettingsTab(focusNav)
        }
    }
    private fun showSettingsTab(focusNav: Boolean) {
        activeWaterfall=null; selectionPreview=null; activeFeedKey=""
        val scroll=ScrollView(this); val body=column(); scroll.addView(body)
        settingsPane=scroll
        attachTabPane(scroll)
        settings(body)
        if(focusNav) nav[NavTab.SETTINGS.ordinal].requestFocus()
    }
    private fun showHomeTab(load: Boolean,focusNav: Boolean,focusType: Boolean,forceRefresh: Boolean,returning: Boolean) {
        val homeKey=FeedKeys.home(library.contentType)
        activeFeedKey=homeKey
        val existingHome=homeScreen
        val home=if(existingHome!=null) {
            existingHome
        } else {
            val preview=SeriesPreview(
                context=this,
                compact=false,
                metadata=true,
                onLoadCover=::loadCover,
                getCachedThumb={ url -> artwork.getCachedAnySize(url) },
                onClearCover=::clearPreviewCover,
            )
            selectionPreview=preview
            val top=if(inlineContentFilters()) nav[NavTab.HOME.ordinal] else typeButtons.getValue(library.contentType)
            HomeScreen(
                context=this,
                top=top,
                preview=preview,
                loadCover=::loadCardCover,
                selected={ item,label -> preview.show(item,if(label.startsWith("第 ")) selectionStatus(item) else listOf(label,selectionStatus(item)).filter { it.isNotBlank() }.joinToString(" · ")) },
                open={ item,resume -> openDetail(item,resume) },
                actions=::quickActions,
                remember={ catalogFocus=it },
                connectTop={ id ->
                    typeButtons.values.forEach { it.nextFocusDownId=id }
                    if(inlineContentFilters()) nav.forEach { it.nextFocusDownId=id }
                },
                sharedPool=sharedCardPool,
                onChannelActivated={ shelfKey -> onHomeChannelActivated(shelfKey) },
                onNearBottom={ shelfKey,focusedPos,count,cols -> onHomeChannelNearBottom(shelfKey,focusedPos,count,cols) },
                clearCover=::clearCardCover,
            ).also { homeScreen=it }
        }
        activeWaterfall=null
        attachTabPane(home)
        val cachedFeed=if(!forceRefresh) repository.peekFeed(homeKey) else null
        var needsNetwork=load || forceRefresh
        if(cachedFeed!=null) {
            catalog=cachedFeed.items; hasMore=cachedFeed.hasMore; ranking=null; homeFromCache=false
            loadedPages=cachedFeed.loadedPages; catalogNotice=cachedFeed.notice; foundCount=cachedFeed.items.size
            needsNetwork=false
            maybeStartPrewarm()
        } else if(needsNetwork) {
            val diskCached=if(!forceRefresh) library.cachedHome(library.contentType) else null
            if(diskCached!=null) {
                catalog=diskCached.items; hasMore=diskCached.hasMore; ranking=null; homeFromCache=true
                loadedPages=diskCached.loadedPages; catalogNotice=""; foundCount=diskCached.items.size
            } else if(catalog.isEmpty()) {
                homeFromCache=false; hasMore=false; loadedPages=1; catalogNotice=""; foundCount=0
            }
        }
        homeUpdateCount=library.updatedFavorites()
        val requestGridFocus=!focusNav && !focusType
        if(existingHome!=null && homePosition!=null && !forceRefresh && !needsNetwork) {
            home.updateShelves(homeShelves(),requestFocus=requestGridFocus)
            home.reloadArtwork()
            if(returning) home.refreshSelection()
        } else {
            home.render(
                shelves=homeShelves(),
                focus=catalogFocus,
                requestFocus=requestGridFocus,
                more=null,
                position=homePosition,
                openCategories={ openCategoryBrowser(CategoryLibrary.fromContentType(library.contentType)) },
            )
            if(returning) { home.reloadArtwork(); home.refreshSelection() }
        }
        home.refresh.text=if(needsNetwork) {
            if(homeFromCache) "已显示上次内容 · 正在更新片库…" else "正在发现好故事…"
        } else {
            "刷新片库 · 已载入 ${catalog.size} 部"+(if(catalogNotice.isBlank()) "" else " · $catalogNotice")
        }
        home.refresh.setOnClickListener { showCatalog(load=true,forceRefresh=true) }
        typeButtons.values.forEach { it.nextFocusDownId=home.firstId() }
        if(inlineContentFilters()) nav.forEach { it.nextFocusDownId=home.firstId() }
        if(focusNav) nav[NavTab.HOME.ordinal].requestFocus()
        else if(focusType) typeButtons.getValue(library.contentType).requestFocus()

        val hot=catalog.filterNot { it.id in library.hidden() }
        if(hot.isNotEmpty() && !homeContentLogged) {
            homeContentLogged=true
            home.post { android.util.Log.i("HongguoTV","Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}") }
        }
        if(launchStarted>0) {
            val started=launchStarted; launchStarted=0
            home.post { android.util.Log.i("HongguoTV","Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}") }
        }
        if(!needsNetwork) return

        val reqType=library.contentType
        val cursor=cursorFor(homeKey); val seq=cursor.nextRequest()
        val scope=RequestScope(); feedWorkScope=scope
        feedWorkJob=io.submit {
            try {
                val snap=scope.run { repository.loadWaterfallInitial(homeKey,force=forceRefresh) }
                main.post {
                    if(isDestroyed || !cursor.isCurrent(seq)) return@post
                    library.cacheHome(reqType,snap.items,snap.hasMore,snap.loadedPages)
                    maybeStartPrewarm()
                    if(screen!="catalog" || tab!=NavTab.HOME || library.contentType!=reqType) return@post
                    if((homeFromCache || tvTools.showing || updater.showing) && !forceRefresh) {
                        home.refresh.text="热门已更新 · 按确认查看"
                        home.refresh.setOnClickListener {
                            catalog=snap.items; hasMore=snap.hasMore; ranking=null; loadedPages=snap.loadedPages
                            catalogNotice=snap.notice; foundCount=snap.items.size; homeFromCache=false
                            home.updateShelves(homeShelves(),requestFocus=false)
                            home.refresh.text="刷新片库 · 已载入 ${catalog.size} 部"
                            home.refresh.setOnClickListener { showCatalog(load=true,forceRefresh=true) }
                        }
                    } else {
                        catalog=snap.items; hasMore=snap.hasMore; ranking=null; loadedPages=snap.loadedPages
                        catalogNotice=snap.notice; foundCount=snap.items.size; homeFromCache=false
                        val keepNav=nav.any { it.hasFocus() }; val keepType=typeButtons.values.any { it.hasFocus() }
                        home.updateShelves(homeShelves(),requestFocus=!keepNav && !keepType)
                        home.refresh.text="刷新片库 · 已载入 ${catalog.size} 部"+(if(catalogNotice.isBlank()) "" else " · $catalogNotice")
                        home.refresh.setOnClickListener { showCatalog(load=true,forceRefresh=true) }
                    }
                }
            } catch(_: Exception) {
                main.post {
                    if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.HOME) return@post
                    home.refresh.text=if(catalog.isNotEmpty()) "当前显示上次内容 · 联网后按确认刷新" else "热门暂时无法加载 · 按确认重试"
                    home.refresh.setOnClickListener { showCatalog(load=true,forceRefresh=true) }
                }
            }
        }
    }
    private fun onHomeChannelActivated(shelfKey: String) {
        homeHydrateScope?.cancelAsync(io); homeHydrateScope=null
        homeHydrateJob?.cancel(true); homeHydrateJob=null
        val slug=DiscoveryShelves.categorySlugFor(shelfKey) ?: return
        val catLib=CategoryLibrary.fromContentType(library.contentType)
        val feedKey=FeedKeys.category(catLib,slug)
        val cached=repository.peekFeed(feedKey)
        if(cached!=null) {
            val hidden=library.hidden()
            val added=cached.items.filterNot { it.id in hidden }.map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) }
            homeScreen?.appendChannelEntries(shelfKey,added)
            if(cached.hasMore) repository.prefetchNextSlice(feedKey)
            return
        }
        if(networkMetered() || !networkAvailable()) return
        val scope=RequestScope(); homeHydrateScope=scope
        val reqType=library.contentType
        homeHydrateJob=io.submit {
            val snap=runCatching { scope.run { repository.loadWaterfallInitial(feedKey) } }.getOrNull() ?: return@submit
            main.post {
                if(isDestroyed || homeHydrateScope!==scope || screen!="catalog" || tab!=NavTab.HOME || library.contentType!=reqType) return@post
                val hidden=library.hidden()
                val added=snap.items.filterNot { it.id in hidden }.map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) }
                homeScreen?.appendChannelEntries(shelfKey,added)
            }
        }
    }
    private fun onHomeChannelNearBottom(shelfKey: String,focusedPos: Int,currentCount: Int,columns: Int) {
        if(networkMetered() || !networkAvailable()) return
        val reqType=library.contentType
        if(shelfKey=="hot") {
            if(homeFromCache) return
            val homeKey=FeedKeys.home(reqType)
            val snapNow=repository.peekFeed(homeKey) ?: return
            val cursor=cursorFor(homeKey)
            if(!WaterfallCursor.shouldLoadMore(focusedPos,currentCount,columns,snapNow.hasMore,cursor.loadingMore)) return
            cancelMoreWork()
            cursor.loadingMore=true
            activeMoreCursor=cursor
            val scope=RequestScope(); moreWorkScope=scope
            moreWorkJob=io.submit {
                try {
                    val nextSnap=scope.run { repository.loadWaterfallMore(homeKey) }
                    main.post {
                        if(moreWorkScope!==scope) return@post
                        if(activeMoreCursor===cursor) activeMoreCursor=null
                        cursor.loadingMore=false
                        if(isDestroyed || screen!="catalog" || tab!=NavTab.HOME || library.contentType!=reqType) return@post
                        catalog=nextSnap.items; hasMore=nextSnap.hasMore; loadedPages=nextSnap.loadedPages
                        val hidden=library.hidden()
                        val entries=nextSnap.items.filterNot { it.id in hidden }.map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) }
                        homeScreen?.appendChannelEntries("hot",entries)
                        homeScreen?.refresh?.text="刷新片库 · 已载入 ${catalog.size} 部"
                    }
                } catch(_: Exception) {
                    main.post {
                        if(moreWorkScope!==scope) return@post
                        if(activeMoreCursor===cursor) activeMoreCursor=null
                        cursor.loadingMore=false
                    }
                }
            }
            return
        }
        val slug=DiscoveryShelves.categorySlugFor(shelfKey) ?: return
        val catLib=CategoryLibrary.fromContentType(reqType)
        val feedKey=FeedKeys.category(catLib,slug)
        val snapNow=repository.peekFeed(feedKey) ?: return
        val cursor=cursorFor(feedKey)
        if(!WaterfallCursor.shouldLoadMore(focusedPos,currentCount,columns,snapNow.hasMore,cursor.loadingMore)) return
        cancelMoreWork()
        cursor.loadingMore=true
        activeMoreCursor=cursor
        val scope=RequestScope(); moreWorkScope=scope
        moreWorkJob=io.submit {
            try {
                val nextSnap=scope.run { repository.loadWaterfallMore(feedKey) }
                main.post {
                    if(moreWorkScope!==scope) return@post
                    if(activeMoreCursor===cursor) activeMoreCursor=null
                    cursor.loadingMore=false
                    if(isDestroyed || screen!="catalog" || tab!=NavTab.HOME || library.contentType!=reqType) return@post
                    val hidden=library.hidden()
                    val entries=nextSnap.items.filterNot { it.id in hidden }.map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) }
                    homeScreen?.appendChannelEntries(shelfKey,entries)
                }
            } catch(_: Exception) {
                main.post {
                    if(moreWorkScope!==scope) return@post
                    if(activeMoreCursor===cursor) activeMoreCursor=null
                    cursor.loadingMore=false
                }
            }
        }
    }
    private fun ensureCategoryPane(): LinearLayout {
        categoryPane?.let { return it }
        val large=resources.configuration.fontScale>1.2f
        val railWidth=if(large) 172 else 156
        val paneRoot=column()
        val heading=row().apply { setPadding(0,dp(4),0,dp(8)) }
        heading.addView(text("内容分类",if(large) 19f else 22f).apply {
            setTypeface(null,Typeface.BOLD); maxLines=1; ellipsize=TextUtils.TruncateAt.END
        },lp(-2,-2).apply { rightMargin=dp(12) })
        val libDock=row().apply { setPadding(dp(3),dp(3),dp(3),dp(3)); background=TvStyle.panelBackground(this@MainActivity,radiusDp=TvStyle.RADIUS_MD) }
        val libEntries=CategoryLibrary.entries
        val libPadH=dp(if(large) 10 else 14)
        categoryLibraryButtons.clear()
        libEntries.forEachIndexed { idx,lib ->
            val selectedLib=lib==categoryLibrary
            val btn=button(lib.label,selectedLib) {
                if(categoryLibrary!=lib) {
                    categoryLibrary=lib; categoryLibraryInitialized=true; selectedCategorySlug=null
                    rebuildCategoryRail()
                    paintCategoryHeader()
                    activateCategoryFeed(null,forceRefresh=false,wantGridFocus=false,debounceMs=80L)
                }
            }.apply {
                isSelected=selectedLib; nextFocusUpId=nav[NavTab.CATEGORY.ordinal].id
                textSize=TvStyle.TEXT_META_SP; maxLines=1; minHeight=dp(TvStyle.MIN_TARGET_DP); setPadding(libPadH,dp(8),libPadH,dp(8))
                background=TvStyle.accentPillBackground(this@MainActivity,normalFill=Color.TRANSPARENT,radiusDp=8)
                setTextColor(TvStyle.accentFocusTextColor(defaultColor=muted,selectedColor=accent))
                typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
                setOnFocusChangeListener { _,focused ->
                    TvStyle.applyFocusElevation(this,focused)
                }
            }
            libDock.addView(btn,lp(-2,-2).apply { if(idx<libEntries.lastIndex) rightMargin=dp(3) })
            categoryLibraryButtons[lib]=btn
        }
        heading.addView(libDock,lp(-2,-2))
        val statusView=text(categoryStatusText(),TvStyle.TEXT_META_SP,muted).apply {
            maxLines=1; ellipsize=TextUtils.TruncateAt.END; gravity=Gravity.END or Gravity.CENTER_VERTICAL
        }
        categoryStatus=statusView
        heading.addView(statusView,lp(0,-2).apply { weight=1f; leftMargin=dp(12); rightMargin=dp(10) })
        val refreshBtn=addButton(heading,"刷新分类") {
            activateCategoryFeed(selectedCategorySlug,forceRefresh=true,wantGridFocus=true)
        }.apply {
            textSize=TvStyle.TEXT_META_SP; minHeight=dp(TvStyle.MIN_TARGET_DP); nextFocusUpId=nav[NavTab.CATEGORY.ordinal].id
            (layoutParams as? LinearLayout.LayoutParams)?.rightMargin=0
        }
        categoryRefresh=refreshBtn
        paneRoot.addView(heading)
        val headerRow=libEntries.mapNotNull { categoryLibraryButtons[it] }+listOf(refreshBtn)
        headerRow.forEachIndexed { idx,btn ->
            btn.nextFocusUpId=nav[NavTab.CATEGORY.ordinal].id
            btn.nextFocusLeftId=headerRow.getOrNull(idx-1)?.id ?: btn.id
            btn.nextFocusRightId=headerRow.getOrNull(idx+1)?.id ?: btn.id
        }

        val split=row().apply { gravity=Gravity.TOP; clipChildren=false }
        paneRoot.addView(split,lp(-1,0).apply { weight=1f })
        val side=column().apply {
            setPadding(dp(8),dp(8),dp(8),dp(8))
            background=TvStyle.panelBackground(this@MainActivity)
        }
        side.addView(text("官方题材",TvStyle.TEXT_META_SP,muted).apply {
            setPadding(dp(8),dp(2),0,dp(8)); setTypeface(null,Typeface.BOLD)
        })
        val rScroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false }
        val rCol=column()
        rScroll.addView(rCol)
        side.addView(rScroll,lp(-1,0).apply { weight=1f })
        split.addView(side,lp(dp(railWidth),-1).apply { rightMargin=dp(16) })
        categoryRailScroll=rScroll; categoryRail=rCol

        val rightPane=column()
        split.addView(rightPane,lp(0,-1).apply { weight=1f })
        val preview=SeriesPreview(this,compact=false,metadata=true,onLoadCover=::loadCover,getCachedThumb={ url -> artwork.getCachedAnySize(url) },onClearCover=::clearPreviewCover)
        categoryPreview=preview
        rightPane.addView(preview,lp(-1,-2).apply { bottomMargin=dp(8) })
        val cols=if(large || widthDp()<900) 4 else 5
        val wf=PosterWaterfallView(
            context=this,
            columns=cols,
            reservedWidthDp=railWidth+16,
            gapDp=12,
            verticalChromeDp=if(large) 210 else 190,
            loadCover=::loadCardCover,
            sharedPool=sharedCardPool,
            clearCover=::clearCardCover,
        ).apply {
            onLeftEdgeFocus={ categoryRailButtons[selectedCategorySlug.orEmpty()] ?: categoryRailButtons.values.firstOrNull() }
            onTopEdgeFocus={ categoryLibraryButtons[categoryLibrary] ?: nav[NavTab.CATEGORY.ordinal] }
            onCardFocused={ card,idx,_ ->
                if(renderedCategoryKey==activeFeedKey) {
                    catalogFocus=card.series.id
                    cursorFor(activeFeedKey).apply { focusKey=card.key; scrollPos=idx }
                    preview.show(card.series,selectionStatus(card.series))
                }
            }
            onCardClicked={ card,_ -> catalogFocus=card.series.id; openDetail(card.series,false) }
            onCardLongClicked={ card,v -> catalogFocus=card.series.id; quickActions(card.series,v) }
            onNearBottom={ focusedPos,total -> loadCategoryMore(focusedPos,total) }
        }
        categoryWaterfall=wf
        rightPane.addView(wf,lp(-1,0).apply { weight=1f })
        categoryPane=paneRoot
        return paneRoot
    }
    private fun paintCategoryHeader() {
        CategoryLibrary.entries.forEach { lib ->
            val btn=categoryLibraryButtons[lib] ?: return@forEach
            val selected=lib==categoryLibrary
            if(btn.isSelected!=selected) btn.isSelected=selected
        }
        val activeLibBtn=categoryLibraryButtons[categoryLibrary] ?: nav[NavTab.CATEGORY.ordinal]
        nav.forEach { it.nextFocusDownId=activeLibBtn.id }
    }
    private fun paintCategoryRail() {
        val activeKey=selectedCategorySlug.orEmpty()
        categoryRailButtons.forEach { (key,btn) ->
            val selected=key==activeKey
            if(btn.isSelected!=selected) btn.isSelected=selected
        }
        val activeBtn=categoryRailButtons[activeKey] ?: categoryRailButtons.values.firstOrNull() ?: return
        categoryRailScroll?.post {
            val rScroll=categoryRailScroll ?: return@post
            if(activeBtn.isAttachedToWindow && rScroll.height>0) {
                val targetY=(activeBtn.top-(rScroll.height-activeBtn.height)/2).coerceAtLeast(0)
                rScroll.scrollTo(0,targetY)
            }
        }
    }
    private fun rebuildCategoryRail() {
        if(categoryRailBuiltLib==categoryLibrary && categoryRailButtons.isNotEmpty()) {
            paintCategoryRail()
            return
        }
        val rail=categoryRail ?: return
        rail.removeAllViews(); categoryRailButtons.clear()
        categoryRailBuiltLib=categoryLibrary
        val categories=listOf<Pair<String?,String>>(null to "全部")+repository.categories(categoryLibrary).map { it.slug to it.name }
        val activeLibBtn=categoryLibraryButtons[categoryLibrary] ?: nav[NavTab.CATEGORY.ordinal]
        categories.forEach { (catSlug,catName) ->
            val key=catSlug.orEmpty()
            val selectedCat=catSlug==selectedCategorySlug
            val btn=text(catName,TvStyle.TEXT_META_SP).apply {
                id=View.generateViewId(); tag="cat:$key"; isFocusable=true; isFocusableInTouchMode=true
                minHeight=dp(42); maxLines=1; ellipsize=TextUtils.TruncateAt.END; gravity=Gravity.CENTER_VERTICAL
                setPadding(dp(12),dp(8),dp(8),dp(8))
                background=TvStyle.channelItemBackground(this@MainActivity)
                setTextColor(TvStyle.surfaceFocusTextColor())
                isSelected=selectedCat
                typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
                contentDescription="${categoryLibrary.label}，$catName，确认切换分类"
                setOnFocusChangeListener { _,focused ->
                    TvStyle.applyFocusElevation(this,focused)
                }
                setOnClickListener {
                    if(selectedCategorySlug!=catSlug) {
                        selectedCategorySlug=catSlug
                        paintCategoryRail()
                        activateCategoryFeed(catSlug,forceRefresh=false,wantGridFocus=false,debounceMs=80L)
                    } else {
                        categoryWaterfall?.requestCardFocus(cursorFor(activeFeedKey).focusKey)
                    }
                }
                setOnKeyListener { _,code,event ->
                    if(code==KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if(event.action==KeyEvent.ACTION_DOWN) {
                            if(categoryWaterfall?.requestCardFocus(cursorFor(activeFeedKey).focusKey)!=true) {
                                categoryRefresh?.requestFocus()
                            }
                        }
                        true
                    } else false
                }
            }
            rail.addView(btn,lp(-1,-2).apply { bottomMargin=dp(4) })
            categoryRailButtons[key]=btn
        }
        val railList=categoryRailButtons.values.toList()
        railList.forEachIndexed { idx,btn ->
            btn.nextFocusUpId=railList.getOrNull(idx-1)?.id ?: activeLibBtn.id
            btn.nextFocusDownId=railList.getOrNull(idx+1)?.id ?: btn.id
            btn.nextFocusLeftId=btn.id
            btn.nextFocusRightId=categoryRefresh?.id ?: activeLibBtn.id
        }
        paintCategoryRail()
    }
    private fun toCategoryCards(items: List<Series>): List<PosterWaterfallView.CardItem> = items.map { item ->
        PosterWaterfallView.CardItem(
            key=item.id,
            series=item,
            badgeText=item.badge,
            contentDesc=item.title,
        )
    }
    private fun showCategoryTab(load: Boolean,focusNav: Boolean,focusControl: String?,forceRefresh: Boolean,returning: Boolean) {
        val pane=ensureCategoryPane()
        selectionPreview=categoryPreview
        activeWaterfall=categoryWaterfall
        attachTabPane(pane)
        paintCategoryHeader()
        rebuildCategoryRail()
        val key=FeedKeys.category(categoryLibrary,selectedCategorySlug)
        val wantGrid=focusControl=="grid" || (!focusNav && focusControl==null)
        if(returning && !forceRefresh && renderedCategoryKey==key && activeFeedKey==key && (categoryWaterfall?.currentItemCount() ?: 0)>0) {
            categoryWaterfall?.rebindMissingCovers()
            val curKey=cursorFor(key).focusKey
            val previewItem=categoryWaterfall?.getItemByKey(curKey)?.series ?: categoryWaterfall?.getItem(0)?.series
            categoryPreview?.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
            if(focusNav) nav[NavTab.CATEGORY.ordinal].requestFocus()
            else if(wantGrid) categoryWaterfall?.requestCardFocus(curKey)
            return
        }
        activateCategoryFeed(selectedCategorySlug,forceRefresh=forceRefresh || (load && repository.peekFeed(key)==null),wantGridFocus=wantGrid,focusNav=focusNav,debounceMs=0L)
    }
    private fun activateCategoryFeed(slug: String?,forceRefresh: Boolean,wantGridFocus: Boolean,focusNav: Boolean=false,debounceMs: Long=0L) {
        val key=FeedKeys.category(categoryLibrary,slug)
        activeFeedKey=key
        val wf=categoryWaterfall ?: return
        val preview=categoryPreview ?: return
        val cursor=cursorFor(key)
        val seq=cursor.nextRequest()
        cancelFeedWork()
        val cached=if(!forceRefresh) repository.peekFeed(key) else null
        if(cached!=null) {
            renderedCategoryKey=key
            catalog=cached.items; hasMore=cached.hasMore; ranking=null; loadedPages=cached.loadedPages; categoryTotalPages=cached.totalPages
            categoryStatus?.text=categoryStatusText(loading=false,loadedCount=cached.items.size)
            val cards=toCategoryCards(cached.items)
            wf.submitItems(cards,focusKey=cursor.focusKey.ifBlank { catalogFocus },scrollPos=cursor.scrollPos,requestFocus=wantGridFocus && !focusNav,emptyText="该分类暂无可显示的剧集，可切换其他题材或刷新重试。")
            val previewItem=wf.getItemByKey(cursor.focusKey)?.series ?: cached.items.firstOrNull()
            preview.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
            wireCategoryHeaderFocusDown(wf)
            if(focusNav) nav[NavTab.CATEGORY.ordinal].requestFocus()
            if(cached.hasMore) repository.prefetchNextSlice(key)
            return
        }
        renderedCategoryKey=""
        catalog=emptyList(); hasMore=false; ranking=null; loadedPages=1; categoryTotalPages=null
        categoryStatus?.text=categoryStatusText(loading=true)
        wf.submitItems(emptyList(),emptyText="正在加载「${activeCategoryName()}」…")
        preview.show(null,"")
        if(focusNav) nav[NavTab.CATEGORY.ordinal].requestFocus()
        val runFetch=Runnable {
            if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.CATEGORY || activeFeedKey!=key) return@Runnable
            val scope=RequestScope(); feedWorkScope=scope
            feedWorkJob=io.submit {
                try {
                    val snap=scope.run { repository.loadWaterfallInitial(key,force=forceRefresh) }
                    main.post {
                        if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.CATEGORY || activeFeedKey!=key) return@post
                        renderedCategoryKey=key
                        catalog=snap.items; hasMore=snap.hasMore; ranking=null; loadedPages=snap.loadedPages; categoryTotalPages=snap.totalPages
                        categoryStatus?.text=categoryStatusText(loading=false,loadedCount=snap.items.size)
                        val cards=toCategoryCards(snap.items)
                        val keepRailOrNav=nav.any { it.hasFocus() } || categoryRailButtons.values.any { it.hasFocus() } || categoryLibraryButtons.values.any { it.hasFocus() }
                        wf.submitItems(cards,focusKey=cursor.focusKey.ifBlank { catalogFocus },scrollPos=cursor.scrollPos,requestFocus=wantGridFocus && !keepRailOrNav,emptyText="该分类暂无可显示的剧集，可切换其他题材或刷新重试。")
                        val previewItem=wf.getItemByKey(cursor.focusKey)?.series ?: snap.items.firstOrNull()
                        preview.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
                        wireCategoryHeaderFocusDown(wf)
                    }
                } catch(_: Exception) {
                    main.post {
                        if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.CATEGORY || activeFeedKey!=key) return@post
                        renderedCategoryKey=""
                        categoryStatus?.text="${categoryLibrary.label} · ${activeCategoryName()} · 加载失败"
                        wf.submitItems(emptyList(),emptyText="加载失败，请按「刷新分类」重试。")
                    }
                }
            }
        }
        coldSwitchRunnable=runFetch
        if(forceRefresh || debounceMs<=0L) runFetch.run() else main.postDelayed(runFetch,debounceMs)
    }
    private fun wireCategoryHeaderFocusDown(wf: PosterWaterfallView) {
        val activeRailBtn=categoryRailButtons[selectedCategorySlug.orEmpty()] ?: categoryRailButtons.values.firstOrNull()
        wf.post {
            val gridId=wf.firstFocusableId().takeIf { it!=View.NO_ID } ?: activeRailBtn?.id ?: return@post
            categoryLibraryButtons.values.forEach { it.nextFocusDownId=gridId }
            categoryRefresh?.nextFocusDownId=gridId
            categoryRailButtons.values.forEach { it.nextFocusRightId=gridId }
        }
    }
    private fun loadCategoryMore(focusedPos: Int,total: Int) {
        val key=activeFeedKey
        if(!key.startsWith("cat:") || tab!=NavTab.CATEGORY || renderedCategoryKey!=key) return
        val wf=categoryWaterfall ?: return
        val cursor=cursorFor(key)
        val snapNow=repository.peekFeed(key) ?: return
        if(!WaterfallCursor.shouldLoadMore(focusedPos,total,wf.columnCount(),snapNow.hasMore,cursor.loadingMore)) return
        val seq=cursor.requestSeq
        cancelMoreWork()
        cursor.loadingMore=true
        activeMoreCursor=cursor
        val scope=RequestScope(); moreWorkScope=scope
        moreWorkJob=io.submit {
            try {
                val nextSnap=scope.run { repository.loadWaterfallMore(key) }
                main.post {
                    if(moreWorkScope!==scope) return@post
                    if(activeMoreCursor===cursor) activeMoreCursor=null
                    cursor.loadingMore=false
                    if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.CATEGORY || activeFeedKey!=key || renderedCategoryKey!=key) return@post
                    val oldCount=wf.currentItemCount()
                    catalog=nextSnap.items; hasMore=nextSnap.hasMore; loadedPages=nextSnap.loadedPages; categoryTotalPages=nextSnap.totalPages
                    if(nextSnap.items.size>oldCount) {
                        val added=nextSnap.items.subList(oldCount,nextSnap.items.size)
                        wf.appendItems(toCategoryCards(added))
                    }
                    categoryStatus?.text=categoryStatusText(loading=false,loadedCount=nextSnap.items.size)
                }
            } catch(_: Exception) {
                main.post {
                    if(moreWorkScope!==scope) return@post
                    if(activeMoreCursor===cursor) activeMoreCursor=null
                    cursor.loadingMore=false
                }
            }
        }
    }
    private fun ensureRankingPane(): LinearLayout {
        rankingPane?.let { return it }
        val large=resources.configuration.fontScale>1.2f
        val paneRoot=column()
        val heading=row().apply { setPadding(0,dp(4),0,dp(6)) }
        val titleView=text(selectedRankBoard.title,if(large) 19f else 22f).apply {
            setTypeface(null,Typeface.BOLD); maxLines=1; ellipsize=TextUtils.TruncateAt.END
        }
        rankingTitleView=titleView
        heading.addView(titleView,lp(-2,-2).apply { rightMargin=dp(12) })
        val groupDock=row().apply { setPadding(dp(3),dp(3),dp(3),dp(3)); background=TvStyle.panelBackground(this@MainActivity,radiusDp=TvStyle.RADIUS_MD) }
        val groups=RankGroup.entries
        val groupPadH=dp(if(large) 9 else 13)
        rankGroupButtons.clear()
        groups.forEachIndexed { idx,grp ->
            val selectedGroup=grp==selectedRankBoard.group
            val btn=button(grp.label,selectedGroup) {
                if(selectedRankBoard.group!=grp) {
                    selectedRankBoard=lastRankBoardByGroup[grp] ?: CatalogTaxonomy.boardsFor(grp).first()
                    lastRankBoardByGroup[grp]=selectedRankBoard
                    rebuildRankingBoards()
                    paintRankingGroups()
                    activateRankingFeed(selectedRankBoard,forceRefresh=false,wantGridFocus=false,debounceMs=80L)
                }
            }.apply {
                isSelected=selectedGroup; nextFocusUpId=nav[NavTab.RANKING.ordinal].id
                textSize=TvStyle.TEXT_META_SP; maxLines=1; minHeight=dp(TvStyle.MIN_TARGET_DP); setPadding(groupPadH,dp(7),groupPadH,dp(7))
                background=TvStyle.accentPillBackground(this@MainActivity,normalFill=Color.TRANSPARENT,radiusDp=8)
                setTextColor(TvStyle.accentFocusTextColor(defaultColor=muted,selectedColor=accent))
                typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
                setOnFocusChangeListener { _,focused ->
                    TvStyle.applyFocusElevation(this,focused)
                }
            }
            groupDock.addView(btn,lp(-2,-2).apply { if(idx<groups.lastIndex) rightMargin=dp(3) })
            rankGroupButtons[grp]=btn
        }
        heading.addView(groupDock,lp(-2,-2))
        heading.addView(Space(this),lp(0,1).apply { weight=1f })
        val refreshBtn=addButton(heading,"刷新榜单") {
            activateRankingFeed(selectedRankBoard,forceRefresh=true,wantGridFocus=true)
        }.apply {
            textSize=TvStyle.TEXT_META_SP; minHeight=dp(TvStyle.MIN_TARGET_DP); nextFocusUpId=nav[NavTab.RANKING.ordinal].id
            (layoutParams as? LinearLayout.LayoutParams)?.rightMargin=0
        }
        rankRefresh=refreshBtn
        paneRoot.addView(heading)

        val boardScroll=HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled=false; clipToPadding=false }
        val bRow=row().apply { setPadding(0,dp(2),0,dp(4)) }
        boardScroll.addView(bRow)
        rankingBoardRow=bRow
        paneRoot.addView(boardScroll,lp(-1,-2))

        val sub=text("官方榜单 · ${selectedRankBoard.title}",TvStyle.TEXT_META_SP,muted).apply { setPadding(0,dp(2),0,dp(6)) }
        rankSubtitle=sub
        paneRoot.addView(sub)

        val preview=SeriesPreview(this,compact=large,metadata=!large,onLoadCover=::loadCover,getCachedThumb={ url -> artwork.getCachedAnySize(url) },onClearCover=::clearPreviewCover)
        rankingPreview=preview
        paneRoot.addView(preview,lp(-1,-2).apply { bottomMargin=dp(8) })
        val cols=if(large) 5 else 6
        val wf=PosterWaterfallView(
            context=this,
            columns=cols,
            reservedWidthDp=0,
            gapDp=14,
            verticalChromeDp=if(large) 235 else 245,
            loadCover=::loadCardCover,
            sharedPool=sharedCardPool,
            clearCover=::clearCardCover,
        ).apply {
            onTopEdgeFocus={ rankBoardButtons[selectedRankBoard.slug] ?: nav[NavTab.RANKING.ordinal] }
            onCardFocused={ card,idx,_ ->
                if(renderedRankingKey==activeFeedKey) {
                    catalogFocus=card.series.id
                    cursorFor(activeFeedKey).apply { focusKey=card.key; scrollPos=idx }
                    preview.show(card.series,selectionStatus(card.series))
                }
            }
            onCardClicked={ card,_ -> catalogFocus=card.series.id; openDetail(card.series,false) }
            onCardLongClicked={ card,v -> catalogFocus=card.series.id; quickActions(card.series,v) }
            onNearBottom={ focusedPos,total -> loadRankingMore(focusedPos,total) }
        }
        rankingWaterfall=wf
        paneRoot.addView(wf,lp(-1,0).apply { weight=1f })
        rankingPane=paneRoot
        return paneRoot
    }
    private fun paintRankingGroups() {
        rankingTitleView?.text=selectedRankBoard.title
        RankGroup.entries.forEach { grp ->
            val btn=rankGroupButtons[grp] ?: return@forEach
            val selected=grp==selectedRankBoard.group
            if(btn.isSelected!=selected) btn.isSelected=selected
        }
        val activeGroupBtn=rankGroupButtons[selectedRankBoard.group] ?: nav[NavTab.RANKING.ordinal]
        nav.forEach { it.nextFocusDownId=activeGroupBtn.id }
    }
    private fun paintRankingBoards() {
        rankingTitleView?.text=selectedRankBoard.title
        rankBoardButtons.forEach { (slug,btn) ->
            val selected=slug==selectedRankBoard.slug
            if(btn.isSelected!=selected) btn.isSelected=selected
        }
    }
    private fun rebuildRankingBoards() {
        if(rankingBoardBuiltGroup==selectedRankBoard.group && rankBoardButtons.isNotEmpty()) {
            paintRankingBoards()
            return
        }
        val bRow=rankingBoardRow ?: return
        bRow.removeAllViews(); rankBoardButtons.clear()
        rankingBoardBuiltGroup=selectedRankBoard.group
        val large=resources.configuration.fontScale>1.2f
        val boards=CatalogTaxonomy.boardsFor(selectedRankBoard.group)
        val boardPadH=dp(if(large) 11 else 14)
        boards.forEachIndexed { idx,board ->
            val selectedBoard=board.slug==selectedRankBoard.slug
            val btn=button(board.shortLabel,selectedBoard) {
                if(selectedRankBoard.slug!=board.slug) {
                    selectedRankBoard=board
                    lastRankBoardByGroup[board.group]=board
                    paintRankingBoards()
                    activateRankingFeed(board,forceRefresh=false,wantGridFocus=false,debounceMs=80L)
                } else {
                    rankingWaterfall?.requestCardFocus(cursorFor(activeFeedKey).focusKey)
                }
            }.apply {
                isSelected=selectedBoard
                textSize=TvStyle.TEXT_META_SP; maxLines=1; minHeight=dp(TvStyle.MIN_TARGET_DP); setPadding(boardPadH,dp(7),boardPadH,dp(7))
                background=TvStyle.dialogActionBackground(this@MainActivity)
                setTextColor(TvStyle.accentFocusTextColor())
                typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
                setOnFocusChangeListener { _,focused ->
                    TvStyle.applyFocusElevation(this,focused)
                }
            }
            bRow.addView(btn,lp(-2,-2).apply { if(idx<boards.lastIndex) rightMargin=dp(8) })
            rankBoardButtons[board.slug]=btn
        }
        val activeGroupBtn=rankGroupButtons[selectedRankBoard.group]!!
        val activeBoardBtn=rankBoardButtons[selectedRankBoard.slug] ?: rankBoardButtons.values.first()
        val row1=RankGroup.entries.mapNotNull { rankGroupButtons[it] }+listOfNotNull(rankRefresh)
        row1.forEachIndexed { idx,btn ->
            btn.nextFocusUpId=nav[NavTab.RANKING.ordinal].id
            btn.nextFocusDownId=activeBoardBtn.id
            btn.nextFocusLeftId=row1.getOrNull(idx-1)?.id ?: btn.id
            btn.nextFocusRightId=row1.getOrNull(idx+1)?.id ?: btn.id
        }
        val row2=boards.mapNotNull { rankBoardButtons[it.slug] }
        row2.forEachIndexed { idx,btn ->
            btn.nextFocusUpId=activeGroupBtn.id
            btn.nextFocusLeftId=row2.getOrNull(idx-1)?.id ?: btn.id
            btn.nextFocusRightId=row2.getOrNull(idx+1)?.id ?: btn.id
        }
        paintRankingBoards()
    }
    private fun toRankingCards(items: List<Series>,rankData: ComicRanking?): List<PosterWaterfallView.CardItem> = items.map { item ->
        val pos=rankData?.positions?.get(item.id)
        val label=pos?.rank?.let { "第 $it 名" } ?: "名次暂无"
        val heat=pos?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"
        PosterWaterfallView.CardItem(
            key=item.id,
            series=item,
            badgeText=heat,
            badgeAccent=true,
            rankNumber=pos?.rank,
            rankLabel=label,
            contentDesc="$label，${item.title}，$heat",
        )
    }
    private fun showRankingTab(load: Boolean,focusNav: Boolean,focusControl: String?,forceRefresh: Boolean,returning: Boolean) {
        val pane=ensureRankingPane()
        selectionPreview=rankingPreview
        activeWaterfall=rankingWaterfall
        attachTabPane(pane)
        paintRankingGroups()
        rebuildRankingBoards()
        val key=FeedKeys.ranking(selectedRankBoard)
        val wantGrid=focusControl=="grid" || (!focusNav && focusControl==null)
        if(returning && !forceRefresh && renderedRankingKey==key && activeFeedKey==key && (rankingWaterfall?.currentItemCount() ?: 0)>0) {
            rankingWaterfall?.rebindMissingCovers()
            val curKey=cursorFor(key).focusKey
            val previewItem=rankingWaterfall?.getItemByKey(curKey)?.series ?: rankingWaterfall?.getItem(0)?.series
            rankingPreview?.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
            if(focusNav) nav[NavTab.RANKING.ordinal].requestFocus()
            else if(wantGrid) rankingWaterfall?.requestCardFocus(curKey)
            return
        }
        activateRankingFeed(selectedRankBoard,forceRefresh=forceRefresh || (load && repository.peekFeed(key)==null),wantGridFocus=wantGrid,focusNav=focusNav,debounceMs=0L)
    }
    private fun activateRankingFeed(board: RankBoard,forceRefresh: Boolean,wantGridFocus: Boolean,focusNav: Boolean=false,debounceMs: Long=0L) {
        val key=FeedKeys.ranking(board)
        activeFeedKey=key
        val wf=rankingWaterfall ?: return
        val preview=rankingPreview ?: return
        val cursor=cursorFor(key)
        val seq=cursor.nextRequest()
        cancelFeedWork()
        val cached=if(!forceRefresh) repository.peekFeed(key) else null
        if(cached!=null) {
            renderedRankingKey=key
            catalog=cached.items; hasMore=cached.hasMore; ranking=cached.ranking; loadedPages=cached.loadedPages
            val sub=cached.ranking?.updatedText?.ifBlank { "官方榜单 · ${board.title}" } ?: "官方榜单 · ${board.title}"
            rankSubtitle?.text="$sub · 已载入 ${cached.items.size} 部"
            wf.submitItems(toRankingCards(cached.items,cached.ranking),focusKey=cursor.focusKey.ifBlank { catalogFocus },scrollPos=cursor.scrollPos,requestFocus=wantGridFocus && !focusNav,emptyText="当前榜单暂无内容，请刷新重试。")
            val previewItem=wf.getItemByKey(cursor.focusKey)?.series ?: cached.items.firstOrNull()
            preview.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
            wireRankingFocusDown(wf)
            if(focusNav) nav[NavTab.RANKING.ordinal].requestFocus()
            if(cached.hasMore) repository.prefetchNextSlice(key)
            return
        }
        renderedRankingKey=""
        catalog=emptyList(); hasMore=false; ranking=null; loadedPages=1
        rankSubtitle?.text="正在读取${board.title}…"
        wf.submitItems(emptyList(),emptyText="正在加载${board.title}…")
        preview.show(null,"")
        if(focusNav) nav[NavTab.RANKING.ordinal].requestFocus()
        val runFetch=Runnable {
            if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.RANKING || activeFeedKey!=key) return@Runnable
            val scope=RequestScope(); feedWorkScope=scope
            feedWorkJob=io.submit {
                try {
                    val snap=scope.run { repository.loadWaterfallInitial(key,force=forceRefresh) }
                    main.post {
                        if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.RANKING || activeFeedKey!=key) return@post
                        renderedRankingKey=key
                        catalog=snap.items; hasMore=snap.hasMore; ranking=snap.ranking; loadedPages=snap.loadedPages
                        val sub=snap.ranking?.updatedText?.ifBlank { "官方榜单 · ${board.title}" } ?: "官方榜单 · ${board.title}"
                        rankSubtitle?.text="$sub · 已载入 ${snap.items.size} 部"
                        val keepControls=nav.any { it.hasFocus() } || rankGroupButtons.values.any { it.hasFocus() } || rankBoardButtons.values.any { it.hasFocus() }
                        wf.submitItems(toRankingCards(snap.items,snap.ranking),focusKey=cursor.focusKey.ifBlank { catalogFocus },scrollPos=cursor.scrollPos,requestFocus=wantGridFocus && !keepControls,emptyText="当前榜单暂无内容，请刷新重试。")
                        val previewItem=wf.getItemByKey(cursor.focusKey)?.series ?: snap.items.firstOrNull()
                        preview.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
                        wireRankingFocusDown(wf)
                    }
                } catch(_: Exception) {
                    main.post {
                        if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.RANKING || activeFeedKey!=key) return@post
                        renderedRankingKey=""
                        rankSubtitle?.text="${board.title}加载失败"
                        wf.submitItems(emptyList(),emptyText="榜单加载失败，请按「刷新榜单」重试。")
                    }
                }
            }
        }
        coldSwitchRunnable=runFetch
        if(forceRefresh || debounceMs<=0L) runFetch.run() else main.postDelayed(runFetch,debounceMs)
    }
    private fun wireRankingFocusDown(wf: PosterWaterfallView) {
        wf.post {
            val gridId=wf.firstFocusableId().takeIf { it!=View.NO_ID } ?: return@post
            rankBoardButtons.values.forEach { it.nextFocusDownId=gridId }
        }
    }
    private fun loadRankingMore(focusedPos: Int,total: Int) {
        val key=activeFeedKey
        if(!key.startsWith("rank:") || tab!=NavTab.RANKING || renderedRankingKey!=key) return
        val wf=rankingWaterfall ?: return
        val cursor=cursorFor(key)
        val snapNow=repository.peekFeed(key) ?: return
        if(!WaterfallCursor.shouldLoadMore(focusedPos,total,wf.columnCount(),snapNow.hasMore,cursor.loadingMore)) return
        val seq=cursor.requestSeq
        cancelMoreWork()
        cursor.loadingMore=true
        activeMoreCursor=cursor
        val scope=RequestScope(); moreWorkScope=scope
        moreWorkJob=io.submit {
            try {
                val nextSnap=scope.run { repository.loadWaterfallMore(key) }
                main.post {
                    if(moreWorkScope!==scope) return@post
                    if(activeMoreCursor===cursor) activeMoreCursor=null
                    cursor.loadingMore=false
                    if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.RANKING || activeFeedKey!=key || renderedRankingKey!=key) return@post
                    val oldCount=wf.currentItemCount()
                    catalog=nextSnap.items; hasMore=nextSnap.hasMore; ranking=nextSnap.ranking; loadedPages=nextSnap.loadedPages
                    if(nextSnap.items.size>oldCount) {
                        val added=nextSnap.items.subList(oldCount,nextSnap.items.size)
                        wf.appendItems(toRankingCards(added,nextSnap.ranking))
                    }
                    val sub=nextSnap.ranking?.updatedText?.ifBlank { "官方榜单 · ${selectedRankBoard.title}" } ?: "官方榜单 · ${selectedRankBoard.title}"
                    rankSubtitle?.text="$sub · 已载入 ${nextSnap.items.size} 部"
                }
            } catch(_: Exception) {
                main.post {
                    if(moreWorkScope!==scope) return@post
                    if(activeMoreCursor===cursor) activeMoreCursor=null
                    cursor.loadingMore=false
                }
            }
        }
    }
    private fun ensureSearchPane(): LinearLayout {
        searchPane?.let { return it }
        val large=resources.configuration.fontScale>1.2f
        val paneRoot=column()
        val searchRow=row()
        val input=EditText(this).apply {
            id=View.generateViewId(); hint="输入完整剧名，或试试题材关键词"; setText(query)
            textSize=16f; setTextColor(white); setHintTextColor(muted); isSingleLine=true; maxLines=1
            filters=arrayOf(android.text.InputFilter.LengthFilter(80)); imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(14),0,dp(14),0); background=TvStyle.inputBackground(this@MainActivity)
        }
        searchRow.addView(input,lp(0,dp(45)).apply { weight=1f; rightMargin=dp(10) })
        fun submitQuery() { val next=input.text.toString().trim(); if(next.isBlank()) { input.requestFocus(); return }; runSearch(next) }
        searchInput=input
        searchButton=addButton(searchRow,"搜索") { submitQuery() }
        lateinit var recent: TextView
        recent=addButton(searchRow,"历史") { showSearchHistory(recent) }
        lateinit var phone: TextView
        phone=addButton(searchRow,"手机输入") { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken,0); tvTools.phoneInput(phone) { runSearch(it) } }
        searchActions.clear(); searchActions.addAll(listOf(recent,phone))
        input.setOnEditorActionListener { _,_,_ -> submitQuery(); true }
        paneRoot.addView(searchRow)

        val preview=SeriesPreview(this,compact=true,metadata=!large)
        searchPreview=preview
        paneRoot.addView(preview,lp(-1,-2).apply { topMargin=dp(6); bottomMargin=dp(6) })
        val summary=text("",TvStyle.TEXT_META_SP,muted).apply { maxLines=2; setPadding(0,0,0,dp(6)); visibility=View.GONE }
        searchSummaryView=summary; searchStatus=summary
        paneRoot.addView(summary)

        val cols=if(large) 5 else 6
        val wf=PosterWaterfallView(
            context=this,
            columns=cols,
            reservedWidthDp=0,
            gapDp=14,
            verticalChromeDp=if(large) 195 else 185,
            loadCover=::loadCardCover,
            sharedPool=sharedCardPool,
            clearCover=::clearCardCover,
        ).apply {
            onTopEdgeFocus={ searchInput }
            onCardFocused={ card,idx,_ ->
                catalogFocus=card.series.id
                cursorFor(activeFeedKey).apply { focusKey=card.key; scrollPos=idx }
                preview.show(card.series,selectionStatus(card.series))
            }
            onCardClicked={ card,_ -> catalogFocus=card.series.id; openDetail(card.series,false) }
            onCardLongClicked={ card,v -> catalogFocus=card.series.id; quickActions(card.series,v) }
            onNearBottom={ focusedPos,total -> loadSearchMore(focusedPos,total) }
        }
        searchWaterfall=wf
        paneRoot.addView(wf,lp(-1,0).apply { weight=1f })
        searchPane=paneRoot
        return paneRoot
    }
    private fun searchSummaryText(): String {
        val tail=if(hasMore) "向下滑动自动加载更多" else "已全部展示"
        val notice=if(catalogNotice.isBlank()) "" else " · "+catalogNotice.replace(Regex("官网片库 · 已检索 \\d+ 部"),"搜索范围：官网公开片库")
        return "找到 $foundCount 部${library.contentType.label} · 已载入 ${catalog.size} 部 · $tail$notice"
    }
    private fun wireSearchFocus() {
        val input=searchInput ?: return
        val upId=if(inlineContentFilters()) nav[NavTab.SEARCH.ordinal].id else typeButtons[library.contentType]?.id ?: nav[NavTab.SEARCH.ordinal].id
        input.nextFocusUpId=upId
        searchButton?.nextFocusUpId=upId
        searchActions.forEach { it.nextFocusUpId=upId }
        if(inlineContentFilters()) nav.forEach { it.nextFocusDownId=input.id }
        typeButtons.values.forEach { it.nextFocusDownId=input.id }
        searchWaterfall?.post {
            val gridId=searchWaterfall?.firstFocusableId()?.takeIf { it!=View.NO_ID } ?: return@post
            input.nextFocusDownId=gridId
            searchButton?.nextFocusDownId=gridId
            searchActions.forEach { it.nextFocusDownId=gridId }
        }
    }
    private fun showSearchTab(load: Boolean,focusNav: Boolean,focusType: Boolean,returning: Boolean) {
        val pane=ensureSearchPane()
        selectionPreview=searchPreview
        activeWaterfall=searchWaterfall
        searchStatus=searchSummaryView
        attachTabPane(pane)
        val searchKey="search:${library.contentType.storedValue}:$query"
        activeFeedKey=searchKey
        (searchInput as? EditText)?.let { if(it.text.toString()!=query) it.setText(query) }
        wireSearchFocus()
        val wf=searchWaterfall ?: return
        if(returning && !load && catalog.isNotEmpty() && wf.currentItemCount()>0) {
            wf.rebindMissingCovers()
            val curKey=catalogFocus.ifBlank { cursorFor(searchKey).focusKey }
            val previewItem=wf.getItemByKey(curKey)?.series ?: wf.getItem(0)?.series
            searchPreview?.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
            if(focusNav) nav[NavTab.SEARCH.ordinal].requestFocus()
            else if(focusType) typeButtons[library.contentType]?.requestFocus()
            else wf.requestCardFocus(curKey)
            return
        }
        if(query.isBlank()) {
            searchSummaryView?.visibility=View.GONE
            searchPreview?.show(null,"")
            wf.submitItems(emptyList(),emptyText="输入关键词，用遥控器确认搜索")
            if(focusType) typeButtons[library.contentType]?.requestFocus()
            else if(focusNav) nav[NavTab.SEARCH.ordinal].requestFocus()
            else searchInput?.requestFocus()
            return
        }
        if(!load && catalog.isNotEmpty()) {
            searchSummaryView?.text=searchSummaryText(); searchSummaryView?.visibility=View.VISIBLE
            wf.submitItems(toCategoryCards(catalog),focusKey=catalogFocus,requestFocus=!focusNav && !focusType)
            wf.getItemByKey(catalogFocus)?.series?.let { searchPreview?.show(it,selectionStatus(it)) }
            wireSearchFocus()
            if(focusType) typeButtons[library.contentType]?.requestFocus()
            else if(focusNav) nav[NavTab.SEARCH.ordinal].requestFocus()
            return
        }
        loadSearchInitial(query,library.contentType,focusNav,focusType)
    }
    private fun loadSearchInitial(reqQuery: String,reqType: ContentType,focusNav: Boolean,focusType: Boolean) {
        val searchKey="search:${reqType.storedValue}:$reqQuery"
        val wf=searchWaterfall ?: return
        val cursor=cursorFor(searchKey); val seq=cursor.nextRequest()
        cancelFeedWork()
        searchSeenIds.clear(); searchNextPage=1; searchLoadingMore=false
        searchSummaryView?.text="正在查找“$reqQuery”…"; searchSummaryView?.visibility=View.VISIBLE
        wf.submitItems(emptyList(),emptyText="正在查找“$reqQuery”…")
        if(focusType) typeButtons[reqType]?.requestFocus()
        else if(focusNav) nav[NavTab.SEARCH.ordinal].requestFocus()
        val scope=RequestScope(); feedWorkScope=scope
        feedWorkJob=io.submit {
            try {
                val result=scope.run { searchCatalog.page(reqQuery,1,reqType) }
                main.post {
                    if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.SEARCH || query!=reqQuery || library.contentType!=reqType) return@post
                    val added=WaterfallCursor.appendUnique(searchSeenIds,result.items)
                    catalog=added; hasMore=result.hasMore; ranking=null; loadedPages=1; searchNextPage=2
                    catalogNotice=result.notice; foundCount=result.foundCount
                    committedSearchState=CatalogState(1,catalog,hasMore,null,1,catalogNotice,foundCount)
                    searchSummaryView?.text=searchSummaryText(); searchSummaryView?.visibility=View.VISIBLE
                    val keepTop=nav.any { it.hasFocus() } || typeButtons.values.any { it.hasFocus() }
                    wf.submitItems(toCategoryCards(catalog),focusKey=catalogFocus,requestFocus=!keepTop && !focusNav && !focusType,emptyText="没有找到相关${reqType.label}，换个关键词试试")
                    catalog.firstOrNull()?.let { searchPreview?.show(it,selectionStatus(it)) } ?: searchPreview?.show(null,"")
                    wireSearchFocus()
                }
            } catch(_: Exception) {
                main.post {
                    if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.SEARCH) return@post
                    searchSummaryView?.text="搜索暂时失败，请确认重试"; searchSummaryView?.visibility=View.VISIBLE
                    wf.submitItems(emptyList(),emptyText="搜索暂时无法加载，请检查网络后重试。")
                }
            }
        }
    }
    private fun loadSearchMore(focusedPos: Int,total: Int) {
        if(tab!=NavTab.SEARCH || query.isBlank() || !hasMore || searchLoadingMore) return
        val wf=searchWaterfall ?: return
        if(!WaterfallCursor.shouldLoadMore(focusedPos,total,wf.columnCount(),hasMore,searchLoadingMore)) return
        val reqQuery=query; val reqType=library.contentType; val reqPage=searchNextPage
        val searchKey="search:${reqType.storedValue}:$reqQuery"
        val cursor=cursorFor(searchKey); val seq=cursor.requestSeq
        cancelMoreWork()
        searchLoadingMore=true
        val scope=RequestScope(); moreWorkScope=scope
        moreWorkJob=io.submit {
            try {
                val result=scope.run { searchCatalog.page(reqQuery,reqPage,reqType) }
                main.post {
                    if(moreWorkScope!==scope) return@post
                    searchLoadingMore=false
                    if(isDestroyed || !cursor.isCurrent(seq) || screen!="catalog" || tab!=NavTab.SEARCH || query!=reqQuery || library.contentType!=reqType) return@post
                    val added=WaterfallCursor.appendUnique(searchSeenIds,result.items)
                    searchNextPage=reqPage+1
                    hasMore=result.hasMore && added.isNotEmpty()
                    foundCount=maxOf(foundCount,result.foundCount)
                    if(added.isNotEmpty()) {
                        catalog=catalog+added
                        wf.appendItems(toCategoryCards(added))
                    }
                    committedSearchState=CatalogState(reqPage,catalog,hasMore,null,reqPage,catalogNotice,foundCount)
                    searchSummaryView?.text=searchSummaryText()
                }
            } catch(e: Exception) {
                main.post {
                    if(moreWorkScope!==scope) return@post
                    searchLoadingMore=false
                    if(e is SearchSessionExpiredException) {
                        hasMore=false
                        committedSearchState=CatalogState(loadedPages,catalog,false,null,loadedPages,catalogNotice,foundCount)
                        searchSummaryView?.text=searchSummaryText()+" · 会话已过期，请重新搜索"
                    }
                }
            }
        }
    }
    private fun toFavoriteCards(items: List<Series>): List<PosterWaterfallView.CardItem> = items.map { item ->
        PosterWaterfallView.CardItem(
            key=item.id,
            series=item,
            badgeText=favoriteBadgeText(item.id),
            badgeAccent=true,
            contentDesc=item.title,
        )
    }
    private fun toHistoryCards(items: List<Series>): List<PosterWaterfallView.CardItem> = items.map { item ->
        val progress=library.progress(item.id)
        val badge=if(progress!=null) {
            if(library.watched(item.id)) "整剧已看完" else "第 ${progress.episodeIndex+1} 集 · ${formatTime(progress.position)}"
        } else item.badge
        val pct=if(progress!=null && progress.duration>0 && !library.watched(item.id)) (progress.position*100/progress.duration).toInt().coerceIn(0,100) else null
        PosterWaterfallView.CardItem(
            key=item.id,
            series=item,
            badgeText=badge,
            progress=pct,
            contentDesc=item.title,
            resume=true,
        )
    }
    private fun showFavoritesTab(focusNav: Boolean,returning: Boolean) {
        val large=resources.configuration.fontScale>1.2f
        val pane=favoritesPane ?: run {
            val rootCol=column()
            val hRow=row().apply { setPadding(0,dp(10),0,dp(6)) }
            favoritesHeaderRow=hRow; rootCol.addView(hRow)
            val statusTxt=text("",TvStyle.TEXT_META_SP,muted).apply { setPadding(0,0,0,dp(6)) }
            favoriteStatus=statusTxt; rootCol.addView(statusTxt)
            val preview=SeriesPreview(this,compact=false,metadata=true,onLoadCover=::loadCover,getCachedThumb={ url -> artwork.getCachedAnySize(url) },onClearCover=::clearPreviewCover)
            favoritesPreview=preview; rootCol.addView(preview,lp(-1,-2).apply { bottomMargin=dp(8) })
            val wf=PosterWaterfallView(
                context=this,
                columns=if(large) 5 else 6,
                reservedWidthDp=0,
                gapDp=14,
                verticalChromeDp=if(large) 230 else 220,
                loadCover=::loadCardCover,
                sharedPool=sharedCardPool,
                clearCover=::clearCardCover,
            ).apply {
                onTopEdgeFocus={ favoriteFolderButton ?: tabAccountButton ?: favoriteCheck ?: nav[NavTab.FAVORITES.ordinal] }
                onCardFocused={ card,idx,_ ->
                    catalogFocus=card.series.id
                    cursorFor("local:favorites").apply { focusKey=card.key; scrollPos=idx }
                    preview.show(card.series,selectionStatus(card.series))
                }
                onCardClicked={ card,_ -> catalogFocus=card.series.id; openDetail(card.series,false) }
                onCardLongClicked={ card,v -> catalogFocus=card.series.id; quickActions(card.series,v) }
            }
            favoritesWaterfall=wf; rootCol.addView(wf,lp(-1,0).apply { weight=1f })
            favoritesPane=rootCol; rootCol
        }
        selectionPreview=favoritesPreview; activeWaterfall=favoritesWaterfall; activeFeedKey="local:favorites"
        attachTabPane(pane)
        val status=account.status()
        val hRow=favoritesHeaderRow!!
        hRow.removeAllViews(); favoriteFolderButton=null
        hRow.addView(text("我的收藏",25f).apply { setTypeface(null,Typeface.BOLD) },lp(0,-2).apply { weight=1f })
        if(status.signedIn && status.folders.isNotEmpty()) {
            val filterLabel=when(favoriteFolderFilter) {
                null -> "全部"
                CloudFavoritesState.UNFILED_FOLDER -> "未分类"
                else -> favoriteFolderFilter!!
            }
            favoriteFolderButton=addButton(hRow,"收藏夹：$filterLabel") {
                val labels=mutableListOf("全部")
                val values=mutableListOf<String?>(null)
                if(status.hasUnfiledFavorites) { labels+="未分类"; values+=CloudFavoritesState.UNFILED_FOLDER }
                status.folders.forEach { folder -> labels+=folder; values+=folder }
                tvTools.choose("筛选官方收藏夹",labels,favoriteFolderButton,{ index ->
                    favoriteFolderFilter=values[index]
                    catalogFocus=""; showCatalog()
                })
            }.apply { nextFocusUpId=nav[NavTab.FAVORITES.ordinal].id }
        }
        tabAccountButton=addButton(hRow,if(status.signedIn) "红果账号 · ${status.name}" else "扫码登录同步") {
            tvTools.account(account,tabAccountButton)
        }.apply { nextFocusUpId=nav[NavTab.FAVORITES.ordinal].id }
        favoriteCheck=addButton(hRow,if(favoriteMonitor.running) "正在检查…" else "检查更新") { favoriteMonitor.check(force=true) }.apply { nextFocusUpId=nav[NavTab.FAVORITES.ordinal].id }
        val headingButtons=listOfNotNull(favoriteFolderButton,tabAccountButton,favoriteCheck)
        headingButtons.firstOrNull()?.let { first -> nav.forEach { it.nextFocusDownId=first.id } }
        favoriteStatus?.text=favoriteStatusText()
        catalog=localItems(); hasMore=false; ranking=null
        val wf=favoritesWaterfall!!
        wf.submitItems(toFavoriteCards(catalog),focusKey=catalogFocus,requestFocus=!focusNav && catalog.isNotEmpty(),emptyText="在剧集详情中选择收藏，喜欢的剧就会出现在这里")
        if(returning) wf.rebindMissingCovers()
        val previewItem=wf.getItemByKey(catalogFocus)?.series ?: catalog.firstOrNull()
        favoritesPreview?.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
        wf.post {
            val gridId=wf.firstFocusableId().takeIf { it!=View.NO_ID } ?: return@post
            headingButtons.forEach { it.nextFocusDownId=gridId }
        }
        if(focusNav || catalog.isEmpty()) nav[NavTab.FAVORITES.ordinal].requestFocus()
    }
    private fun showHistoryTab(focusNav: Boolean,returning: Boolean) {
        val large=resources.configuration.fontScale>1.2f
        val pane=historyPane ?: run {
            val rootCol=column()
            val hRow=row().apply { setPadding(0,dp(10),0,dp(6)) }
            historyHeaderRow=hRow; rootCol.addView(hRow)
            val hintTxt=text("",TvStyle.TEXT_META_SP,muted).apply { setPadding(0,0,0,dp(6)) }
            historyAccountHint=hintTxt; rootCol.addView(hintTxt)
            val preview=SeriesPreview(this,compact=false,metadata=true,onLoadCover=::loadCover,getCachedThumb={ url -> artwork.getCachedAnySize(url) },onClearCover=::clearPreviewCover)
            historyPreview=preview; rootCol.addView(preview,lp(-1,-2).apply { bottomMargin=dp(8) })
            val wf=PosterWaterfallView(
                context=this,
                columns=if(large) 5 else 6,
                reservedWidthDp=0,
                gapDp=14,
                verticalChromeDp=if(large) 230 else 220,
                loadCover=::loadCardCover,
                sharedPool=sharedCardPool,
                clearCover=::clearCardCover,
            ).apply {
                onTopEdgeFocus={ tabAccountButton ?: historyManage ?: nav[NavTab.HISTORY.ordinal] }
                onCardFocused={ card,idx,_ ->
                    catalogFocus=card.series.id
                    cursorFor("local:history").apply { focusKey=card.key; scrollPos=idx }
                    preview.show(card.series,selectionStatus(card.series))
                }
                onCardClicked={ card,_ -> catalogFocus=card.series.id; openDetail(card.series,true) }
                onCardLongClicked={ card,v -> catalogFocus=card.series.id; quickActions(card.series,v) }
            }
            historyWaterfall=wf; rootCol.addView(wf,lp(-1,0).apply { weight=1f })
            historyPane=rootCol; rootCol
        }
        selectionPreview=historyPreview; activeWaterfall=historyWaterfall; activeFeedKey="local:history"
        attachTabPane(pane)
        val status=account.status()
        val hRow=historyHeaderRow!!
        hRow.removeAllViews(); historyManage=null
        hRow.addView(text("接着上次看",25f).apply { setTypeface(null,Typeface.BOLD) },lp(0,-2).apply { weight=1f })
        tabAccountButton=addButton(hRow,if(status.signedIn) "红果账号 · ${status.name}" else "扫码登录同步") {
            tvTools.account(account,tabAccountButton)
        }.apply { nextFocusUpId=nav[NavTab.HISTORY.ordinal].id }
        if(library.history().isNotEmpty()) {
            historyManage=addButton(hRow,"管理记录") {
                val rows=library.history()
                tvTools.choose("选择要管理的观看记录",rows.map { it.series.title },historyManage,{ index -> manageHistory(rows[index].series,historyManage) },"清空记录") {
                    tvTools.confirm("清空观看记录","将删除本机所有观看进度，收藏会保留。",historyManage) { library.clearHistory(); catalogFocus=""; showCatalog() }
                }
            }.apply { nextFocusUpId=nav[NavTab.HISTORY.ordinal].id }
        }
        val headingButtons=listOfNotNull(tabAccountButton,historyManage)
        headingButtons.firstOrNull()?.let { first -> nav.forEach { it.nextFocusDownId=first.id } }
        historyAccountHint?.text=if(status.signedIn) "云端已登录：${status.name} · ${status.message}" else "本机记录 · 点击右上角「扫码登录同步」同步红果观看历史"
        catalog=localItems(); hasMore=false; ranking=null
        val wf=historyWaterfall!!
        wf.submitItems(toHistoryCards(catalog),focusKey=catalogFocus,requestFocus=!focusNav && catalog.isNotEmpty(),emptyText="播放过的剧集会自动保存在这里")
        if(returning) wf.rebindMissingCovers()
        val previewItem=wf.getItemByKey(catalogFocus)?.series ?: catalog.firstOrNull()
        historyPreview?.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
        wf.post {
            val gridId=wf.firstFocusableId().takeIf { it!=View.NO_ID } ?: return@post
            headingButtons.forEach { it.nextFocusDownId=gridId }
        }
        if(focusNav || catalog.isEmpty()) nav[NavTab.HISTORY.ordinal].requestFocus()
    }
    private fun showCollectionTab(focusNav: Boolean,returning: Boolean) {
        val large=resources.configuration.fontScale>1.2f
        val pane=collectionPane ?: run {
            val rootCol=column()
            val heading=row()
            collectionBack=addButton(heading,"‹ 返回首页") { leaveCollection(); showCatalog() }
            val titleTxt=text("片库",22f)
            collectionTitleView=titleTxt; heading.addView(titleTxt)
            rootCol.addView(heading)
            val preview=SeriesPreview(this,compact=false,metadata=true,onLoadCover=::loadCover,getCachedThumb={ url -> artwork.getCachedAnySize(url) },onClearCover=::clearPreviewCover)
            collectionPreview=preview; rootCol.addView(preview,lp(-1,-2).apply { topMargin=dp(6); bottomMargin=dp(8) })
            val wf=PosterWaterfallView(
                context=this,
                columns=if(large) 5 else 6,
                reservedWidthDp=0,
                gapDp=14,
                verticalChromeDp=if(large) 225 else 215,
                loadCover=::loadCardCover,
                sharedPool=sharedCardPool,
                clearCover=::clearCardCover,
            ).apply {
                onTopEdgeFocus={ collectionBack ?: nav[tab.ordinal] }
                onCardFocused={ card,_ ,_ -> catalogFocus=card.series.id; preview.show(card.series,selectionStatus(card.series)) }
                onCardClicked={ card,_ -> catalogFocus=card.series.id; openDetail(card.series,collection=="resume" || collection=="updates") }
                onCardLongClicked={ card,v -> catalogFocus=card.series.id; quickActions(card.series,v) }
            }
            collectionWaterfall=wf; rootCol.addView(wf,lp(-1,0).apply { weight=1f })
            collectionPane=rootCol; rootCol
        }
        selectionPreview=collectionPreview; activeWaterfall=collectionWaterfall; activeFeedKey="collection:${collection.orEmpty()}"
        attachTabPane(pane)
        collectionTitleView?.text=when(collection) {
            "later" -> "稍后看"; "updates" -> "收藏有更新"; "hot" -> "全部热门"; "resume" -> "接着看"
            else -> DiscoveryShelves.from(collectionReturn?.items.orEmpty()).firstOrNull { "topic:${it.key}"==collection }?.title ?: "片库"
        }
        collectionBack?.nextFocusUpId=typeButtons[library.contentType]?.id ?: nav[tab.ordinal].id
        typeButtons.values.forEach { it.nextFocusDownId=collectionBack!!.id }
        catalog=localItems(); hasMore=false; ranking=null
        val wf=collectionWaterfall!!
        val cards=if(collection=="resume") toHistoryCards(catalog) else toCategoryCards(catalog)
        wf.submitItems(cards,focusKey=catalogFocus,requestFocus=!focusNav && catalog.isNotEmpty(),emptyText="这里还没有剧集")
        if(returning) wf.rebindMissingCovers()
        val previewItem=wf.getItemByKey(catalogFocus)?.series ?: catalog.firstOrNull { it.id==catalogFocus } ?: catalog.firstOrNull()
        collectionPreview?.show(previewItem,previewItem?.let(::selectionStatus).orEmpty())
        wf.post {
            val gridId=wf.firstFocusableId().takeIf { it!=View.NO_ID } ?: return@post
            collectionBack?.nextFocusDownId=gridId
        }
        if(focusNav) nav[tab.ordinal].requestFocus()
        else if(catalog.isEmpty()) collectionBack?.requestFocus()
    }
    private fun selectionStatus(series: Series): String {
        val sb=StringBuilder(64)
        fun appendPart(part: String) {
            if(part.isEmpty()) return
            if(sb.isNotEmpty()) sb.append(" · ")
            sb.append(part)
        }
        if(library.favorite(series.id)) {
            val folder=account.favoriteFolder(series.id)
            appendPart(if(folder.isNotEmpty()) "已收藏 · $folder" else "已收藏")
        }
        if(library.queued(series.id)) appendPart("稍后看")
        if(library.watched(series.id)) {
            appendPart("整剧已看完")
        } else {
            library.progress(series.id)?.let {
                if(sb.isNotEmpty()) sb.append(" · ")
                sb.append("上次第 ").append(it.episodeIndex+1).append(" 集 · ").append(formatTime(it.position))
            }
        }
        return sb.toString()
    }
    private fun favoriteBadgeText(id: String): String {
        val folder=account.favoriteFolder(id)
        val update=library.favoriteLabel(id)
        return if(folder.isNotEmpty()) "$folder · $update" else update
    }
    private fun favoriteStatusText(): String {
        val status=account.status()
        val accountHint=if(status.signedIn) "云端已登录：${status.name} · ${status.message}" else "未登录 · 点击右上角「扫码登录同步」同步红果收藏与进度"
        return "${favoriteMonitor.status} · $accountHint"
    }
    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent=library.history().filterNot { library.watched(it.series.id) }
        val updates=library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0)>0 }
        val later=library.later(); val hidden=library.hidden(); val hot=catalog.filterNot { it.id in hidden }
        val personal=listOf(
            HomeScreen.Shelf("resume","接着看",recent.map { p -> HomeScreen.Entry(p.series,
                "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",true,
                if(p.duration>0) (p.position*100/p.duration).toInt().coerceIn(0,100) else null) },
                null),
            HomeScreen.Shelf("updates","收藏有更新",updates.map { HomeScreen.Entry(it,library.favoriteLabel(it.id),true) },
                null),
            HomeScreen.Shelf("later","稍后看",later.map { HomeScreen.Entry(it,"稍后看 · 长按管理") },
                null))
        val catLib=CategoryLibrary.fromContentType(library.contentType)
        return listOf(HomeScreen.Shelf("hot","热门发现",hot.map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) }))+personal+DiscoveryShelves.channels(hot).filterNot { it.key=="hot" }.map { shelf ->
            val hydrated=DiscoveryShelves.categorySlugFor(shelf.key)?.let { slug ->
                repository.peekFeed(FeedKeys.category(catLib,slug))?.items?.filterNot { it.id in hidden }
            }
            val merged=if(hydrated!=null) WaterfallCursor.mergeUnique(shelf.items,hydrated) else shelf.items
            HomeScreen.Shelf(shelf.key,shelf.title,
                merged.map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) },
                null)
        }
    }
    private fun refreshLibraryCards(changedId: String,removed: Boolean=false) {
        if(screen!="catalog") return
        val home=homeScreen
        if(tab==NavTab.HOME && collection==null && home!=null) {
            home.updateShelves(homeShelves(),requestFocus=true); home.refreshSelection(); return
        }
        if(removed && (localCatalog() || tab==NavTab.HOME)) {
            val idx=catalog.indexOfFirst { it.id==changedId }.coerceAtLeast(0)
            catalog=if(localCatalog()) localItems() else catalog.filterNot { it.id in library.hidden() }
            catalogFocus=catalog.getOrNull(idx.coerceAtMost((catalog.size-1).coerceAtLeast(0)))?.id.orEmpty()
            showCatalog()
        } else {
            catalog.firstOrNull { it.id==changedId }?.let { selectionPreview?.show(it,selectionStatus(it)) }
            favoritesWaterfall?.updateItemBadge(changedId,favoriteBadgeText(changedId),badgeAccent=true)
        }
    }
    private fun quickActions(series: Series,anchor: View) {
        val labels=mutableListOf(if(library.progress(series.id)!=null) "继续观看" else "直接播放",
            if(library.favorite(series.id)) "取消收藏" else "收藏这部剧",
            if(library.queued(series.id)) "移出稍后看" else "加入稍后看","查看剧集详情")
        if(tab==NavTab.HOME) labels+="不在热门推荐中显示"
        if(tab==NavTab.HISTORY) labels+="管理观看记录"
        tvTools.choose(series.title,labels,anchor,{ choice ->
            when(choice) {
                0 -> openDetail(series,true)
                1 -> { val added=library.toggle(series); Toast.makeText(this,if(added) "已收藏" else "已取消收藏",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && (tab==NavTab.FAVORITES || collection=="updates")); if(added) favoriteMonitor.check() }
                2 -> { val added=library.toggleLater(series); Toast.makeText(this,if(added) "已加入稍后看" else "已移出稍后看",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && collection=="later") }
                3 -> openDetail(series)
                4 -> if(tab==NavTab.HISTORY) manageHistory(series,anchor) else { library.hide(series.id); Toast.makeText(this,"已隐藏热门推荐，可在设置中恢复",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,true) }
            }
        })
    }
    private fun refreshFavoriteLabels() {
        if(screen!="catalog" || !library.isLoaded) return
        favoritesWaterfall?.let { wf ->
            for(i in 0 until wf.currentItemCount()) {
                val item=wf.getItem(i) ?: continue
                wf.updateItemBadge(item.key,favoriteBadgeText(item.series.id),badgeAccent=true)
            }
        }
        favoriteStatus?.text=favoriteStatusText()
        favoriteCheck?.text=if(favoriteMonitor.running) "正在检查…" else "检查更新"
        val home=homeScreen
        if(screen=="catalog" && tab==NavTab.HOME && collection==null && home!=null && library.updatedFavorites()!=homeUpdateCount) {
            // A stable resume key can be restored without moving the user's selection.
            if(!tvTools.showing && !updater.showing && currentFocus?.tag?.toString()?.startsWith("resume:")==true) {
                homeUpdateCount=library.updatedFavorites(); home.updateShelves(homeShelves())
            } else {
                home.refresh.text="收藏更新 ${library.updatedFavorites()} 部 · 按确认查看"
                home.refresh.setOnClickListener { showCatalog() }
            }
        }
    }
    private fun playbackCacheLabel(stats: PlaybackCache.Stats?): String {
        val used=stats?.let { if(it.bytes==0L) "0" else if(it.bytes<1024*1024) "<1" else (it.bytes/(1024*1024)).toString() } ?: "计算中…"
        return "播放缓存  ·  ${used} / ${library.playbackCacheMb} MB"
    }
    private fun refreshPlaybackCacheButton(button: TextView,action: (()->Unit)?=null,toast: String?=null) {
        val ticket=generation; val serial=++cacheUiSerial
        button.text=playbackCacheLabel(null)
        io.execute {
            runCatching { action?.invoke() }
            val stats=runCatching { playbackCache.stats() }.getOrNull()
            main.post {
                if(isDestroyed) return@post
                if(serial==cacheUiSerial && generation==ticket && screen=="catalog" && tab==NavTab.SETTINGS && button.isAttachedToWindow) {
                    button.text=playbackCacheLabel(stats)
                }
                if(toast!=null && foreground) Toast.makeText(this,toast,Toast.LENGTH_SHORT).show()
            }
        }
    }
    private fun showPlaybackCachePicker(anchor: TextView) {
        val options=PlaybackCacheSize.options
        val summary=anchor.text.toString().substringAfter("·").trim()
        tvTools.choose("播放缓存大小 · 已用 $summary",options.map { "${it} MB" },anchor,{ index ->
            val target=options[index]
            library.playbackCacheMb=target
            val targetBytes=target*1024L*1024L
            refreshPlaybackCacheButton(
                anchor,
                action={ playbackCache.setMaxBytes(targetBytes) },
                toast="播放缓存上限已设为 ${target} MB",
            )
        },"清空缓存") {
            tvTools.confirm("清空播放缓存","删除已缓存的视频片段？不会影响收藏、观看进度和搜索记录。",anchor) {
                cancelCachePrefetch()
                refreshPlaybackCacheButton(
                    anchor,
                    action={ playbackCache.clear() },
                    toast="播放缓存已清空",
                )
            }
        }
    }
    private fun settings(parent: LinearLayout) {
        parent.addView(text("按你的习惯播放",25f).apply { typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL); setPadding(0,dp(15),0,dp(7)) })
        parent.addView(text("偏好自动保存，下一部剧继续使用。",TvStyle.TEXT_META_SP,muted).apply { setPadding(0,0,0,dp(18)) })
        val groups=row().apply { gravity=Gravity.TOP }
        val playback=column(); val device=column()
        listOf(playback,device).forEachIndexed { i,group ->
            group.setPadding(dp(16),dp(16),dp(16),dp(16)); group.background=rounded(surface)
            groups.addView(group,lp(0,-2).apply { weight=1f; if(i==0) rightMargin=dp(16) })
        }
        parent.addView(groups)
        fun heading(group: LinearLayout,title: String,subtitle: String) {
            group.addView(text(title,18f).apply { setTypeface(null,Typeface.BOLD) })
            group.addView(text(subtitle,TvStyle.TEXT_META_SP,muted).apply { setPadding(0,dp(5),0,dp(15)) })
        }
        fun setting(group: LinearLayout,label: String,action: ()->Unit): TextView {
            val view=button(label,onClick=action).apply {
                gravity=Gravity.CENTER_VERTICAL; setPadding(dp(13),dp(11),dp(13),dp(11))
                background=TvStyle.interactiveBackground(this@MainActivity,normalFill=bg,selectedFill=TvStyle.selected,focusedFill=TvStyle.raised)
                setOnFocusChangeListener { _,focused -> TvStyle.applyFocusElevation(this,focused) }
            }
            group.addView(view,lp(-1,-2).apply { bottomMargin=dp(8) })
            return view
        }
        heading(playback,"播放偏好","所有剧集共用，播放中也可调整")
        heading(device,"片单与设备","保管记录，保持应用更新")
        lateinit var qualityButton: TextView
        qualityButton=setting(playback,"默认清晰度  ·  ${library.maxQuality}P") { showQualityPicker(qualityButton,false) }
        lateinit var defaultSpeed: TextView
        defaultSpeed=setting(playback,"默认倍速  ·  ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(defaultSpeed,false) }
        lateinit var frame: TextView
        frame=setting(playback,"画面模式  ·  ${library.frameMode.label}") { showFramePicker(frame,false) }
        lateinit var autoNextButton: TextView
        autoNextButton=setting(playback,"自动连播  ·  ${if(library.autoNext) "开启" else "关闭"}") {
            library.autoNext=!library.autoNext
            autoNextButton.text="自动连播  ·  ${if(library.autoNext) "开启" else "关闭"}"
            syncQueuedNextWithPolicy()
        }
        lateinit var decoderSetting: TextView
        decoderSetting=setting(playback,"解码模式  ·  ${library.decoderMode.label}") { showDecoderModePicker(decoderSetting,false) }
        lateinit var enhanceSetting: TextView
        enhanceSetting=setting(playback,"画质增强  ·  ${effectiveEnhanceMode().label}") { showEnhancePicker(enhanceSetting,false) }
        lateinit var danmakuSetting: TextView
        danmakuSetting=setting(playback,"弹幕设置  ·  ${if(danmaku.enabled) "已开启" else "已关闭"}") {
            danmaku.showSettings(danmakuSetting,inPlayer=false) {
                danmakuSetting.text="弹幕设置  ·  ${if(danmaku.enabled) "已开启" else "已关闭"}"
            }
        }
        lateinit var playbackCacheButton: TextView
        playbackCacheButton=setting(device,playbackCacheLabel(null)) { showPlaybackCachePicker(playbackCacheButton) }
        refreshPlaybackCacheButton(playbackCacheButton)
        lateinit var accountSetting: TextView
        accountSetting=setting(device,accountLabel()) { tvTools.account(account,accountSetting) }
        accountButton=accountSetting
        lateinit var backup: TextView
        backup=setting(device,"手机备份与恢复") {
            runCatching { LibraryBackup.encode(library.snapshot()) }.onSuccess { encoded ->
                tvTools.libraryTransfer(encoded,backup) { data,restoreSettings ->
                    favoriteMonitor.stop(); library.restore(data,restoreSettings); applyPlaybackCacheLimit()
                    tabState.clear(); tabFocus.clear(); catalogFocus=""; page=1
                    showCatalog(); favoriteMonitor.check()
                    Toast.makeText(this,"记录已合并恢复",Toast.LENGTH_LONG).show()
                }
            }.onFailure { tvTools.info("无法生成备份","本机记录暂时无法导出，请重试。",backup) }
        }
        lateinit var hidden: TextView
        hidden=setting(device,"恢复隐藏推荐  ·  ${library.hidden().size} 部") {
            library.unhideAll(); hidden.text="恢复隐藏推荐  ·  0 部"; Toast.makeText(this,"热门推荐已恢复",Toast.LENGTH_SHORT).show()
        }
        lateinit var updates: TextView
        updates=setting(device,"版本与更新  ·  ${BuildConfig.VERSION_NAME}") { updater.show(updates) }
        lateinit var license: TextView
        license=setting(device,"开源许可") {
            val d=AlertDialog.Builder(this).setTitle("开源许可").setMessage("本原生版以 GPL-3.0 发布。\nAndroidX Media3 (ExoPlayer / Effect / UI) / OkHttp / Kotlin / ZXing：Apache-2.0\nAMD FidelityFX CAS & FSR 1.0 / Anime4K / Bouncy Castle：MIT\nQualcomm Snapdragon GSR 1：BSD-3-Clause\n完整源码和第三方声明见仓库 LICENSE 与 NOTICE.md。").setPositiveButton("关闭",null).create()
            showTrackedModal(d,license)
        }
        val left=listOf(qualityButton,defaultSpeed,frame,autoNextButton,decoderSetting,enhanceSetting,danmakuSetting); val right=listOf(playbackCacheButton,accountSetting,backup,hidden,updates,license)
        listOf(left,right).forEach { items -> items.forEachIndexed { index,view ->
            view.nextFocusUpId=items.getOrNull(index-1)?.id ?: nav[tab.ordinal].id
            view.nextFocusDownId=items.getOrNull(index+1)?.id ?: view.id
        } }
        left.forEachIndexed { i,v -> v.nextFocusLeftId=v.id; v.nextFocusRightId=right.getOrNull(i)?.id ?: v.id }
        right.forEachIndexed { i,v -> v.nextFocusLeftId=left.getOrNull(i)?.id ?: v.id; v.nextFocusRightId=v.id }
        nav.forEach { it.nextFocusDownId=qualityButton.id }
        parent.addView(text("红果客厅影院  /  ${BuildConfig.VERSION_NAME}    ·    登录红果账号可同步收藏与观看历史",TvStyle.TEXT_META_SP,muted).apply { setPadding(dp(2),dp(18),0,dp(10)) })
        nav[tab.ordinal].requestFocus()
    }
    private fun runSearch(value: String,type: ContentType=library.contentType) {
        val clean=value.trim(); if(clean.isEmpty() || clean.length>80) return
        (searchInput as? EditText)?.let { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken,0) }
        if(library.contentType!=type) { library.contentType=type; for(targetTab in listOf(NavTab.HOME,NavTab.SEARCH)) { tabState.remove(targetTab); tabFocus.remove(targetTab) } }
        library.rememberSearch(clean,type); query=clean; tab=NavTab.SEARCH; page=1; catalog=emptyList(); catalogFocus=""
        searchSeenIds.clear(); searchNextPage=1; searchLoadingMore=false
        searchCatalog=newSearchCatalog(); committedSearchState=null; tabState.remove(NavTab.SEARCH); tabFocus.remove(NavTab.SEARCH); showCatalog(true)
    }
    private fun showSearchHistory(anchor: View) {
        val history=library.searches()
        if(history.isEmpty()) { tvTools.info("搜索历史","搜索过的剧名会保存在这里，最多保留 20 条。",anchor); return }
        tvTools.choose("搜索历史",history.map { "${it.type.label} · ${it.query}" },anchor,{ index -> runSearch(history[index].query,history[index].type) },"清空历史") {
            tvTools.confirm("清空搜索历史","清除本机保存的搜索词？",anchor) { library.clearSearches() }
        }
    }
    private fun manageHistory(series: Series,anchor: View?) {
        tvTools.choose(series.title,listOf("继续观看",if(library.watched(series.id)) "恢复未看状态" else "标记整剧已看","删除这条记录"),anchor,{ index ->
            when(index) {
                0 -> openDetail(series,true)
                1 -> { library.setWatched(series.id,!library.watched(series.id)); catalogFocus=series.id; showCatalog() }
                2 -> tvTools.confirm("删除观看记录","删除《${series.title}》的本机观看进度？收藏会保留。",anchor) { library.removeHistory(series.id); showCatalog() }
            }
        })
    }
    private fun cancelRelatedLoad(sync: Boolean=false) {
        if(sync) relatedScope?.cancel() else relatedScope?.cancelAsync(io)
        relatedScope=null
        relatedTask?.cancel(true); relatedTask=null
        if(sync) nextSeasonWarmScope?.cancel() else nextSeasonWarmScope?.cancelAsync(io)
        nextSeasonWarmScope=null
        nextSeasonWarmTask?.cancel(true); nextSeasonWarmTask=null
        nextSeasonWarmId=""
    }
    private fun prewarmNextSeasonDetail(forSeriesId: String, nextSeries: Series) {
        if(nextSeasonDetail?.series?.id==nextSeries.id || nextSeasonWarmId==nextSeries.id) return
        nextSeasonWarmScope?.cancelAsync(io)
        nextSeasonWarmTask?.cancel(true)
        val owned=RequestScope()
        nextSeasonWarmScope=owned
        nextSeasonWarmId=nextSeries.id
        nextSeasonWarmTask=io.submit {
            val det=runCatching { owned.run { repository.detail(nextSeries) } }.getOrNull()
            main.post {
                if(nextSeasonWarmId==nextSeries.id) nextSeasonWarmId=""
                if(det!=null && detail?.series?.id==forSeriesId) {
                    nextSeasonDetail=det
                }
            }
        }
    }
    private fun trackedEpisodesFor(
        seriesId: String,
        singleSeasonCount: Int,
        explicitCollection: SeasonCollection? = null,
        authoritativeStandalone: Boolean = false,
    ): Int {
        val col = if (authoritativeStandalone) null else {
            explicitCollection?.takeIf { it.containsSeries(seriesId) }
                ?: currentCollection?.takeIf { it.containsSeries(seriesId) }
                ?: library.seasonCollection(seriesId)
        }
        return trackedCollectionEpisodes(
            seriesId = seriesId,
            singleSeasonCount = singleSeasonCount,
            collection = col,
            existingTrackedTotal = library.favoriteUpdate(seriesId)?.total ?: 0,
            authoritativeStandalone = authoritativeStandalone,
        )
    }
    private fun seasonEntryTarget(result: Detail, autoAdvance: Boolean): ResumeTarget {
        if (autoAdvance) return ResumeTarget(0, 0L)
        val progress = library.progress(result.series.id) ?: return ResumeTarget(0, 0L)
        if (progress.completed && progress.episodeIndex >= result.episodes.lastIndex) return ResumeTarget(0, 0L)
        return ResumePlayback.target(result.episodes, progress.episodeId, progress.position, progress.completed, progress.episodeIndex)
    }
    private fun switchSeasonInPlayer(nextSeries: Series, autoAdvance: Boolean = false) {
        if(screen!="player" || player==null || playerView==null || playError) {
            openDetail(nextSeries,resume=true,autoplay=true)
            return
        }
        // Save current season's progress first and disarm playbackReady so playEpisode's
        // internal checkpoint does not write the old season's position onto the new season.
        saveProgress()
        cancelPendingSeek()
        playbackReady=false
        val warm=nextSeasonDetail?.takeIf { it.series.id==nextSeries.id }
        val retainedCollection=currentCollection?.takeIf { it.containsSeries(nextSeries.id) }
        cancelRelatedLoad()
        pendingDetail=nextSeries; detailAutoplay=true
        fun applyAndPlay(result: Detail) {
            switchingSeason=false
            detail=result
            nextSeasonDetail=null
            currentCollection=retainedCollection ?: library.seasonCollection(result.series.id)
            library.observeFavorite(result.series.id,trackedEpisodesFor(result.series.id,result.episodes.size,currentCollection),System.currentTimeMillis(),acknowledge=true)
            val target=seasonEntryTarget(result,autoAdvance=autoAdvance)
            episodeIndex=target.index; group=episodeIndex/20
            playEpisode(target.index,target.position,autoplay=true)
            loadSeasonCollection(result.series,result.episodes.size)
        }
        if(warm!=null) {
            applyAndPlay(warm)
            return
        }
        switchingSeason=true
        cancelRecovery(); cancelPrefetch(); cancelCachePrefetch(); dismissModals()
        episodePanel?.dismiss(); episodePanel=null; tvTools.close()
        player?.pause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        panel=false; controls.removeAllViews(); controls.visibility=View.GONE
        playbackTitle.text=nextSeries.title
        playbackText.text="正在切换至 ${nextSeries.title}…"
        progressBar.progress=0; progressBar.secondaryProgress=0; progressBar.visibility=View.VISIBLE; hud.visibility=View.VISIBLE
        work({ repository.detail(nextSeries) }, { result -> applyAndPlay(result) }, { _ -> switchingSeason=false; openDetail(nextSeries,resume=true,autoplay=true) })
    }
    private fun loadSeasonCollection(series: Series, episodeCount: Int) {
        cancelRelatedLoad()
        val owned=RequestScope()
        relatedScope=owned
        relatedTask=io.submit {
            val resolved=runCatching { owned.run { repository.resolveSeasonCollection(series,episodeCount) } }.getOrNull() ?: return@submit
            val col=resolved.collection
            main.post {
                if(detail?.series?.id!=series.id) return@post
                if(col!=null && col.containsSeries(series.id)) {
                    currentCollection=col
                    library.saveSeasonCollection(col)
                    if(library.favorite(series.id)) {
                        val total=trackedEpisodesFor(series.id,episodeCount,col)
                        library.observeFavorite(series.id,total,System.currentTimeMillis(),acknowledge=true)
                    }
                    seasonStripContainer?.takeIf { it.isAttachedToWindow && screen=="detail" }?.let { renderSeasonStrip(it,series,col) }
                } else if(resolved.authoritative) {
                    currentCollection=null
                    library.removeSeasonCollectionFor(series.id)
                    if(library.favorite(series.id)) {
                        val total=trackedEpisodesFor(series.id,episodeCount,explicitCollection=null,authoritativeStandalone=true)
                        library.observeFavorite(series.id,total,System.currentTimeMillis(),acknowledge=true)
                    }
                    seasonStripContainer?.takeIf { it.isAttachedToWindow && screen=="detail" }?.apply {
                        removeAllViews()
                        visibility=View.GONE
                    }
                }
                nextSeasonFor(series)?.let { prewarmNextSeasonDetail(series.id,it.series) }
            }
        }
    }
    private fun nextSeasonFor(series: Series): RelatedWork? {
        val col=currentCollection?.takeIf { it.containsSeries(series.id) }
            ?: library.seasonCollection(series.id)
            ?: return null
        return col.nextPlayableAfter(series.id)
    }
    private fun showSeasonPicker(collection: SeasonCollection,anchor: View,inPlayer: Boolean=false,onCancelled: ()->Unit={}) {
        val currentId=detail?.series?.id
        val labels=collection.seasons.map { w ->
            val mark=if(w.series.id==currentId) "（当前）" else ""
            val state=if(w.upcoming) "待上线" else if(w.episodeCount>0) "全 ${w.episodeCount} 集" else "已上线"
            "${w.season.ifBlank { w.series.title }} · ${w.series.title} · $state$mark"
        }.toTypedArray()
        val totalSummary=if(collection.totalPlayableEpisodes>0) " · 已上线共 ${collection.totalPlayableEpisodes} 集" else ""
        var switched=false
        val d=AlertDialog.Builder(this).setTitle("系列合集 · ${collection.title}（共 ${collection.seasons.size} 季$totalSummary）")
            .setItems(labels) { popup,which ->
                val chosen=collection.seasons[which]
                if(chosen.series.id!=currentId && !chosen.upcoming) switched=true
                popup.dismiss()
                if(chosen.series.id==currentId) return@setItems
                if(chosen.upcoming) {
                    Toast.makeText(this,"《${chosen.series.title}》尚未上线，上线后合集会自动更新",Toast.LENGTH_SHORT).show()
                } else if(inPlayer) {
                    switchSeasonInPlayer(chosen.series,autoAdvance=false)
                } else {
                    openDetail(chosen.series,resume=false,autoplay=true)
                }
            }.setNegativeButton("关闭",null).create()
        showTrackedModal(d,anchor) {
            if(!switched) onCancelled()
        }
    }
    private fun renderSeasonStrip(container: LinearLayout,current: Series,collection: SeasonCollection) {
        container.removeAllViews()
        container.visibility=View.VISIBLE
        container.setPadding(dp(16),dp(12),dp(16),dp(12))
        container.background=TvStyle.panelBackground(this)
        val header=row().apply { setPadding(0,0,0,dp(8)) }
        header.addView(text("系列合集",TvStyle.TEXT_BADGE_SP,accent).apply {
            setTypeface(null,Typeface.BOLD); setPadding(dp(9),dp(3),dp(9),dp(3))
            background=TvStyle.chipBackground(this@MainActivity,highlighted=true)
        },lp(-2,-2).apply { rightMargin=dp(10) })
        val totalEpsInfo=if(collection.totalPlayableEpisodes>0) " · 共 ${collection.totalPlayableEpisodes} 集" else ""
        header.addView(text("${collection.title}（共 ${collection.seasons.size} 季，已上线 ${collection.playableCount} 季$totalEpsInfo）",15f).apply { setTypeface(null,Typeface.BOLD) },lp(0,-2).apply { weight=1f })
        lateinit var allBtn: TextView
        allBtn=addButton(header,"全部季 ›") { showSeasonPicker(collection,allBtn,inPlayer=false) }
        container.addView(header)
        val scroll=HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled=false; clipToPadding=false }
        val strip=row()
        collection.seasons.forEach { work ->
            val isCurrent=work.series.id==current.id
            val seasonText=work.season.ifBlank { work.series.title.take(10) }
            val label=if(work.upcoming) "$seasonText · 待上线" else if(work.episodeCount>0) "$seasonText（${work.episodeCount}集）" else seasonText
            val pill=addButton(strip,label,selected=isCurrent) {
                if(isCurrent) return@addButton
                if(work.upcoming) {
                    Toast.makeText(this,"《${work.series.title}》尚未上线，上线后合集会自动更新",Toast.LENGTH_SHORT).show()
                } else {
                    openDetail(work.series)
                }
            }
            if(work.upcoming) pill.alpha=0.55f
        }
        scroll.addView(strip)
        container.addView(scroll,lp(-1,-2))
    }
    private fun openDetail(series: Series,resume: Boolean=false,autoplay: Boolean=true) {
        switchingSeason=false
        if(player!=null || playerView!=null || screen=="player") {
            saveProgress()
            releasePlayer()
        }
        cancelPrefetch()
        cancelRelatedLoad()
        cancelDelayedFavoriteCheck(); cancelDelayedPrewarm(); repository.cancelPrewarm()
        nextSeasonDetail=null
        seasonResolvedForId=""
        currentCollection=library.seasonCollection(series.id)
        pendingDetail=series; detailAutoplay=autoplay
        invalidatePage(); detachCatalogShell(); screen="detail"; directPlayback=resume; detail=null; synopsisExpanded=false
        triggerProfilePrewarm()
        val body=base(series.title); message(body,"正在加载剧集…")
        work({ repository.detailWithSeasons(series) }, { bundle ->
            val result=bundle.detail
            val resolved=bundle.collection
            if(resolved!=null) {
                seasonResolvedForId=result.series.id
                val col=resolved.collection
                if(col!=null && col.containsSeries(result.series.id)) {
                    currentCollection=col
                    library.saveSeasonCollection(col)
                } else if(resolved.authoritative) {
                    currentCollection=null
                    library.removeSeasonCollectionFor(result.series.id)
                }
            }
            detail=result
            library.observeFavorite(series.id,trackedEpisodesFor(series.id,result.episodes.size,currentCollection,authoritativeStandalone=resolved?.authoritative==true && resolved.collection==null),System.currentTimeMillis(),acknowledge=true)
            nextSeasonFor(result.series)?.let { prewarmNextSeasonDetail(result.series.id,it.series) }
            val progress=library.progress(series.id)
            val target=ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true,progress?.episodeIndex)
            episodeIndex=target.index; group=episodeIndex/20
            if(resume) {
                playEpisode(target.index,target.position,autoplay=detailAutoplay)
                if(seasonResolvedForId!=result.series.id) loadSeasonCollection(result.series,result.episodes.size)
            } else {
                showDetail(false)
            }
        }, { problem -> error(body,problem) { openDetail(series,resume,detailAutoplay) } })
    }
    private fun showDetail(focusEpisode: Boolean) {
        invalidatePage(); releaseCatalogViews(); screen="detail"; val data=detail ?: return showCatalog()
        val body=base("剧集详情")
        val scroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false }; val content=column(); scroll.addView(content); body.addView(scroll,lp(-1,0).apply { weight=1f })
        val hero=row().apply { gravity=Gravity.TOP; setPadding(dp(18),dp(16),dp(18),dp(16)); background=TvStyle.spotlightBackground(this@MainActivity) }
        val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER; background=TvStyle.shape(this@MainActivity,surface,TvStyle.outline,radius=8,borderDp=TvStyle.HAIRLINE_DP); clipToOutline=true }; hero.addView(image,lp(dp(136),dp(192)).apply { rightMargin=dp(24) }); loadCover(image,data.series.cover)
        val info=column(); hero.addView(info,lp(0,-2).apply { weight=1f })
        info.addView(text(data.series.title,26f).apply { setTypeface(null,Typeface.BOLD); maxLines=2; ellipsize=TextUtils.TruncateAt.END })
        val metaPills=row().apply { setPadding(0,dp(10),0,dp(10)) }
        metaPills.addView(text("${data.episodes.size} 集",TvStyle.TEXT_META_SP,accent).apply {
            setTypeface(null,Typeface.BOLD); setPadding(dp(10),dp(4),dp(10),dp(4))
            background=TvStyle.chipBackground(this@MainActivity,highlighted=true)
        },lp(-2,-2).apply { rightMargin=dp(8) })
        data.series.tags.split('·','/').map(String::trim).filter { it.isNotBlank() }.distinct().take(4).forEach { tagText ->
            metaPills.addView(text(tagText,TvStyle.TEXT_META_SP,muted).apply {
                maxLines=1; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(10),dp(4),dp(10),dp(4))
                background=TvStyle.chipBackground(this@MainActivity,highlighted=false)
            },lp(-2,-2).apply { rightMargin=dp(8) })
        }
        info.addView(metaPills)
        val description=data.series.description.ifBlank { "选择剧集开始观看" }
        val synopsis=text(description,15f,muted).apply { maxLines=if(synopsisExpanded) 20 else 2; ellipsize=TextUtils.TruncateAt.END }
        info.addView(synopsis)
        val actions=row(); actions.setPadding(0,dp(14),0,0); info.addView(actions)
        val progress=library.progress(data.series.id)
        val resumeTarget=ResumePlayback.target(data.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true,progress?.episodeIndex)
        val resumeIndex=resumeTarget.index
        val resumePosition=if(progress!=null && !progress.completed && resumeIndex!=progress.episodeIndex) 0 else resumeTarget.position
        val watched=library.watched(data.series.id)
        val play=addButton(actions,if(watched) "重新观看" else if(progress!=null && !progress.completed) "继续第 ${resumeIndex+1} 集" else "开始观看") { playEpisode(if(watched) 0 else resumeIndex,if(watched) 0 else resumePosition) }.apply {
            background=TvStyle.accentPillBackground(this@MainActivity)
            setTextColor(TvStyle.accentFocusTextColor())
            setTypeface(null,Typeface.BOLD)
            setPadding(dp(22),dp(10),dp(22),dp(10))
        }
        lateinit var favorite: TextView
        favorite=addButton(actions,if(library.favorite(data.series.id)) "已收藏" else "收藏") {
            favoriteMonitor.stop()
            val saved=library.toggle(data.series)
            if(saved) library.observeFavorite(data.series.id,trackedEpisodesFor(data.series.id,data.episodes.size),System.currentTimeMillis(),acknowledge=true)
            favorite.text=if(saved) "已收藏" else "收藏"
        }
        lateinit var synopsisButton: TextView
        synopsisButton=addButton(actions,if(synopsisExpanded) "收起简介" else "完整简介") {
            synopsisExpanded=!synopsisExpanded
            synopsis.maxLines=if(synopsisExpanded) 20 else 2
            synopsisButton.text=if(synopsisExpanded) "收起简介" else "完整简介"
            synopsisButton.post { synopsisButton.requestRectangleOnScreen(android.graphics.Rect(0,0,synopsisButton.width,synopsisButton.height),false) }
        }
        content.addView(hero,lp(-1,-2).apply { topMargin=dp(10); bottomMargin=dp(12) })
        val stripBox=column().apply { visibility=View.GONE }
        seasonStripContainer=stripBox
        content.addView(stripBox,lp(-1,-2).apply { bottomMargin=dp(12) })
        (currentCollection ?: library.seasonCollection(data.series.id))?.let { col ->
            currentCollection=col
            renderSeasonStrip(stripBox,data.series,col)
        }
        if(seasonResolvedForId!=data.series.id) loadSeasonCollection(data.series,data.episodes.size)
        val episodeSection=column()
        content.addView(episodeSection)
        fun renderEpisodeSection(focusMode: String) {
            episodeSection.removeAllViews()
            if(data.episodes.isEmpty()) return
            val groupRow=row(); groupRow.setPadding(0,dp(3),0,dp(5))
            val maxGroup=data.episodes.lastIndex/20; group=group.coerceIn(0,maxGroup)
            val prevBtn=addButton(groupRow,"‹ 上一组") { if(group>0) { group--; renderEpisodeSection("prev") } }.apply { isEnabled=group>0; isFocusable=group>0; alpha=if(group>0) 1f else .4f }
            groupRow.addView(text("第 ${group*20+1}—${minOf((group+1)*20,data.episodes.size)} 集",16f).apply { gravity=Gravity.CENTER },lp(dp(190),dp(42)))
            val nextBtn=addButton(groupRow,"下一组 ›") { if(group<maxGroup) { group++; renderEpisodeSection("next") } }.apply { isEnabled=group<maxGroup; isFocusable=group<maxGroup; alpha=if(group<maxGroup) 1f else .4f }
            lateinit var jump: TextView
            jump=addButton(groupRow,"跳转集数") { tvTools.episodePicker(data.episodes.size,episodeIndex,jump) { target -> episodeIndex=target; group=target/20; renderEpisodeSection("episode") } }
            episodeSection.addView(groupRow)
            val episodes=mutableListOf<View>()
            (group*20 until minOf((group+1)*20,data.episodes.size)).toList().chunked(10).forEach { numbers ->
                val line=row()
                numbers.forEach { index -> val item=button("${index+1}",index==episodeIndex) { playEpisode(index,if(progress?.episodeId==data.episodes[index] && !progress.completed) progress.position else 0) }; item.contentDescription="第 ${index+1} 集"; line.addView(item,lp(0,dp(42)).apply { weight=1f; rightMargin=dp(6) }); episodes+=item }
                repeat(10-numbers.size) { line.addView(Space(this),lp(0,dp(42)).apply { weight=1f; rightMargin=dp(6) }) }
                episodeSection.addView(line,lp(-1,dp(49)))
            }
            if(episodes.isEmpty()) return
            prevBtn.nextFocusDownId=episodes.first().id
            nextBtn.nextFocusDownId=episodes[minOf(4,episodes.lastIndex)].id
            jump.nextFocusDownId=episodes[minOf(7,episodes.lastIndex)].id
            episodes.forEachIndexed { i,v ->
                v.nextFocusLeftId=if(i%10==0) v.id else episodes[i-1].id
                v.nextFocusRightId=if(i%10==9 || i==episodes.lastIndex) v.id else episodes[i+1].id
                v.nextFocusUpId=if(i>=10) episodes[i-10].id else when {
                    i<4 && prevBtn.isFocusable -> prevBtn.id
                    i<7 && nextBtn.isFocusable -> nextBtn.id
                    else -> jump.id
                }
                v.nextFocusDownId=if(i+10<episodes.size) episodes[i+10].id else if(i/10<episodes.lastIndex/10) episodes.last().id else v.id
            }
            val targetFocus: View?=when(focusMode) {
                "prev" -> prevBtn.takeIf { it.isFocusable } ?: episodes.firstOrNull()
                "next" -> nextBtn.takeIf { it.isFocusable } ?: episodes.firstOrNull()
                "episode" -> episodes.getOrNull((episodeIndex-group*20).coerceIn(0,episodes.lastIndex))
                else -> null
            }
            targetFocus?.let { target ->
                target.requestFocus()
                target.post {
                    if(target.isAttachedToWindow) {
                        target.requestRectangleOnScreen(android.graphics.Rect(0,0,target.width,target.height),false)
                    }
                }
            }
        }
        renderEpisodeSection(if(focusEpisode) "episode" else "none")
        if(!focusEpisode || data.episodes.isEmpty()) play.requestFocus()
        prewarmDetailEpisode(data,if(watched) 0 else resumeIndex)
    }
    private fun prewarmDetailEpisode(data: Detail,targetIndex: Int) {
        if(!foreground || screen!="detail" || targetIndex !in data.episodes.indices) return
        if(networkMetered() || !networkAvailable()) return
        val id=data.episodes[targetIndex]; val maxQuality=library.maxQuality; val key="$id:$maxQuality"
        if(preparedNext.isFresh(key) || (prefetchJob?.isDone==false && prefetchedFor==key)) return
        cancelPrefetch(); prefetchedFor=key
        val ticket=preparedNext.begin(key)
        val scope=RequestScope(); prefetchScope=scope
        val cacheKey=playbackCacheKey(id,maxQuality)
        prefetchJob=prefetchWorker.submit {
            var remote: RemoteVideo?=null
            try {
                val prepared=scope.run {
                    RemoteVideo(
                        repository.http,
                        prefetchRepository.stream(id,maxQuality),
                        playbackCache,
                        cacheKey,
                        refreshStream={ repository.stream(id,maxQuality) },
                    ).also { remote=it; it.warm(prefetchHttp) }
                }
                if(!preparedNext.complete(ticket,key,prepared)) closeVideoAsync(prepared)
            } catch(_: Exception) { remote?.let(::closeVideoAsync) }
        }
    }
    private fun collectStalePreloadItems(p: ExoPlayer,keep: MediaItem?): List<MediaItem> {
        val stale=mutableListOf<MediaItem>()
        for(i in 0 until p.mediaItemCount) {
            val entry=p.getMediaItemAt(i).localConfiguration?.tag as? QueuedEntry ?: continue
            val item=entry.preloadItem
            if(item!=null && item!=keep) {
                stale+=item
                entry.preloadItem=null
            }
        }
        return stale
    }
    private fun playEpisode(index: Int,position: Long=0,autoplay: Boolean=true,recovering: Boolean=false,skipSave: Boolean=false) {
        updater.interrupt()
        cancelDelayedFavoriteCheck(); cancelDelayedPrewarm(); repository.cancelPrewarm()
        if(::account.isInitialized) account.deferPeriodicSync=true
        cancelCachePrefetch()
        val data=detail ?: return
        if(data.episodes.isEmpty()) return
        val playbackStarted=android.os.SystemClock.elapsedRealtime()
        val reuse=screen=="player" && player!=null && playerView!=null && !recovering && !playError
        library.setWatched(data.series.id,false)
        val selectedIndex=index.coerceIn(0,data.episodes.lastIndex)
        if(!recovering) decoderFallbackQuality=null
        if(!recovering) decoderFallbackSoftware=false
        val maxQuality=decoderFallbackQuality ?: library.maxQuality
        val prefetched=if(!recovering) preparedNext.take("${data.episodes[selectedIndex]}:$maxQuality") else null
        val matchedPrefetchItem=if(reuse && position==0L && prefetched!=null && prefetchMediaItem?.mediaId==data.episodes[selectedIndex]) prefetchMediaItem else null
        val prefetchedSource=matchedPrefetchItem?.let { preloadManager?.getMediaSource(it) }
        flushPendingTransitionSave()
        if(!skipSave) saveProgress()
        library.flush(); invalidatePage(); favoriteMonitor.stop(); releaseCatalogViews()
        val outgoingVideos: List<RemoteVideo>
        val stalePreloadItems: List<MediaItem>
        if(reuse) {
            val existingPlayer=player
            stalePreloadItems=if(existingPlayer!=null) collectStalePreloadItems(existingPlayer,if(prefetchedSource!=null) matchedPrefetchItem else null) else emptyList()
            val captured=LinkedHashSet<RemoteVideo>()
            synchronized(videoCloseLock) {
                captured.addAll(ownedVideos)
                ownedVideos.clear()
            }
            video?.let { captured.add(it) }
            activeEntry?.remote?.let { captured.add(it) }
            outgoingVideos=captured.toList()
            video=null; activeEntry=null; activeDurationMs=0L; capturedOutgoingPosMs=0L
            cancelRecovery(); cancelPrefetch(keepMediaSource=prefetchedSource!=null); tvTools.close(); dismissModals()
            episodePanel?.dismiss(); episodePanel=null
            main.removeCallbacks(hideHud); cancelPendingSeek(); cancelDeferredBuffering(); cancelEarlyPrefetch(); cancelDeferredTransitionCleanup()
        } else {
            outgoingVideos=emptyList()
            stalePreloadItems=emptyList()
            releasePlayer(preserveDecoderFallback=recovering)
        }
        switchingSeason=false
        prewarmedProfileKey=""
        if(!reuse) {
            artwork.cancelPage(clearMemory=false)
            if(artwork.isLowRam) artwork.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            else if(artwork.isConstrainedRam) artwork.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        }
        if(!recovering) recovery.reset()
        autoRecovery=false; readySince=0; startPosition=position.coerceAtLeast(0); requestedAutoplay=autoplay
        if(autoplay) sleepStopped=false
        screen="player"; episodeIndex=selectedIndex; group=episodeIndex/20
        panel=false; playError=false; playbackReady=false; quality=""; pausedForLifecycle=!autoplay
        prefetchAttempts=0; prefetchAttemptAt=0
        if(autoplay) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if(!reuse) {
            root.removeAllViews(); root.setBackgroundColor(Color.BLACK)
            val view=PlayerView(this).apply {
                useController=false; resizeMode=frameResizeMode(); isFocusable=false
                setKeepContentOnPlayerReset(true); setShutterBackgroundColor(Color.BLACK); setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            }
            playerView=view; root.addView(view,FrameLayout.LayoutParams(-1,-1))
            danmaku.attach(root)
            val spinnerRow=row().apply {
                visibility=View.GONE; isFocusable=false
                setPadding(dp(20),dp(12),dp(20),dp(12))
                background=TvStyle.playerDockBackground(this@MainActivity)
                addView(ProgressBar(this@MainActivity).apply { isIndeterminate=true },lp(dp(24),dp(24)).apply { rightMargin=dp(10) })
                addView(text("正在缓冲…",15f,white))
            }
            bufferingIndicator=spinnerRow
            root.addView(spinnerRow,FrameLayout.LayoutParams(-2,-2,Gravity.CENTER))
            hud=column().apply { setPadding(dp(widthDp()*.05f),dp(24),dp(widthDp()*.05f),(resources.displayMetrics.heightPixels*.04f).toInt()); background=TvStyle.hudScrim() }
            val dock=column().apply { setPadding(dp(18),dp(14),dp(18),dp(14)); background=TvStyle.playerDockBackground(this@MainActivity) }
            playbackTitle=text("",23f).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END; setTypeface(null,Typeface.BOLD) }; dock.addView(playbackTitle,lp(-1,-2))
            playbackText=text("",15f,muted).apply { setPadding(0,dp(8),0,dp(10)) }; dock.addView(playbackText)
            progressBar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=1000; progressDrawable=TvStyle.progressDrawable(this@MainActivity) }; dock.addView(progressBar,lp(-1,dp(8)))
            dock.addView(text("确认 暂停/播放    左右 快退/快进    ↓ 选集    ↑ 更多    返回 收起 / 退出",TvStyle.TEXT_META_SP,muted).apply { setPadding(0,dp(10),0,0) })
            controls=column().apply { setPadding(0,dp(12),0,0); visibility=View.GONE }; dock.addView(controls)
            hud.addView(dock,lp(-1,-2))
            root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled=false; addView(hud) },FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        }
        playbackTitle.text="${data.series.title}  ·  第 ${episodeIndex+1} 集"
        danmaku.foreground(true)
        playbackText.text=if(prefetched!=null) "正在缓冲…" else "正在获取播放地址…"; progressBar.progress=0; progressBar.secondaryProgress=0; progressBar.visibility=View.VISIBLE
        if(autoplay) hidePlaybackOverlay() else showHud()
        controls.removeAllViews(); controls.visibility=View.GONE; transportPlay=null; sleepButton=null
        syncMediaSession()
        val requestedId=data.episodes[episodeIndex]
        val cacheKey=playbackCacheKey(requestedId,maxQuality)
        if(prefetched!=null) {
            attachPreparedVideo(
                remote=prefetched,
                prefetchedSource=prefetchedSource,
                prefetchedItem=if(prefetchedSource!=null) matchedPrefetchItem else null,
                requestedId=requestedId,
                maxQuality=maxQuality,
                position=position,
                data=data,
                reuse=reuse,
                prefetched=true,
                playbackStarted=playbackStarted,
                outgoingVideos=outgoingVideos,
                stalePreloadItems=stalePreloadItems,
            )
        } else {
            if(reuse) {
                player?.let { p ->
                    p.stop()
                    p.clearMediaItems()
                    stalePreloadItems.forEach { preloadManager?.remove(it) }
                    outgoingVideos.forEach { retirePlaylistVideo(p,it) }
                } ?: outgoingVideos.forEach(::closeVideoAsync)
            }
            work({
                RemoteVideo(
                    repository.http,
                    repository.stream(requestedId,maxQuality),
                    playbackCache,
                    cacheKey,
                    refreshStream={ repository.stream(requestedId,maxQuality) },
                ).prepare()
            }, { remote ->
                attachPreparedVideo(
                    remote=remote,
                    prefetchedSource=null,
                    prefetchedItem=null,
                    requestedId=requestedId,
                    maxQuality=maxQuality,
                    position=position,
                    data=data,
                    reuse=reuse,
                    prefetched=false,
                    playbackStarted=playbackStarted,
                    outgoingVideos=emptyList(),
                    stalePreloadItems=emptyList(),
                )
            }, { problem -> playerFailure(problem) })
        }
    }
    private fun canAutoAdvanceNext(): Boolean =
        foreground &&
            screen=="player" &&
            !playError &&
            !switchingSeason &&
            !sleepStopped &&
            library.autoNext &&
            !sleepTimer.stopsAfterCurrentEpisode()
    private fun resolveNextTarget(): NextTarget? {
        val data=detail ?: return null
        val targetQuality=decoderFallbackQuality ?: library.maxQuality
        return if(episodeIndex<data.episodes.lastIndex) {
            val nextIdx=episodeIndex+1
            NextTarget(data.series.id,data.episodes[nextIdx],nextIdx,targetQuality,null)
        } else if(episodeIndex==data.episodes.lastIndex) {
            val nextWork=nextSeasonFor(data.series) ?: return null
            val nextDet=nextSeasonDetail?.takeIf { it.series.id==nextWork.series.id } ?: return null
            if(nextDet.episodes.isEmpty()) return null
            NextTarget(nextDet.series.id,nextDet.episodes[0],0,targetQuality,nextDet)
        } else null
    }
    private fun isExpectedNextEntry(entry: QueuedEntry): Boolean {
        val target=resolveNextTarget() ?: return false
        return entry.seriesId==target.seriesId &&
            entry.episodeId==target.episodeId &&
            entry.episodeIndex==target.episodeIndex &&
            entry.quality==target.quality
    }
    private fun trimPlaylistRange(p: ExoPlayer,fromIndex: Int,toIndexExclusive: Int,parkNext: Boolean) {
        if(fromIndex>=toIndexExclusive || fromIndex<0 || toIndexExclusive>p.mediaItemCount) return
        val removed=mutableListOf<QueuedEntry>()
        for(i in fromIndex until toIndexExclusive) {
            (p.getMediaItemAt(i).localConfiguration?.tag as? QueuedEntry)?.let { removed+=it }
        }
        p.removeMediaItems(fromIndex,toIndexExclusive)
        val expectedNext=if(parkNext) resolveNextTarget() else null
        val parkedTarget=if(parkNext && expectedNext!=null) {
            removed.firstOrNull {
                it.seriesId==expectedNext.seriesId &&
                    it.episodeId==expectedNext.episodeId &&
                    it.episodeIndex==expectedNext.episodeIndex &&
                    it.quality==expectedNext.quality
            }
        } else null
        for(entry in removed) {
            entry.preloadItem?.let { item ->
                preloadManager?.remove(item)
                entry.preloadItem=null
                if(preloadCompletedItem==item) preloadCompletedItem=null
            }
            val alreadyClosing=synchronized(videoCloseLock) {
                ownedVideos.remove(entry.remote)
                entry.remote in pendingCloseVideos
            }
            if(entry===parkedTarget && !alreadyClosing) {
                val key="${entry.episodeId}:${entry.quality}"
                val ticket=preparedNext.begin(key)
                prefetchedFor=key
                prefetchMediaItem=null
                preloadCompletedItem=null
                val instanceGen=playerGeneration
                synchronized(videoCloseLock) { pendingCloseVideos.add(entry.remote) }
                try {
                    p.createMessage { _,_ ->
                        main.post {
                            val stillOwned=synchronized(videoCloseLock) { pendingCloseVideos.remove(entry.remote) }
                            if(stillOwned && !isDestroyed && player===p && instanceGen==playerGeneration && screen=="player" && preparedNext.complete(ticket,key,entry.remote)) {
                                prefetchedFor=key
                                prefetchMediaItem=null
                                preloadCompletedItem=null
                                if(canAutoAdvanceNext()) syncQueuedNextWithPolicy()
                            } else {
                                if(prefetchedFor==key) prefetchedFor=""
                                if(stillOwned) closeVideoAsync(entry.remote)
                            }
                        }
                    }.setLooper(p.playbackLooper).send()
                } catch(_: Exception) {
                    if(prefetchedFor==key) prefetchedFor=""
                    val stillOwned=synchronized(videoCloseLock) { pendingCloseVideos.remove(entry.remote) }
                    if(stillOwned) closeVideoAsync(entry.remote)
                }
            } else {
                retirePlaylistVideo(p,entry.remote)
            }
        }
    }
    private fun syncQueuedNextWithPolicy() {
        val p=player ?: return
        if(screen!="player" || playError || switchingSeason) return
        val cur=p.currentMediaItemIndex
        if(cur<0) return
        if(!canAutoAdvanceNext()) {
            if(cur+1<p.mediaItemCount) {
                trimPlaylistRange(p,cur+1,p.mediaItemCount,parkNext=true)
            }
            return
        }
        if(cur+1<p.mediaItemCount) return
        val target=resolveNextTarget() ?: return
        val key="${target.episodeId}:${target.quality}"
        if(!preparedNext.isFresh(key)) return
        if(p.mediaItemCount>=3) {
            if(deferredTransitionGen!=-1) flushDeferredTransitionCleanup()
            else if(cur>1) trimPlaylistRange(p,0,cur-1,parkNext=false)
        }
        val pendingItem=prefetchMediaItem
        if(pendingItem!=null && pendingItem.mediaId==target.episodeId) {
            if(preloadCompletedItem!=pendingItem) return
            val entry=pendingItem.localConfiguration?.tag as? QueuedEntry ?: return
            val claimed=preparedNext.take(key) ?: return
            if(claimed!==entry.remote) { closeVideoAsync(claimed); return }
            val source=preloadManager?.getMediaSource(pendingItem)
            if(source!=null) {
                synchronized(videoCloseLock) { ownedVideos.add(claimed) }
                entry.preloadItem=pendingItem
                prefetchMediaItem=null; prefetchedFor=""; preloadCompletedItem=null
                p.addMediaSource(source)
                return
            }
            // PreloadMediaSource no longer present; wrap warmed RemoteVideo in a fresh ProgressiveMediaSource.
            val freshEntry=QueuedEntry(target.seriesId,target.episodeId,target.episodeIndex,target.quality,claimed,target.nextSeasonDetail)
            val freshItem=videoItem(target.episodeId).buildUpon().setTag(freshEntry).build()
            synchronized(videoCloseLock) { ownedVideos.add(claimed) }
            prefetchMediaItem=null; prefetchedFor=""; preloadCompletedItem=null
            p.addMediaSource(videoSource(claimed,freshItem))
            return
        }
        val claimed=preparedNext.take(key) ?: return
        val freshEntry=QueuedEntry(target.seriesId,target.episodeId,target.episodeIndex,target.quality,claimed,target.nextSeasonDetail)
        val freshItem=videoItem(target.episodeId).buildUpon().setTag(freshEntry).build()
        synchronized(videoCloseLock) { ownedVideos.add(claimed) }
        prefetchedFor=""; prefetchMediaItem=null; preloadCompletedItem=null
        p.addMediaSource(videoSource(claimed,freshItem))
    }
    private fun currentPlaybackContentType(): ContentType = when(tab) {
        NavTab.CATEGORY -> if(categoryLibrary==CategoryLibrary.COMIC) ContentType.COMIC else ContentType.SHORT
        NavTab.RANKING -> if(selectedRankBoard.group==RankGroup.COMIC) ContentType.COMIC else ContentType.SHORT
        else -> library.contentType
    }
    private fun effectiveDecoderMode(): DecoderMode =
        if(decoderFallbackSoftware) DecoderMode.SOFTWARE_COMPAT else library.decoderMode
    private fun effectiveEnhanceMode(): VideoEnhanceMode =
        VideoEnhanceMode.effectiveFor(enhanceSessionFallback ?: library.videoEnhanceMode,TvDeviceTier.currentTier(this))
    private fun rebuildPlayerInPlace(position: Long,autoplay: Boolean,preserveDecoderFallback: Boolean=true) {
        val data=detail ?: return
        if(screen!="player" || playerView==null || episodeIndex !in data.episodes.indices) {
            playEpisode(episodeIndex,position,autoplay,recovering=preserveDecoderFallback,skipSave=true)
            return
        }
        generation++
        val playbackStarted=android.os.SystemClock.elapsedRealtime()
        if(!preserveDecoderFallback) { decoderFallbackQuality=null; decoderFallbackSoftware=false }
        cancelRecovery(); cancelCachePrefetch(); cancelPendingSeek(); cancelDeferredBuffering(); cancelEarlyPrefetch(); cancelDeferredTransitionCleanup()
        main.removeCallbacks(hideHud)
        val requestedId=data.episodes[episodeIndex]
        val maxQuality=decoderFallbackQuality ?: library.maxQuality
        val reusableRemote=activeEntry
            ?.takeIf { it.seriesId==data.series.id && it.episodeId==requestedId && it.quality==maxQuality && it.remote.isReusable() }
            ?.remote
        playerGeneration++
        val oldPlayer=player; player=null
        activeEnhanceController=null
        playerView?.player=null
        syncMediaSession()
        if(::danmaku.isInitialized) danmaku.notifyPlayerStateChanged(discontinuity=true)
        playerAnalyticsListener?.let { oldPlayer?.removeAnalyticsListener(it) }; playerAnalyticsListener=null
        playerListener?.let { oldPlayer?.removeListener(it) }; playerListener=null
        oldPlayer?.release()
        preloadManager?.release(); preloadManager=null
        cancelPrefetch(keepMediaSource=true)
        val toClose=LinkedHashSet<RemoteVideo>()
        synchronized(videoCloseLock) {
            toClose.addAll(ownedVideos); ownedVideos.clear()
            toClose.addAll(pendingCloseVideos); pendingCloseVideos.clear()
        }
        video?.let { toClose.add(it) }; video=null
        activeEntry?.remote?.let { toClose.add(it) }; activeEntry=null
        reusableRemote?.let { toClose.remove(it) }
        activeDurationMs=0L; capturedOutgoingPosMs=0L; activeDecoderLabel=""
        droppedWindowStartMs=0L; droppedFramesInWindow=0; consecutiveDropWindows=0
        toClose.forEach(::closeVideoAsync)
        playError=false; playbackReady=false; startPosition=position.coerceAtLeast(0); requestedAutoplay=autoplay
        pausedForLifecycle=!autoplay
        if(autoplay) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text="正在应用画质与解码设置…"
        progressBar.visibility=View.VISIBLE
        showHud()
        if(reusableRemote!=null) {
            reusableRemote.detachStreamForReuseAsync(io)
            attachPreparedVideo(
                remote=reusableRemote,
                prefetchedSource=null,
                prefetchedItem=null,
                requestedId=requestedId,
                maxQuality=maxQuality,
                position=position,
                data=data,
                reuse=true,
                prefetched=true,
                playbackStarted=playbackStarted,
                outgoingVideos=emptyList(),
                stalePreloadItems=emptyList(),
            )
            return
        }
        val cacheKey=playbackCacheKey(requestedId,maxQuality)
        work({
            RemoteVideo(
                repository.http,
                repository.stream(requestedId,maxQuality),
                playbackCache,
                cacheKey,
                refreshStream={ repository.stream(requestedId,maxQuality) },
            ).prepare()
        }, { remote ->
            attachPreparedVideo(
                remote=remote,
                prefetchedSource=null,
                prefetchedItem=null,
                requestedId=requestedId,
                maxQuality=maxQuality,
                position=position,
                data=data,
                reuse=true,
                prefetched=false,
                playbackStarted=playbackStarted,
                outgoingVideos=emptyList(),
                stalePreloadItems=emptyList(),
            )
        }, { problem -> playerFailure(problem) })
    }
    private fun attachPreparedVideo(
        remote: RemoteVideo,
        prefetchedSource: androidx.media3.exoplayer.source.MediaSource?,
        prefetchedItem: MediaItem?,
        requestedId: String,
        maxQuality: Int,
        position: Long,
        data: Detail,
        reuse: Boolean,
        prefetched: Boolean,
        playbackStarted: Long,
        outgoingVideos: List<RemoteVideo>,
        stalePreloadItems: List<MediaItem>,
    ) {
        var attachedPlayer: ExoPlayer?=null
        try {
            val p=player ?: run {
                val instanceGen=++playerGeneration
                val load=GaplessPlayback.createLoadControl(artwork.isConstrainedRam)
                val renderers=GaplessPlayback.createRenderersFactory(this,library.decoderMode,forceSoftwareFallback=decoderFallbackSoftware)
                // Shared builder keeps sample preloading and playback on the same allocator/looper.
                val builder=DefaultPreloadManager.Builder(this) { _: Int -> DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(2000) }
                    .setRenderersFactory(renderers).setLoadControl(load)
                preloadManager=builder.build().apply {
                    addListener(object: PreloadManagerListener {
                        override fun onCompleted(mediaItem: MediaItem) {
                            android.util.Log.i("HongguoTV","Media3 next episode samples buffered id=${mediaItem.mediaId}")
                            val livePlayer=player ?: return
                            if(!foreground || instanceGen!=playerGeneration || screen!="player" || playError || switchingSeason || sleepStopped) return
                            if(mediaItem!=prefetchMediaItem) return
                            preloadCompletedItem=mediaItem
                            if(!canAutoAdvanceNext()) return
                            val entry=mediaItem.localConfiguration?.tag as? QueuedEntry ?: return
                            if(!isExpectedNextEntry(entry)) return
                            val cur=livePlayer.currentMediaItemIndex
                            if(cur<0) return
                            if(cur+1<livePlayer.mediaItemCount) {
                                val existing=livePlayer.getMediaItemAt(cur+1).localConfiguration?.tag as? QueuedEntry
                                if(existing!=null && existing.seriesId==entry.seriesId && existing.episodeId==entry.episodeId && existing.quality==entry.quality) return
                            }
                            val claimed=preparedNext.take(entry.preloadKey) ?: return
                            if(claimed!==entry.remote) { closeVideoAsync(claimed); return }
                            val source=preloadManager?.getMediaSource(mediaItem)
                            if(source==null) {
                                val t=preparedNext.begin(entry.preloadKey)
                                if(!preparedNext.complete(t,entry.preloadKey,claimed)) closeVideoAsync(claimed)
                                return
                            }
                            if(livePlayer.mediaItemCount>=3) {
                                if(deferredTransitionGen!=-1) flushDeferredTransitionCleanup()
                                else if(cur>1) trimPlaylistRange(livePlayer,0,cur-1,parkNext=false)
                            }
                            val curNow=livePlayer.currentMediaItemIndex
                            if(curNow>=0 && curNow+1<livePlayer.mediaItemCount) {
                                trimPlaylistRange(livePlayer,curNow+1,livePlayer.mediaItemCount,parkNext=false)
                            }
                            synchronized(videoCloseLock) { ownedVideos.add(claimed) }
                            entry.preloadItem=mediaItem
                            prefetchMediaItem=null; prefetchedFor=""; preloadCompletedItem=null
                            // CRITICAL: Do NOT call preloadManager.remove(mediaItem) here; Media3 releases
                            // preloadingMediaPeriodAndKey unconditionally before ExoPlayer calls createPeriod().
                            livePlayer.addMediaSource(source)
                            android.util.Log.i("HongguoTV","Stage-2 promoted preloaded MediaSource into live playlist id=${entry.episodeId} playlistSize=${livePlayer.mediaItemCount}")
                        }
                        override fun onError(exception: PreloadException) {
                            // Removing the MediaSource alone leaves a failed RemoteVideo claimable.
                            // Revision ownership also rejects errors posted after handoff or retry.
                            val tag=exception.mediaItem.localConfiguration?.tag
                            val ownerKey: String
                            val ownerTicket: Long
                            when(tag) {
                                is PreloadOwner -> { ownerKey=tag.key; ownerTicket=tag.ticket }
                                is QueuedEntry -> { ownerKey=tag.preloadKey; ownerTicket=tag.preloadTicket }
                                else -> return
                            }
                            if(preparedNext.invalidate(ownerTicket,ownerKey)) {
                                cancelPrefetch()
                                android.util.Log.w("HongguoTV","Media3 preload failed; discarded preparation and transport for episode=${exception.mediaItem.mediaId}")
                            }
                        }
                    })
                }
                builder.buildExoPlayer().also { created ->
                    val activeEnhance=effectiveEnhanceMode()
                    syncEnhanceSurfaceCap(playerView,activeEnhance!=VideoEnhanceMode.OFF)
                    player=created; playerView?.player=created
                    if(activeEnhance!=VideoEnhanceMode.OFF) {
                        val ctrl=DynamicEnhanceController(activeEnhance,currentPlaybackContentType())
                        activeEnhanceController=ctrl
                        val effects=VideoEnhance.buildVideoEffects(ctrl,TvDeviceTier.currentTier(this))
                        if(effects.isNotEmpty()) created.setVideoEffects(effects)
                    } else {
                        activeEnhanceController=null
                    }
                    created.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
                    created.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
                    created.setHandleAudioBecomingNoisy(true)
                    created.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
                    created.setSeekBackIncrementMs(10_000L)
                    created.setSeekForwardIncrementMs(10_000L)
                    activeDecoderLabel=""
                    droppedWindowStartMs=0L; droppedFramesInWindow=0; consecutiveDropWindows=0
                    enhanceWatchdogGraceUntilMs=android.os.SystemClock.elapsedRealtime()+3_000L
                    val analytics=object: AnalyticsListener {
                        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime,decoderName: String,initializedTimestampMs: Long,initializationDurationMs: Long) {
                            if(player!==created || instanceGen!=playerGeneration) return
                            val lower=decoderName.lowercase()
                            val isSw=lower.startsWith("c2.android.") || lower.startsWith("omx.google.") || lower.contains(".sw.") || lower.contains("ffmpeg")
                            activeDecoderLabel=if(isSw) "软解" else "硬解"
                            if(hud.visibility==View.VISIBLE) updatePlaybackText()
                        }
                        override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime,droppedFrames: Int,elapsedMs: Long) {
                            if(player!==created || instanceGen!=playerGeneration || !foreground || screen!="player") return
                            if(!created.isPlaying || pendingSeek!=null || playError) return
                            val curEnhance=effectiveEnhanceMode()
                            if(curEnhance==VideoEnhanceMode.OFF) return
                            val now=android.os.SystemClock.elapsedRealtime()
                            if(now<enhanceWatchdogGraceUntilMs) return
                            if(droppedWindowStartMs==0L) droppedWindowStartMs=now
                            droppedFramesInWindow+=droppedFrames
                            if(now-droppedWindowStartMs>=2_000L) {
                                if(droppedFramesInWindow>10) {
                                    consecutiveDropWindows++
                                    if(consecutiveDropWindows>=2) {
                                        val nextMode=VideoEnhanceMode.stepDown(curEnhance)
                                        enhanceSessionFallback=nextMode
                                        consecutiveDropWindows=0; droppedFramesInWindow=0; droppedWindowStartMs=now
                                        Toast.makeText(this@MainActivity,"检测到持续掉帧，画质增强已自动降档至 ${nextMode.shortLabel}",Toast.LENGTH_SHORT).show()
                                        if(nextMode==VideoEnhanceMode.OFF) {
                                            rebuildPlayerInPlace(currentPosition(),created.playWhenReady,preserveDecoderFallback=true)
                                        } else {
                                            activeEnhanceController?.update(nextMode,currentPlaybackContentType())
                                            enhanceWatchdogGraceUntilMs=now+3_000L
                                            if(hud.visibility==View.VISIBLE) updatePlaybackText()
                                        }
                                        return
                                    }
                                } else {
                                    consecutiveDropWindows=0
                                }
                                droppedFramesInWindow=0; droppedWindowStartMs=now
                            }
                        }
                    }
                    playerAnalyticsListener=analytics
                    created.addAnalyticsListener(analytics)
                    val listener=object: Player.Listener {
                        private fun alive()=player===created && instanceGen==playerGeneration && screen=="player"
                        private fun active(): Boolean {
                            val cur=activeEntry ?: return false
                            return alive() && created.currentMediaItem?.mediaId==cur.episodeId
                        }
                        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,newPosition: Player.PositionInfo,reason: Int) {
                            if(!alive()) return
                            if(oldPosition.mediaItemIndex!=newPosition.mediaItemIndex) {
                                capturedOutgoingPosMs=oldPosition.positionMs.coerceAtLeast(0L)
                                return
                            }
                            if(active()) { syncMediaSession(); danmaku.notifyPlayerStateChanged(discontinuity=true) }
                        }
                        override fun onMediaItemTransition(mediaItem: MediaItem?,reason: Int) {
                            if(!alive()) return
                            if(reason!=Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && reason!=Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) return
                            val next=mediaItem?.localConfiguration?.tag as? QueuedEntry ?: return
                            val prev=activeEntry
                            if(next===prev) return

                            val auto=reason==Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                            // 1. Capture outgoing episode progress synchronously and defer SharedPreferences write off frame 0.
                            flushPendingTransitionSave()
                            if(prev!=null && playbackReady) {
                                val outDetail=detail
                                if(outDetail!=null && outDetail.series.id==prev.seriesId && prev.episodeIndex in outDetail.episodes.indices) {
                                    val dur=activeDurationMs.coerceAtLeast(0L)
                                    val pos=if(auto && dur>0L) dur else capturedOutgoingPosMs.coerceAtLeast(0L)
                                    pendingTransitionSave=WatchProgress(outDetail.series,prev.episodeId,prev.episodeIndex,pos,dur,auto,System.currentTimeMillis())
                                }
                            }

                            // 2. Check sleepTimer on REASON_AUTO (safety net for afterMinutes boundary races)
                            val sleepTriggered=auto && sleepTimer.episodeEnded()
                            if(sleepTriggered) created.pause()

                            // 3. Promote next (including atomic cross-season pointer swap; defer heavy prune/network off frame 0)
                            val promotedSeason=next.nextSeasonDetail
                            val crossedSeason=promotedSeason!=null && detail?.series?.id!=promotedSeason.series.id
                            if(crossedSeason) {
                                val nextSeason=promotedSeason!!
                                val retainedCollection=currentCollection?.takeIf { it.containsSeries(nextSeason.series.id) }
                                cancelRelatedLoad()
                                detail=nextSeason
                                nextSeasonDetail=null
                                pendingDetail=nextSeason.series
                                currentCollection=retainedCollection ?: library.seasonCollection(nextSeason.series.id)
                                library.setWatched(nextSeason.series.id,false)
                                pendingCrossSeasonPrune=true
                                pendingCrossSeasonDetail=nextSeason
                                if(auto && !sleepTriggered) {
                                    val epInfo=if(nextSeason.episodes.isNotEmpty()) "（共 ${nextSeason.episodes.size} 集）" else ""
                                    Toast.makeText(this@MainActivity,"自动连播下一季：${nextSeason.series.title}$epInfo",Toast.LENGTH_SHORT).show()
                                }
                            }

                            // 4. Update active playback state & reset dropped-frame watchdog counters
                            activeEntry=next
                            episodeIndex=next.episodeIndex
                            group=episodeIndex/20
                            video=next.remote
                            quality=next.remote.info.quality
                            activeDurationMs=created.duration.takeIf { it>0L && it!=C.TIME_UNSET } ?: 0L
                            playbackReady=true
                            readySince=android.os.SystemClock.elapsedRealtime()
                            startPosition=0L
                            capturedOutgoingPosMs=0L
                            prefetchAttempts=0; prefetchAttemptAt=0L
                            prewarmedProfileKey=""
                            droppedWindowStartMs=0L; droppedFramesInWindow=0; consecutiveDropWindows=0
                            enhanceWatchdogGraceUntilMs=readySince+3_000L
                            activeEnhanceController?.update(effectiveEnhanceMode(),currentPlaybackContentType())
                            firstReadyLogged=true; firstFrameLogged=true
                            cancelCachePrefetch(); cancelDeferredBuffering()

                            // 5. Defer REASON_AUTO preloadManager.remove(item) by 450ms off frame 0;
                            // on REASON_SEEK keep playbackLooper FIFO barrier past MSG_SEEK_TO so samples are never discarded.
                            next.preloadItem?.let { item ->
                                if(auto) {
                                    pendingPreloadRemoves+=item
                                    next.preloadItem=null
                                    if(preloadCompletedItem==item) preloadCompletedItem=null
                                } else {
                                    try {
                                        created.createMessage { _,_ ->
                                            main.post {
                                                if(next.preloadItem==item) {
                                                    preloadManager?.remove(item)
                                                    next.preloadItem=null
                                                    if(preloadCompletedItem==item) preloadCompletedItem=null
                                                }
                                            }
                                        }.setLooper(created.playbackLooper).send()
                                    } catch(_: Exception) {
                                        preloadManager?.remove(item)
                                        next.preloadItem=null
                                        if(preloadCompletedItem==item) preloadCompletedItem=null
                                    }
                                }
                            }

                            // 6. Cancel stale pending prefetch synchronously; defer playlist pruning & MediaSession IPC by 450ms
                            cancelStalePendingPrefetch(created)

                            // 7. Minimal frame-0 UI / Danmaku update (no invalidatePage, artwork.cancelPage, removeMediaItems, or Binder IPC)
                            detail?.let { curDetail -> playbackTitle.text="${curDetail.series.title}  ·  第 ${episodeIndex+1} 集" }
                            if(hud.visibility==View.VISIBLE) updatePlaybackText()
                            danmaku.notifyPlayerStateChanged(discontinuity=true)
                            android.util.Log.i("HongguoTV","Gapless transition episode=${episodeIndex+1} reason=$reason crossSeason=$crossedSeason playlistSize=${created.mediaItemCount}")

                            if(sleepTriggered) {
                                flushPendingTransitionSave()
                                created.pause()
                                stopForSleep(save=false)
                                scheduleDeferredTransitionCleanup(instanceGen)
                                return
                            }

                            // 8. Defer non-urgent cleanup by 450ms, re-sync playlist policy, and schedule early N+2 prefetch
                            scheduleDeferredTransitionCleanup(instanceGen)
                            syncQueuedNextWithPolicy()
                            maybePrefetch()
                            scheduleEarlyPrefetch()
                        }
                        override fun onPlaybackStateChanged(state: Int) {
                            if(!active()) return
                            if(state==Player.STATE_BUFFERING) {
                                scheduleDeferredBuffering()
                            } else {
                                cancelDeferredBuffering()
                            }
                            if(state==Player.STATE_READY) {
                                if(!created.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                                    playerFailure(PlaybackException("资源没有可解码的视频轨道",null,PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
                                    return
                                }
                                activeDurationMs=created.duration.takeIf { it>0L && it!=C.TIME_UNSET } ?: activeDurationMs
                                playbackReady=true
                                activeEntry?.preloadItem?.let { item ->
                                    preloadManager?.remove(item)
                                    activeEntry?.preloadItem=null
                                    if(preloadCompletedItem==item) preloadCompletedItem=null
                                }
                                if(!firstReadyLogged) {
                                    firstReadyLogged=true
                                    readySince=android.os.SystemClock.elapsedRealtime()
                                    android.util.Log.i("HongguoTV","Playback ready episode=${episodeIndex+1} preloaded=$currentLoadPrefetched reused=$currentLoadReused elapsedMs=${readySince-currentLoadStartedAt}")
                                    if(!created.playWhenReady) showHud()
                                }
                                if(hud.visibility==View.VISIBLE) updatePlaybackText()
                                if(created.isPlaying) {
                                    maybePrefetch()
                                    scheduleEarlyPrefetch()
                                    triggerProfilePrewarm()
                                } else if(created.playWhenReady) {
                                    scheduleEarlyPrefetch()
                                    triggerProfilePrewarm()
                                }
                            }
                            syncMediaSession()
                            danmaku.notifyPlayerStateChanged()
                            if(state==Player.STATE_ENDED) {
                                saveProgress(true)
                                val curData=detail
                                if(sleepTimer.episodeEnded()) stopForSleep(save=false)
                                else if(foreground && requestedAutoplay && !pausedForLifecycle && library.autoNext && curData!=null && episodeIndex<curData.episodes.lastIndex) playEpisode(episodeIndex+1,skipSave=true)
                                else if(foreground && requestedAutoplay && !pausedForLifecycle && library.autoNext && curData!=null) {
                                    val nextSeason=nextSeasonFor(curData.series)
                                    if(nextSeason!=null) {
                                        val epInfo=if(nextSeason.episodeCount>0) "（共 ${nextSeason.episodeCount} 集）" else ""
                                        Toast.makeText(this@MainActivity,"自动连播下一季：${nextSeason.series.title}$epInfo",Toast.LENGTH_SHORT).show()
                                        switchSeasonInPlayer(nextSeason.series,autoAdvance=true)
                                    } else {
                                        requestedAutoplay=false; created.pause(); playbackText.text="本集已结束"; showPanel()
                                    }
                                }
                                else { requestedAutoplay=false; created.pause(); playbackText.text="本集已结束"; showPanel() }
                            }
                        }
                        override fun onTimelineChanged(timeline: Timeline,reason: Int) {
                            if(active()) {
                                created.duration.takeIf { it>0L && it!=C.TIME_UNSET }?.let { activeDurationMs=it }
                                if(hud.visibility==View.VISIBLE) updatePlaybackText()
                                syncMediaSession()
                            }
                        }
                        override fun onRenderedFirstFrame() {
                            if(active() && !firstFrameLogged) {
                                firstFrameLogged=true
                                android.util.Log.i("HongguoTV","Playback first frame episode=${episodeIndex+1} preloaded=$currentLoadPrefetched media3Source=$currentLoadMedia3Source reused=$currentLoadReused elapsedMs=${android.os.SystemClock.elapsedRealtime()-currentLoadStartedAt}")
                            }
                        }
                        override fun onIsPlayingChanged(playing: Boolean) { if(active()) { if(hud.visibility==View.VISIBLE) showHud(); syncMediaSession(); danmaku.notifyPlayerStateChanged() } }
                        override fun onPlaybackParametersChanged(parameters: PlaybackParameters) { if(active()) { syncMediaSession(); danmaku.notifyPlayerStateChanged() } }
                        override fun onPlayerError(error: PlaybackException) {
                            if(!alive()) return
                            val failedEntry=created.currentMediaItem?.localConfiguration?.tag as? QueuedEntry
                            if(failedEntry!=null && failedEntry!==activeEntry) {
                                flushPendingTransitionSave()
                                val prev=activeEntry
                                if(prev!=null && playbackReady) {
                                    val outDetail=detail
                                    if(outDetail!=null && outDetail.series.id==prev.seriesId && prev.episodeIndex in outDetail.episodes.indices) {
                                        val dur=activeDurationMs.coerceAtLeast(0L)
                                        val pos=capturedOutgoingPosMs.coerceAtLeast(0L)
                                        library.save(WatchProgress(outDetail.series,prev.episodeId,prev.episodeIndex,pos,dur,false,System.currentTimeMillis()))
                                        lastSaved=android.os.SystemClock.elapsedRealtime()
                                    }
                                }
                                playbackReady=false
                                startPosition=0L
                                activeDurationMs=0L
                                capturedOutgoingPosMs=0L
                                val promotedSeason=failedEntry.nextSeasonDetail
                                if(promotedSeason!=null && detail?.series?.id!=promotedSeason.series.id) {
                                    val retainedCollection=currentCollection?.takeIf { it.containsSeries(promotedSeason.series.id) }
                                    cancelRelatedLoad()
                                    detail=promotedSeason
                                    nextSeasonDetail=null
                                    pendingDetail=promotedSeason.series
                                    currentCollection=retainedCollection ?: library.seasonCollection(promotedSeason.series.id)
                                }
                                activeEntry=failedEntry
                                episodeIndex=failedEntry.episodeIndex
                                group=episodeIndex/20
                                video=failedEntry.remote
                                quality=failedEntry.remote.info.quality
                                detail?.let { curDetail -> playbackTitle.text="${curDetail.series.title}  ·  第 ${episodeIndex+1} 集" }
                            }
                            if(activeEntry!=null) playerFailure(error)
                        }
                    }
                    playerListener=listener; created.addListener(listener)
                }
            }
            attachedPlayer=p
            p.setPlaybackSpeed(library.playbackSpeed)
            val existingTagged=(prefetchedItem?.localConfiguration?.tag as? QueuedEntry)?.takeIf {
                it.seriesId==data.series.id && it.episodeId==requestedId && it.episodeIndex==episodeIndex && it.remote===remote
            }
            val entry=existingTagged ?: QueuedEntry(
                seriesId=data.series.id,
                episodeId=requestedId,
                episodeIndex=episodeIndex,
                quality=maxQuality,
                remote=remote,
                preloadItem=prefetchedItem,
            )
            if(prefetchedItem!=null) entry.preloadItem=prefetchedItem
            synchronized(videoCloseLock) { ownedVideos.add(remote) }
            activeEntry=entry; video=remote; quality=remote.info.quality
            activeDurationMs=0L; capturedOutgoingPosMs=0L
            currentLoadStartedAt=playbackStarted; currentLoadPrefetched=prefetched
            currentLoadMedia3Source=prefetchedSource!=null; currentLoadReused=reuse
            firstReadyLogged=false; firstFrameLogged=false
            if(hud.visibility==View.VISIBLE) updatePlaybackText()
            val source=prefetchedSource ?: run {
                val item=videoItem(requestedId).buildUpon().setTag(entry).build()
                videoSource(remote,item)
            }
            droppedWindowStartMs=0L; droppedFramesInWindow=0; consecutiveDropWindows=0
            enhanceWatchdogGraceUntilMs=android.os.SystemClock.elapsedRealtime()+3_000L
            p.setMediaSource(source,position.coerceAtLeast(0))
            p.prepare()
            p.playWhenReady=foreground && requestedAutoplay && !pausedForLifecycle && episodePanel==null
        } finally {
            stalePreloadItems.forEach { preloadManager?.remove(it) }
            outgoingVideos.forEach { old ->
                if(old!==remote) {
                    val live=attachedPlayer ?: player
                    if(live!=null) retirePlaylistVideo(live,old) else closeVideoAsync(old)
                }
            }
        }
    }
    private fun playbackCacheKey(id: String,quality: Int)="$id:$quality"
    private fun videoItem(id: String)=MediaItem.Builder().setMediaId(id).setUri("hongguotv://episode/$id").setMimeType(MimeTypes.VIDEO_MP4).build()
    private fun preloadItem(id: String,key: String,ticket: Long)=videoItem(id).buildUpon().setTag(PreloadOwner(key,ticket)).build()
    private fun videoSource(remote: RemoteVideo,id: String)=videoSource(remote,videoItem(id))
    private fun videoSource(remote: RemoteVideo,item: MediaItem)=ProgressiveMediaSource.Factory({ VideoDataSource(remote) },mp4ExtractorsFactory).createMediaSource(item)
    private fun cancelCachePrefetch(resetCompleted: Boolean=true,sync: Boolean=false) {
        if(sync) cachePrefetchScope?.cancel() else cachePrefetchScope?.cancelAsync(io)
        cachePrefetchScope=null
        cachePrefetchJob?.cancel(true); cachePrefetchJob=null
        cachePrefetchKey=""
        if(resetCompleted) cacheCompleteKey=""
    }
    private fun maybeCacheAhead() {
        val p=player ?: return; val remote=video ?: return
        if(!foreground || screen!="player" || !p.isPlaying || !playbackReady || playError || sleepStopped) return
        if(playbackCache.maxBytes()<=0L || networkMetered() || !networkAvailable()) return
        if(cachePrefetchJob?.isDone==false) return
        val data=detail ?: return; if(episodeIndex !in data.episodes.indices || remote.total<=0L) return
        val key=playbackCacheKey(data.episodes[episodeIndex],decoderFallbackQuality ?: library.maxQuality)
        if(cacheCompleteKey==key) return
        // Wait until ExoPlayer's own 15-45s playback buffer is healthy so background warming never
        // races with active decoding/buffering or creates duplicate downloads of initial segments.
        val pos=p.currentPosition; val dur=p.duration
        val bufferAhead=p.bufferedPosition-pos
        val nearFileEnd=dur>0L && p.bufferedPosition>=dur-1_500L
        if(pos<8_000L || (bufferAhead<14_000L && !nearFileEnd)) return
        val scope=RequestScope()
        cachePrefetchScope=scope; cachePrefetchKey=key
        cachePrefetchJob=cachePrefetchWorker.submit {
            try {
                val finished=scope.run { remote.warmAhead(cachePrefetchHttp,maxBytes=4L*1024*1024,paceMs=45L) }
                if(finished) cacheCompleteKey=key
            } catch(error: Exception) {
                if(!error.message.orEmpty().contains("取消",ignoreCase=true)) android.util.Log.w("HongguoTV","Playback cache prefetch skipped",error)
            } finally {
                main.post { if(cachePrefetchScope===scope) { cachePrefetchScope=null; cachePrefetchJob=null; cachePrefetchKey="" } }
            }
        }
    }
    private fun cancelStalePendingPrefetch(p: ExoPlayer) {
        val hasPending=prefetchJob?.isDone==false || profilePrewarmJob?.isDone==false ||
            prefetchedFor.isNotEmpty() || prefetchMediaItem!=null || preloadCompletedItem!=null
        if(!hasPending) return
        val nextTarget=resolveNextTarget()
        val expectedKey=nextTarget?.let { "${it.episodeId}:${it.quality}" } ?: ""
        val cur=p.currentMediaItemIndex
        val alreadyQueued=nextTarget!=null && cur>=0 && cur+1<p.mediaItemCount &&
            (p.getMediaItemAt(cur+1).localConfiguration?.tag as? QueuedEntry)?.let {
                it.seriesId==nextTarget.seriesId && it.episodeId==nextTarget.episodeId && it.quality==nextTarget.quality
            }==true
        val pendingMatches=expectedKey.isNotEmpty() && prefetchedFor==expectedKey &&
            (prefetchMediaItem==null || prefetchMediaItem?.mediaId==nextTarget?.episodeId)
        if(!alreadyQueued && pendingMatches) return
        val activeItem=activeEntry?.preloadItem
        prefetchMediaItem?.takeIf { it!=activeItem }?.let { preloadManager?.remove(it) }
        preloadCompletedItem?.takeIf { it!=activeItem && it!=prefetchMediaItem }?.let { preloadManager?.remove(it) }
        prefetchScope?.cancelAsync(io); prefetchScope=null
        profilePrewarmScope?.cancelAsync(io); profilePrewarmScope=null
        prefetchJob?.cancel(true); prefetchJob=null
        profilePrewarmJob?.cancel(true); profilePrewarmJob=null
        preparedNext.clear()
        prefetchedFor=""; prefetchMediaItem=null; preloadCompletedItem=null
    }
    private fun cancelPrefetch(keepMediaSource: Boolean=false)=cancelPrefetch(keepMediaSource,sync=false)
    private fun cancelPrefetch(keepMediaSource: Boolean,sync: Boolean) {
        if(!keepMediaSource) {
            player?.let { p ->
                val cur=p.currentMediaItemIndex
                if(cur>=0 && cur+1<p.mediaItemCount) {
                    trimPlaylistRange(p,cur+1,p.mediaItemCount,parkNext=false)
                }
            }
            val activeItem=activeEntry?.preloadItem
            if(activeItem==null && pendingPreloadRemoves.isEmpty()) {
                preloadManager?.reset()
            } else {
                val protectedItems=HashSet<MediaItem>(pendingPreloadRemoves.size+1).apply {
                    activeItem?.let { add(it) }
                    addAll(pendingPreloadRemoves)
                }
                prefetchMediaItem?.takeIf { it !in protectedItems }?.let { preloadManager?.remove(it) }
                preloadCompletedItem?.takeIf { it !in protectedItems && it!=prefetchMediaItem }?.let { preloadManager?.remove(it) }
            }
        }
        if(sync) {
            prefetchScope?.cancel()
            profilePrewarmScope?.cancel()
        } else {
            prefetchScope?.cancelAsync(io)
            profilePrewarmScope?.cancelAsync(io)
        }
        prefetchScope=null; profilePrewarmScope=null
        preparedNext.clear(); prefetchJob?.cancel(true); prefetchJob=null
        profilePrewarmJob?.cancel(true); profilePrewarmJob=null
        prefetchedFor=""; prefetchMediaItem=null; preloadCompletedItem=null
    }
    private fun maybePrefetch() {
        maybeCacheAhead()
        val p=player ?: return; val data=detail ?: return
        if(!foreground || !p.isPlaying || playError || sleepStopped || switchingSeason) return
        if(episodeIndex>=data.episodes.lastIndex-1) {
            nextSeasonFor(data.series)?.let { nextWork ->
                if(nextSeasonDetail?.series?.id!=nextWork.series.id) {
                    prewarmNextSeasonDetail(data.series.id,nextWork.series)
                }
            }
        }
        val target=resolveNextTarget() ?: return
        val curIdx=p.currentMediaItemIndex
        val alreadyQueued=curIdx>=0 && curIdx+1<p.mediaItemCount &&
            (p.getMediaItemAt(curIdx+1).localConfiguration?.tag as? QueuedEntry)?.let {
                it.seriesId==target.seriesId && it.episodeId==target.episodeId && it.quality==target.quality
            }==true
        if(alreadyQueued) return
        val key="${target.episodeId}:${target.quality}"
        if(prefetchedFor==key && synchronized(videoCloseLock) { pendingCloseVideos.isNotEmpty() }) return
        if(preparedNext.isFresh(key)) {
            if(canAutoAdvanceNext() && (prefetchMediaItem==null || preloadCompletedItem==prefetchMediaItem)) {
                syncQueuedNextWithPolicy()
            }
            return
        }
        val now=android.os.SystemClock.elapsedRealtime()
        val elapsedSinceReady=if(readySince>0L) (now-readySince).coerceAtLeast(0L) else 0L
        val speed=p.playbackParameters.speed
        val earlyReady=PrefetchPolicy.readyForEarlyPrefetch(
            positionMs=p.currentPosition,
            durationMs=p.duration,
            bufferedMs=p.bufferedPosition,
            elapsedSinceReadyMs=elapsedSinceReady,
            speed=speed,
        )
        val canStartPrefetch=earlyReady &&
            prefetchJob?.isDone!=false &&
            readySince!=0L &&
            prefetchAttempts<3 && (prefetchAttempts==0 || now-prefetchAttemptAt>=5_000) &&
            !networkCellular() && networkAvailable()
        if(!canStartPrefetch && readySince>0L && elapsedSinceReady>=800L && prewarmedProfileKey!=key &&
            !networkCellular() && networkAvailable()
        ) {
            prewarmedProfileKey=key
            triggerProfilePrewarm()
        }
        if(!canStartPrefetch) return
        cancelPrefetch(); prefetchedFor=key; prefetchAttemptAt=now; prefetchAttempts++
        val ticket=preparedNext.begin(key)
        val instanceGen=playerGeneration
        val currentEpId=activeEntry?.episodeId
        val scope=RequestScope(); prefetchScope=scope
        prefetchJob=prefetchWorker.submit {
            var remote: RemoteVideo?=null
            try {
                val prepared=scope.run {
                    RemoteVideo(
                        repository.http,
                        prefetchRepository.stream(target.episodeId,target.quality),
                        playbackCache,
                        playbackCacheKey(target.episodeId,target.quality),
                        refreshStream={ repository.stream(target.episodeId,target.quality) },
                    ).also { remote=it; it.warm(prefetchHttp) }
                }
                if(preparedNext.complete(ticket,key,prepared)) main.post {
                    if(foreground && player===p && instanceGen==playerGeneration && screen=="player" &&
                        activeEntry?.episodeId==currentEpId && prefetchedFor==key && preparedNext.isFresh(ticket,key)
                    ) {
                        preloadManager?.apply {
                            val entry=QueuedEntry(
                                seriesId=target.seriesId,
                                episodeId=target.episodeId,
                                episodeIndex=target.episodeIndex,
                                quality=target.quality,
                                remote=prepared,
                                nextSeasonDetail=target.nextSeasonDetail,
                                preloadKey=key,
                                preloadTicket=ticket,
                            )
                            val item=videoItem(target.episodeId).buildUpon().setTag(entry).build()
                            entry.preloadItem=item
                            prefetchMediaItem=item
                            preloadCompletedItem=null
                            add(videoSource(prepared,item),episodeIndex+1)
                            setCurrentPlayingIndex(episodeIndex)
                            invalidate()
                        }
                        android.util.Log.i("HongguoTV","Next episode prepared early; Media3 sample preload started id=${target.episodeId}")
                    }
                }
            } catch(_: Exception) { remote?.let(::closeVideoAsync) }
        }
    }
    private fun networkCellular(): Boolean = if(networkRegistered) cachedNetCellular else connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)==true
    private fun networkMetered(): Boolean = if(networkRegistered) cachedNetMetered else connectivity.isActiveNetworkMetered
    private fun networkAvailable(): Boolean = if(networkRegistered) cachedNetOnline else connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
    private fun currentPosition(): Long = pendingSeek ?: player?.currentPosition?.takeIf { playbackReady } ?: startPosition
    private fun cancelRecovery() { main.removeCallbacks(retryRunnable); retryPending=false; autoRecovery=false }
    private fun scheduleRecovery() {
        if(!foreground || !playError || !autoRecovery || retryPending) return
        if(!recovery.remaining) { autoRecovery=false; playbackText.text="已自动重试 3 次，仍无法播放。可手动重试或切换清晰度。"; return }
        if(!networkAvailable()) { playbackText.text="网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}"; return }
        val delay=recovery.delayMillis ?: return
        playbackText.text="${if(retryAutoplay) "准备恢复播放" else "准备恢复暂停位置"} · ${delay/1000f} 秒后重试 ${recovery.attempts+1}/3 · ${formatTime(retryPosition)}"
        retryPending=true; main.postDelayed(retryRunnable,delay)
    }
    private fun playerFailure(problem: Throwable) {
        retryPosition=currentPosition().coerceAtLeast(0); retryAutoplay=requestedAutoplay && !sleepStopped
        saveProgress(); cancelPendingSeek(); cancelDeferredBuffering(); cancelRecovery(); cancelPrefetch(); cancelCachePrefetch()
        val effectFailure=problem is PlaybackException && (problem.errorCode==7000 || problem.errorCode==7001)
        if(effectFailure && effectiveEnhanceMode()!=VideoEnhanceMode.OFF && foreground && !sleepStopped) {
            enhanceSessionFallback=VideoEnhanceMode.OFF
            android.util.Log.w("HongguoTV","Video effect failure (${problem.errorCodeName}); falling back to zero-copy OFF")
            Toast.makeText(this,"画质增强在当前设备上异常，已自动切回原画直出",Toast.LENGTH_LONG).show()
            rebuildPlayerInPlace(retryPosition,retryAutoplay,preserveDecoderFallback=true)
            return
        }
        val decoding=problem is PlaybackException && problem.errorCode in 3000..4999
        if(decoding && decoderFallbackQuality==null && foreground && !sleepStopped) {
            val currentCap=library.maxQuality
            val fallback=PlaybackQuality.options.filter { it<currentCap }.maxOrNull()
            if(fallback!=null) {
                decoderFallbackQuality=fallback
                android.util.Log.w("HongguoTV","Decoder failure (${problem.errorCodeName}); stepping down once to ${fallback}P")
                Toast.makeText(this,"当前清晰度硬解失败，已自动切换 ${fallback}P",Toast.LENGTH_LONG).show()
                playEpisode(episodeIndex,retryPosition,retryAutoplay,recovering=true)
                return
            }
        }
        if(decoding && !decoderFallbackSoftware && effectiveDecoderMode()!=DecoderMode.SOFTWARE_COMPAT && foreground && !sleepStopped) {
            decoderFallbackSoftware=true
            android.util.Log.w("HongguoTV","Hardware decoder failure (${problem.errorCodeName}); falling back to software decoder")
            Toast.makeText(this,"当前设备硬解异常，已自动切换兼容软解",Toast.LENGTH_LONG).show()
            rebuildPlayerInPlace(retryPosition,retryAutoplay,preserveDecoderFallback=true)
            return
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playError=true; player?.pause(); progressBar.visibility=View.GONE; hud.visibility=View.VISIBLE; controls.removeAllViews(); controls.visibility=View.VISIBLE; panel=true
        val retryable=if(problem is PlaybackException) problem.errorCode in 2000..2999 || problem.errorCode==PlaybackException.ERROR_CODE_TIMEOUT else problem is java.io.IOException && !(problem is ProviderPlaybackException && problem.sourceCode==110001)
        playbackText.text=if(problem is ProviderPlaybackException) "${problem.message} · 可返回选剧或稍后重试。" else if(decoding) "电视无法解码当前视频，可尝试更低清晰度。" else "播放失败，可重试或切换清晰度。"
        val actions=row(); controls.addView(actions)
        addButton(actions,"立即重试") { playEpisode(episodeIndex,retryPosition,retryAutoplay) }.requestFocus()
        if(problem is ProviderPlaybackException) addButton(actions,"返回详情") { returnToDetail() }
        else {
            val lower=PlaybackQuality.options.filter { it<(decoderFallbackQuality ?: library.maxQuality) }.maxOrNull() ?: 720
            addButton(actions,"尝试 ${lower}P") { library.maxQuality=lower; decoderFallbackQuality=null; playEpisode(episodeIndex,retryPosition,retryAutoplay) }
            addButton(actions,"返回选集") { returnToDetail(true) }
        }
        if(retryable && !sleepStopped) {
            addButton(controls,"停止自动重试") { cancelRecovery(); playbackText.text="自动重试已停止，观看位置已保留。" }
            autoRecovery=true; scheduleRecovery()
        }
        android.util.Log.w("HongguoTV","Playback failure: ${problem.javaClass.simpleName}"+(if(problem is PlaybackException) " code=${problem.errorCodeName}" else if(problem is ProviderPlaybackException) " sourceCode=${problem.sourceCode}" else ""))
    }
    private fun hidePlaybackOverlay() {
        main.removeCallbacks(hideHud)
        panel=false; controls.visibility=View.GONE; controls.clearFocus(); hud.visibility=View.GONE
    }
    private fun showHud() {
        if(screen!="player") return
        hud.visibility=View.VISIBLE; updatePlaybackText(); main.removeCallbacks(hideHud)
        if(!panel && player?.isPlaying==true) main.postDelayed(hideHud,4500)
    }
    private fun formatCodecLabel(raw: String): String = when(raw.lowercase()) {
        "bytevc1","h265","hevc" -> "HEVC"
        "bytevc2","h266","vvc" -> "VVC"
        "h264","avc" -> "AVC"
        "av1" -> "AV1"
        else -> raw.uppercase()
    }
    private fun formatBitrateLabel(bps: Int): String =
        if(bps>=1_000_000) String.format(java.util.Locale.US,"%.1fMbps",bps/1_000_000.0)
        else if(bps>0) "${bps/1000}Kbps"
        else ""
    private fun updatePlaybackText() {
        transportPlay?.text=if(player?.playWhenReady==true) "暂停" else "播放"
        sleepButton?.text="定时 ${sleepTimer.label()}"
        if(screen!="player" || playError) return
        if(sleepStopped) { playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"; return }
        if(!playbackReady) { playbackText.text=(if(!requestedAutoplay) "准备后保持暂停 · " else "")+if(video==null) "正在获取播放地址…" else "正在缓冲…"; return }
        val p=player ?: return
        val duration=p.duration.coerceAtLeast(0); val position=pendingSeek ?: p.currentPosition
        val state=when {
            pendingSeek!=null -> if(pendingSeekDirection<0) "快退至" else "快进至"
            p.playbackState==Player.STATE_BUFFERING -> "缓冲中"
            p.playbackState==Player.STATE_ENDED -> "本集已结束"
            !p.playWhenReady -> "已暂停"
            else -> "正在播放"
        }
        val info=video?.info
        val codecTag=info?.codec?.takeIf { it.isNotBlank() }?.let(::formatCodecLabel).orEmpty()
        val bitrateTag=info?.bitrate?.takeIf { it>0 }?.let(::formatBitrateLabel).orEmpty()
        val decTag=activeDecoderLabel.ifBlank { if(effectiveDecoderMode()==DecoderMode.SOFTWARE_COMPAT) "软解" else "" }
        val enhTag=effectiveEnhanceMode().takeIf { it!=VideoEnhanceMode.OFF }?.shortLabel.orEmpty()
        val diag=listOf(quality,codecTag,bitrateTag,decTag,enhTag,PlaybackSpeed.label(p.playbackParameters.speed))
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        playbackText.text="$state  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $diag"+(if(sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else "")
        progressBar.progress=if(duration>0) (position*1000/duration).toInt().coerceIn(0,1000) else 0
        progressBar.secondaryProgress=if(duration>0) (p.bufferedPosition.coerceAtLeast(0)*1000/duration).toInt().coerceIn(0,1000) else 0
    }
    private fun requestPlayback(play: Boolean) {
        if(switchingSeason) return
        requestedAutoplay=play; pausedForLifecycle=!play
        if(play) sleepStopped=false
        if(!play) { player?.pause(); retryAutoplay=false; saveProgress() }
        else if(playError) { if(episodePanel==null) playEpisode(episodeIndex,retryPosition,true); return }
        else if(episodePanel==null) { if(player?.playbackState==Player.STATE_ENDED) player?.seekTo(0); player?.play(); syncQueuedNextWithPolicy() }
        if(!play || episodePanel!=null) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHud(); updatePlaybackText(); syncMediaSession(); if(panel && episodePanel==null) showPanel()
    }
    private fun togglePlayback()=requestPlayback(!(if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay))
    private fun seekTo(position: Long) {
        if(switchingSeason || episodePanel!=null) return
        val p=player ?: return; if(!playbackReady || p.duration<=0) return
        cancelPendingSeek()
        enhanceWatchdogGraceUntilMs=android.os.SystemClock.elapsedRealtime()+3_000L
        p.seekTo(position.coerceIn(0,(p.duration-500).coerceAtLeast(0))); danmaku.notifyPlayerStateChanged(discontinuity=true); updatePlaybackText(); syncMediaSession(); showHud()
    }
    private fun skipEpisode(direction: Int) {
        if(!foreground || screen!="player" || switchingSeason || episodePanel!=null) return
        val data=detail ?: return
        val target=episodeIndex+direction
        if(target !in data.episodes.indices) return
        val p=player
        if(p!=null && !playError) {
            val cur=p.currentMediaItemIndex
            val targetIdx=cur+direction
            val expectedQuality=decoderFallbackQuality ?: library.maxQuality
            if(cur>=0 && targetIdx in 0 until p.mediaItemCount) {
                val entry=p.getMediaItemAt(targetIdx).localConfiguration?.tag as? QueuedEntry
                if(entry!=null &&
                    entry.seriesId==data.series.id &&
                    entry.episodeIndex==target &&
                    entry.episodeId==data.episodes[target] &&
                    entry.quality==expectedQuality
                ) {
                    cancelPendingSeek(); cancelRecovery()
                    if(sleepStopped) {
                        sleepStopped=false; requestedAutoplay=true; pausedForLifecycle=false
                    }
                    if(requestedAutoplay && !pausedForLifecycle && episodePanel==null && !sleepStopped) {
                        if(panel) hidePlaybackOverlay()
                        if(direction>0) p.seekToNextMediaItem() else p.seekToPreviousMediaItem()
                        p.play()
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        if(direction>0) p.seekToNextMediaItem() else p.seekToPreviousMediaItem()
                        showHud()
                    }
                    return
                }
            }
            if(direction>0 && cur>=0 && cur+1>=p.mediaItemCount) {
                val targetEpId=data.episodes[target]
                val key="$targetEpId:$expectedQuality"
                val claimed=preparedNext.take(key)
                if(claimed!=null) {
                    cancelPendingSeek(); cancelRecovery()
                    if(p.mediaItemCount>=3) {
                        if(deferredTransitionGen!=-1) flushDeferredTransitionCleanup()
                        else if(cur>1) trimPlaylistRange(p,0,cur-1,parkNext=false)
                    }
                    val pendingItem=prefetchMediaItem
                    val pendingEntry=pendingItem?.localConfiguration?.tag as? QueuedEntry
                    val preloadedSource=if(pendingItem!=null && pendingItem.mediaId==targetEpId && pendingEntry?.remote===claimed) {
                        preloadManager?.getMediaSource(pendingItem)
                    } else null
                    val source=if(preloadedSource!=null && pendingEntry!=null) {
                        pendingEntry.preloadItem=pendingItem
                        preloadedSource
                    } else {
                        if(pendingItem!=null && pendingItem!=activeEntry?.preloadItem) {
                            preloadManager?.remove(pendingItem)
                        }
                        val freshEntry=QueuedEntry(data.series.id,targetEpId,target,expectedQuality,claimed)
                        val freshItem=videoItem(targetEpId).buildUpon().setTag(freshEntry).build()
                        videoSource(claimed,freshItem)
                    }
                    synchronized(videoCloseLock) { ownedVideos.add(claimed) }
                    prefetchMediaItem=null; prefetchedFor=""; preloadCompletedItem=null
                    p.addMediaSource(source)
                    if(sleepStopped) {
                        sleepStopped=false; requestedAutoplay=true; pausedForLifecycle=false
                    }
                    if(requestedAutoplay && !pausedForLifecycle && episodePanel==null && !sleepStopped) {
                        if(panel) hidePlaybackOverlay()
                        p.seekToNextMediaItem()
                        p.play()
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        p.seekToNextMediaItem()
                        showHud()
                    }
                    return
                }
            }
        }
        playEpisode(target)
    }
    private fun syncMediaSession() {
        if(!foreground || screen!="player") { mediaSession.deactivate(); return }
        val data=detail ?: return; val p=player
        val state=when {
            playError -> android.media.session.PlaybackState.STATE_ERROR
            sleepStopped || !requestedAutoplay || (p!=null && !p.playWhenReady) -> android.media.session.PlaybackState.STATE_PAUSED
            p==null || !playbackReady || p.playbackState==Player.STATE_BUFFERING -> android.media.session.PlaybackState.STATE_BUFFERING
            p.playbackState==Player.STATE_ENDED -> android.media.session.PlaybackState.STATE_STOPPED
            p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
            else -> android.media.session.PlaybackState.STATE_PAUSED
        }
        mediaSession.update(data.series.title,episodeIndex,p?.duration?.coerceAtLeast(0) ?: 0,currentPosition(),library.playbackSpeed,state,episodeIndex>0,episodeIndex<data.episodes.lastIndex)
    }
    private fun stopForSleep(save: Boolean=true) {
        sleepStopped=true; requestedAutoplay=false; retryAutoplay=false; pausedForLifecycle=true
        if(save) saveProgress()
        cancelPendingSeek(); cancelDeferredBuffering(); cancelRecovery(); player?.pause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"
        showHud(); if(!playError && episodePanel==null) showPanel(); syncMediaSession()
        Toast.makeText(this,"定时停止已生效",Toast.LENGTH_LONG).show()
    }
    private fun showSleepPicker(anchor: TextView) {
        val labels=listOf("关闭定时停止","15 分钟后","30 分钟后","60 分钟后","90 分钟后","本集播完","再播完 3 集","再播完 5 集")
        tvTools.choose("定时停止 · ${sleepTimer.label()}",labels,anchor,{ choice ->
            when(choice) { 0 -> sleepTimer.cancel(); in 1..4 -> sleepTimer.afterMinutes(listOf(15,30,60,90)[choice-1]); else -> sleepTimer.afterEpisodes(listOf(1,3,5)[choice-5]) }
            syncQueuedNextWithPolicy()
            if(anchor.tag!="playback-settings") anchor.text="定时 ${sleepTimer.label()}"; updatePlaybackText(); showHud()
        })
    }
    private fun frameResizeMode()=when(library.frameMode) {
        VideoFrameMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
    private fun showFramePicker(anchor: TextView,inPlayer: Boolean) {
        tvTools.choose("全局画面模式",listOf("完整画面 · 保留比例与全部内容","等比铺满 · 会裁掉部分画面与字幕","拉伸铺满 · 画面比例会改变"),anchor,{ index ->
            library.frameMode=VideoFrameMode.entries[index]; playerView?.resizeMode=frameResizeMode()
            if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "画面 " else "画面模式  ·  ")+library.frameMode.label
        })
    }
    private fun seek(direction: Int,repeat: Int) {
        if(switchingSeason || episodePanel!=null) return
        val p=player ?: return; if(!playbackReady) return
        val duration=p.duration; if(duration<=0) return
        val step=if(repeat>4) 30000 else 10000
        if(!p.isScrubbingModeEnabled) p.isScrubbingModeEnabled=true
        pendingSeekDirection=direction
        pendingSeek=((pendingSeek ?: p.currentPosition)+direction*step).coerceIn(0,(duration-500).coerceAtLeast(0))
        main.removeCallbacks(seekRunnable); main.postDelayed(seekRunnable,160); updatePlaybackText(); showHud()
    }
    private fun showPanel() {
        if(playError || switchingSeason) return
        panel=true; showHud(); controls.visibility=View.VISIBLE; controls.removeAllViews()
        val transport=row(); controls.addView(transport)
        val play=addButton(transport,if(player?.playWhenReady==true) "暂停" else "播放") { togglePlayback() }.also { transportPlay=it }
        addButton(transport,"上一集") { skipEpisode(-1) }.apply { isEnabled=episodeIndex>0; isFocusable=episodeIndex>0; alpha=if(episodeIndex>0) 1f else .4f }
        addButton(transport,"下一集") { skipEpisode(1) }.apply { val enabled=episodeIndex<(detail?.episodes?.lastIndex ?: 0); isEnabled=enabled; isFocusable=enabled; alpha=if(enabled) 1f else .4f }
        val options=row().apply { setPadding(0,dp(8),0,0) }; controls.addView(options)
        lateinit var episodes: TextView
        episodes=addButton(options,"选集") { showEpisodePanel(episodes) }
        (currentCollection?.takeIf { it.containsSeries(detail?.series?.id.orEmpty()) } ?: detail?.series?.id?.let { library.seasonCollection(it) })?.let { col ->
            lateinit var seasonsBtn: TextView
            seasonsBtn=addButton(options,"换季 (${col.playableCount}季)") { showSeasonPicker(col,seasonsBtn,inPlayer=true) }
        }
        lateinit var danmakuBtn: TextView
        danmakuBtn=addButton(options,"弹幕 ${if(danmaku.enabled) "开" else "关"}") {
            val on=danmaku.toggleEnabled()
            danmakuBtn.text="弹幕 ${if(on) "开" else "关"}"
            showHud()
        }
        lateinit var more: TextView
        more=addButton(options,"播放设置") {
            tvTools.choose("播放设置",listOf("倍速 ${PlaybackSpeed.label(library.playbackSpeed)}","清晰度 ${library.maxQuality}P","画面 ${library.frameMode.label}","解码模式 ${effectiveDecoderMode().label}","画质增强 ${effectiveEnhanceMode().shortLabel}","定时 ${sleepTimer.label()}","弹幕设置 (${if(danmaku.enabled) "开" else "关"})","从头播放"),more,{ choice ->
                main.post {
                    if(screen=="player" && more.isAttachedToWindow) when(choice) {
                        0 -> showSpeedPicker(more)
                        1 -> showQualityPicker(more,true)
                        2 -> showFramePicker(more,true)
                        3 -> showDecoderModePicker(more,true)
                        4 -> showEnhancePicker(more,true)
                        5 -> showSleepPicker(more)
                        6 -> danmaku.showSettings(more,inPlayer=true) { danmakuBtn.text="弹幕 ${if(danmaku.enabled) "开" else "关"}" }
                        7 -> { seekTo(0); hidePanel() }
                    }
                }
            })
        }.apply { tag="playback-settings" }
        play.requestFocus()
    }
    private fun showDecoderModePicker(anchor: TextView,inPlayer: Boolean) {
        val modes=DecoderMode.entries
        val current=library.decoderMode
        val labels=modes.map { "${it.label} · ${it.desc}" }
        val dialog=AlertDialog.Builder(this).setTitle("解码模式（本机生效）")
            .setSingleChoiceItems(labels.toTypedArray(),modes.indexOf(current)) { popup,index ->
                val chosen=modes[index]
                val changed=chosen!=library.decoderMode || decoderFallbackSoftware
                library.decoderMode=chosen
                decoderFallbackSoftware=false
                popup.dismiss()
                if(anchor.tag!="playback-settings") anchor.text="解码模式  ·  ${chosen.label}"
                if(inPlayer && changed) {
                    rebuildPlayerInPlace(currentPosition(),player?.playWhenReady ?: requestedAutoplay,preserveDecoderFallback=false)
                }
            }.setNegativeButton("取消",null).create()
        showTrackedModal(dialog,anchor) {
            if(inPlayer) showHud()
        }
    }
    private fun showEnhancePicker(anchor: TextView,inPlayer: Boolean) {
        val tier=TvDeviceTier.currentTier(this)
        val modes=VideoEnhanceMode.entries
        val currentEff=effectiveEnhanceMode()
        val labels=modes.map { m ->
            val lock=if(m.minTier>tier) "（需更高性能电视）" else ""
            "${m.label}$lock · ${m.desc}"
        }
        val dialog=AlertDialog.Builder(this).setTitle("画质增强 · ${TvDeviceTier.tierLabel(tier)}")
            .setSingleChoiceItems(labels.toTypedArray(),modes.indexOf(currentEff)) { popup,index ->
                val chosen=modes[index]
                if(chosen.minTier>tier) {
                    Toast.makeText(this,"当前电视性能档位暂不支持「${chosen.label}」",Toast.LENGTH_SHORT).show()
                    return@setSingleChoiceItems
                }
                val prevEff=effectiveEnhanceMode()
                library.videoEnhanceMode=chosen
                enhanceSessionFallback=null
                popup.dismiss()
                if(anchor.tag!="playback-settings") anchor.text="画质增强  ·  ${chosen.label}"
                if(inPlayer && chosen!=prevEff) {
                    val wasOff=prevEff==VideoEnhanceMode.OFF
                    val nowOff=chosen==VideoEnhanceMode.OFF
                    if(wasOff!=nowOff) {
                        rebuildPlayerInPlace(currentPosition(),player?.playWhenReady ?: requestedAutoplay,preserveDecoderFallback=true)
                    } else {
                        activeEnhanceController?.update(chosen,currentPlaybackContentType())
                        enhanceWatchdogGraceUntilMs=android.os.SystemClock.elapsedRealtime()+3_000L
                        droppedWindowStartMs=0L; droppedFramesInWindow=0; consecutiveDropWindows=0
                        updatePlaybackText()
                    }
                }
            }.setNegativeButton("取消",null).create()
        showTrackedModal(dialog,anchor) {
            if(inPlayer) showHud()
        }
    }
    private fun showSpeedPicker(anchor: TextView,inPlayer: Boolean=true) {
        if(speedDialog!=null) return
        activeModal?.let { old -> activeModal=null; old.dismiss() }
        val speeds=PlaybackSpeed.options
        val selected=speeds.indexOf(library.playbackSpeed)
        val dialog=AlertDialog.Builder(this).setTitle("全局默认倍速")
            .setSingleChoiceItems(speeds.map(PlaybackSpeed::label).toTypedArray(),selected) { popup,index ->
                library.playbackSpeed=speeds[index]
                if(inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "倍速 " else "默认倍速  ·  ")+PlaybackSpeed.label(library.playbackSpeed)
                if(inPlayer) updatePlaybackText()
                popup.dismiss()
            }.setNegativeButton("取消",null).create()
        speedDialog=dialog
        dialog.setOnDismissListener {
            if(speedDialog===dialog) {
                speedDialog=null
                if(foreground && anchor.isAttachedToWindow) { anchor.requestFocus(); if(inPlayer) showHud() }
            }
        }
        dialog.show()
        tvTools.styleDialog(dialog)
        dialog.listView.setSelection(selected); dialog.listView.requestFocus()
    }
    private fun showQualityPicker(anchor: TextView,inPlayer: Boolean) {
        val options=PlaybackQuality.options
        val dialog=AlertDialog.Builder(this).setTitle("全局默认清晰度")
            .setSingleChoiceItems(options.map { "${it}P" }.toTypedArray(),options.indexOf(library.maxQuality)) { popup,index ->
                val target=options[index]; val changed=library.maxQuality!=target
                library.maxQuality=target; popup.dismiss()
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "清晰度 " else "默认清晰度  ·  ")+"${target}P"
                if(inPlayer && changed) playEpisode(episodeIndex,currentPosition(),player?.playWhenReady ?: requestedAutoplay)
            }.setNegativeButton("取消",null).create()
        showTrackedModal(dialog,anchor) {
            if(inPlayer) showHud()
        }
    }
    private fun showEpisodePanel(anchor: View) {
        if(switchingSeason || playError) return
        val data=detail ?: return
        if(episodePanel!=null) return
        val ticket=generation
        val overlayWasVisible=hud.visibility==View.VISIBLE
        requestedAutoplay=player?.playWhenReady ?: requestedAutoplay
        saveProgress(); cancelPendingSeek()
        player?.pause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        var resumeOnClose=true
        fun restoreAfterModal() {
            if(foreground && generation==ticket && screen=="player" && !switchingSeason && !playError) {
                if(requestedAutoplay && !sleepStopped && !pausedForLifecycle) {
                    player?.play()
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                if(anchor.isAttachedToWindow) anchor.requestFocus()
                if(overlayWasVisible || sleepStopped || !requestedAutoplay) showHud() else hidePlaybackOverlay()
            }
        }
        val col=currentCollection?.takeIf { it.containsSeries(data.series.id) } ?: library.seasonCollection(data.series.id)
        val next=EpisodePanel(this,data.episodes.size,episodeIndex,
            { current,view,located -> tvTools.episodePicker(data.episodes.size,current,view,located) },
            { selected ->
                if(selected==episodeIndex) episodePanel?.dismiss()
                else {
                    resumeOnClose=false
                    val oldPanel=episodePanel; episodePanel=null; oldPanel?.dismiss()
                    if(selected==episodeIndex+1 || selected==episodeIndex-1) {
                        requestedAutoplay=true; pausedForLifecycle=false; sleepStopped=false
                        skipEpisode(selected-episodeIndex)
                    } else playEpisode(selected)
                }
            },
            {
                episodePanel=null
                if(resumeOnClose) restoreAfterModal()
            },
            seasonCount=col?.playableCount ?: 0,
            switchSeason=col?.let { collection ->
                { _ ->
                    // Suppress resumeOnClose BEFORE dismissing EpisodePanel so Season 1 never
                    // spuriously unpauses behind the SeasonPicker dialog!
                    resumeOnClose=false
                    val oldPanel=episodePanel; episodePanel=null; oldPanel?.dismiss()
                    showSeasonPicker(collection,anchor,inPlayer=true) { restoreAfterModal() }
                }
            },
        )
        episodePanel=next; next.show()
    }
    private fun hidePanel() { if(playError) return; panel=false; controls.visibility=View.GONE; controls.clearFocus(); showHud() }
    private fun formatTime(millis: Long): String { val seconds=(millis.coerceAtLeast(0)/1000); return "%02d:%02d".format(seconds/60,seconds%60) }
    private fun saveProgress(completed: Boolean=false) {
        flushPendingTransitionSave()
        val p=player ?: return; val data=detail ?: return; if(!playbackReady || episodeIndex !in data.episodes.indices) return
        val pos=(pendingSeek ?: p.currentPosition).coerceAtLeast(0)
        library.save(WatchProgress(data.series,data.episodes[episodeIndex],episodeIndex,pos,p.duration.coerceAtLeast(0),completed || p.playbackState==Player.STATE_ENDED,System.currentTimeMillis()))
    }
    private fun releasePlayer(preserveDecoderFallback: Boolean=false,syncClose: Boolean=false) {
        switchingSeason=false
        prewarmedProfileKey=""
        if(::account.isInitialized) account.deferPeriodicSync=false
        activeEnhanceController=null; enhanceWatchdogGraceUntilMs=0L
        enhanceSurfaceCapActive=false; enhanceSurfaceLayoutListener=null
        if(!preserveDecoderFallback) decoderFallbackQuality=null
        if(!preserveDecoderFallback) decoderFallbackSoftware=false
        if(::danmaku.isInitialized) danmaku.foreground(false)
        cancelDeferredBuffering(); cancelEarlyPrefetch(); cancelDeferredTransitionCleanup(); cancelRecovery(); cancelCachePrefetch(sync=syncClose); mediaSession.deactivate(); tvTools.close(); dismissModals()
        val oldPanel=episodePanel; episodePanel=null; oldPanel?.dismiss()
        main.removeCallbacks(hideHud); cancelPendingSeek()
        playerGeneration++
        playerAnalyticsListener?.let { player?.removeAnalyticsListener(it) }; playerAnalyticsListener=null
        playerListener?.let { player?.removeListener(it) }; playerListener=null
        activeDecoderLabel=""; droppedWindowStartMs=0L; droppedFramesInWindow=0; consecutiveDropWindows=0
        playerView?.player=null; playerView=null; bufferingIndicator=null
        // Release ExoPlayer synchronously FIRST (halts playbackLooper & all VideoDataSource reads),
        // then release PreloadManager, then close ALL owned/pending/active/prepared RemoteVideos.
        val releasedPlayer=player; player=null
        releasedPlayer?.release()
        preloadManager?.release(); preloadManager=null
        cancelPrefetch(keepMediaSource=true,sync=syncClose)
        val toClose=LinkedHashSet<RemoteVideo>()
        synchronized(videoCloseLock) {
            toClose.addAll(ownedVideos); ownedVideos.clear()
            toClose.addAll(pendingCloseVideos); pendingCloseVideos.clear()
        }
        video?.let { toClose.add(it) }; video=null
        activeEntry?.remote?.let { toClose.add(it) }; activeEntry=null
        activeDurationMs=0L; capturedOutgoingPosMs=0L
        toClose.forEach { remote -> if(syncClose) remote.close() else closeVideoAsync(remote) }
        playbackReady=false; transportPlay=null; sleepButton=null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun returnToDetail(forceDetail: Boolean=false) {
        sleepTimer.cancel(); sleepStopped=false; saveProgress(); library.flush(); invalidatePage(); releasePlayer()
        if(directPlayback && !forceDetail) showCatalog() else { directPlayback=false; showDetail(true) }
    }
    private fun goBack() {
        if(!library.isLoaded) { finish(); return }
        when(screen) {
            "player" -> if(switchingSeason) { pendingDetail=null; switchingSeason=false; returnToDetail() } else if(hud.visibility==View.VISIBLE && !playError) hidePlaybackOverlay() else returnToDetail()
            "detail" -> showCatalog()
            else -> if(collection!=null) { leaveCollection(); showCatalog() } else if(nav.any { it.hasFocus() }) { if(tab!=NavTab.HOME) { switchTab(NavTab.HOME); nav[NavTab.HOME.ordinal].requestFocus() } else finish() } else nav.getOrNull(tab.ordinal)?.requestFocus()
        }
    }
    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed()=goBack()
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if(screen=="player") {
            val key=event.keyCode
            if(key==KeyEvent.KEYCODE_BACK) { if(event.action==KeyEvent.ACTION_UP) goBack(); return true }
            if(key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,KeyEvent.KEYCODE_MEDIA_PLAY,KeyEvent.KEYCODE_MEDIA_PAUSE,KeyEvent.KEYCODE_MEDIA_NEXT,KeyEvent.KEYCODE_MEDIA_PREVIOUS,KeyEvent.KEYCODE_MEDIA_STOP,KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,KeyEvent.KEYCODE_MEDIA_REWIND)) {
                if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) when(key) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> if(episodePanel==null) requestPlayback(true)
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                    KeyEvent.KEYCODE_MEDIA_NEXT -> if(episodePanel==null) skipEpisode(1)
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if(episodePanel==null) skipEpisode(-1)
                    KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if(episodePanel==null) seek(1,0)
                    KeyEvent.KEYCODE_MEDIA_REWIND -> if(episodePanel==null) seek(-1,0)
                    else -> if(episodePanel==null) togglePlayback()
                }
                return true
            }
            if(!panel) {
                if(key in listOf(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_MENU)) {
                    if(event.action==KeyEvent.ACTION_DOWN) when(key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> seek(-1,event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_RIGHT -> seek(1,event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER -> if(event.repeatCount==0) togglePlayback()
                        KeyEvent.KEYCODE_DPAD_DOWN -> if(event.repeatCount==0) showEpisodePanel(hud)
                        KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_MENU -> if(event.repeatCount==0) showPanel()
                        else -> showHud()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        clearCachedCatalogViews()
        if(!library.isLoaded) return
        if(!foreground) { restoreStoppedPage=true; return }
        when(screen) {
            "player" -> if(!switchingSeason) { val position=currentPosition(); val autoplay=player?.playWhenReady==true && !pausedForLifecycle; playEpisode(episodeIndex,position,autoplay) }
            "detail" -> if(detail!=null) showDetail(false)
            else -> showCatalog()
        }
    }
    override fun onResume() {
        super.onResume(); foreground=true; main.removeCallbacks(tick); main.post(tick)
        val wasRestoring=restoreStoppedPage
        if(library.isLoaded && accountReady) {
            reconcileForegroundAfterReady(fromAccountRestore=false)
        } else if(library.isLoaded && restoreStoppedPage) {
            applyPlaybackCacheLimit()
            restoreStoppedScreen()
        } else libraryLoadError?.let(::showLibraryError)
        if(library.isLoaded && screen=="player" && !wasRestoring && !restoreStoppedPage) {
            if(!requestedAutoplay) showHud()
            syncQueuedNextWithPolicy()
            syncMediaSession()
            if(::danmaku.isInitialized) danmaku.foreground(true)
        }
        // Resume updater AFTER view restoration so any permission-return dialog binds to the live view tree.
        updater.resume()
    }
    override fun onPause() {
        updater.pause()
        if(deferredTransitionGen!=-1) flushDeferredTransitionCleanup()
        cancelDelayedFavoriteCheck(); cancelDelayedPrewarm()
        foreground=false; main.removeCallbacks(tick); saveProgress(); cancelPendingSeek(); cancelDeferredBuffering(); cancelEarlyPrefetch(); cancelRecovery(); cancelPrefetch(); cancelCachePrefetch(); mediaSession.deactivate()
        sleepTimer.cancel(); favoriteMonitor.stop(); detailAutoplay=false; requestedAutoplay=false; pausedForLifecycle=true
        if(::danmaku.isInitialized) danmaku.foreground(false)
        player?.pause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        library.flush(); account.requestSync(); super.onPause()
    }
    override fun onStop() {
        restoreStoppedPage=true; generation++; cancelWork(); cancelEarlyPrefetch(); cancelDeferredTransitionCleanup(); cancelDelayedFavoriteCheck(); cancelDelayedPrewarm(); repository.cancelPrewarm(); tvTools.close(); dismissModals()
        if(screen=="player") {
            if(switchingSeason && pendingDetail!=null) {
                // Preserve pending cross-season target across stop/resume instead of reverting to old season.
                releasePlayer()
                screen="detail"; detail=null; directPlayback=true
            } else {
                startPosition=currentPosition(); saveProgress(); releasePlayer()
            }
        }
        artwork.cancelPage(clearMemory=false); library.flush(); super.onStop()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if(::artwork.isInitialized) artwork.trimMemory(level)
        if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            cancelDeferredTransitionCleanup()
            repository.trimMemory()
            player?.let { p ->
                val cur=p.currentMediaItemIndex
                if(cur>=0) {
                    if(cur+1<p.mediaItemCount) trimPlaylistRange(p,cur+1,p.mediaItemCount,parkNext=false)
                    if(cur>0) trimPlaylistRange(p,0,cur,parkNext=false)
                }
            }
            cancelPrefetch()
        }
    }
    override fun onDestroy() {
        generation++; cancelWork(sync=true); cancelRelatedLoad(sync=true); dismissModals()
        if(networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        if(::danmaku.isInitialized) danmaku.destroy()
        favoriteMonitor.destroy(); tvTools.destroy(); updater.destroy(); saveProgress(); releasePlayer(syncClose=true); account.close(); library.close()
        artwork.close(); clearCachedCatalogViews(); mediaSession.release(); main.removeCallbacksAndMessages(null)
        repository.close()
        io.shutdownNow(); prefetchWorker.shutdownNow(); cachePrefetchWorker.shutdownNow()
        Thread({ repository.http.dispatcher.cancelAll(); repository.http.connectionPool.evictAll(); repository.http.dispatcher.executorService.shutdown() },"hongguotv-network-cleanup").start()
        super.onDestroy()
    }
}
