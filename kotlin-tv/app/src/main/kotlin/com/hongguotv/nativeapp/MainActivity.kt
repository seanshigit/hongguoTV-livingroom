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
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import androidx.media3.ui.PlayerView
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
    private val io=Executors.newFixedThreadPool(3)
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
    private data class QueuedEntry(
        val seriesId: String,
        val episodeId: String,
        val episodeIndex: Int,
        val quality: Int,
        val remote: RemoteVideo,
        val nextSeasonDetail: Detail?=null,
        var preloadItem: MediaItem?=null,
        val preloadKey: String="",
        val preloadTicket: Long=-1L,
    )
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
    private val pageSize=20
    private var catalogScroll: ScrollView?=null
    private var catalogBody: LinearLayout?=null
    private var homePosition: HomeScreen.Position?=null
    private var catalogPageKey=""
    private val scrollPositions=mutableMapOf<String,Int>()
    private val catalogCards=linkedMapOf<String,View>()
    private val cardImages=linkedMapOf<String,Pair<ImageView,String>>()
    private var prefetchAttemptAt=0L
    private var prefetchAttempts=0
    private var homeScreen: HomeScreen?=null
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
    private val favoriteBadges=mutableMapOf<String,TextView>()
    private var favoriteStatus: TextView?=null
    private var favoriteCheck: TextView?=null
    private var favoriteFolderButton: TextView?=null
    private var tabAccountButton: TextView?=null
    private var favoriteFolderFilter: String?=null
    private var homeUpdates: TextView?=null
    private val resumeCards=mutableListOf<View>()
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
    private fun refreshNetworkSnapshot(caps: NetworkCapabilities?=null) {
        val resolved=caps ?: runCatching { connectivity.getNetworkCapabilities(connectivity.activeNetwork) }.getOrNull()
        cachedNetOnline=resolved?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
        cachedNetMetered=resolved!=null && !resolved.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
    private val networkCallback=object: ConnectivityManager.NetworkCallback() {
        private fun changed(caps: NetworkCapabilities?=null) {
            refreshNetworkSnapshot(caps)
            main.post { if(networkMetered() || !networkAvailable()) { cancelPrefetch(); cancelCachePrefetch(resetCompleted=false) }; if(foreground && screen=="player" && playError && autoRecovery) scheduleRecovery() }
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
    private var lastSearchPage=1
    private data class CatalogState(val page: Int,val items: List<Series>,val hasMore: Boolean,val ranking: ComicRanking?,val loadedPages: Int=1,val notice: String="",val foundCount: Int=items.size,val totalPages: Int?=null)
    private var committedSearchState: CatalogState?=null
    private var ranking: ComicRanking?=null
    private var rankRefresh: View?=null
    private var rankSubtitle: TextView?=null
    private var selectedRankBoard: RankBoard=CatalogTaxonomy.DEFAULT_COMIC_RANK
    private var rankBoardInitialized=false
    private val lastRankBoardByGroup=mutableMapOf<RankGroup,RankBoard>()
    private val rankPageCache=LinkedHashMap<String,CatalogPage>()
    private val rankGroupButtons=mutableMapOf<RankGroup,TextView>()
    private val rankBoardButtons=mutableMapOf<String,TextView>()
    private var categoryLibrary=CategoryLibrary.COMIC
    private var categoryLibraryInitialized=false
    private var selectedCategorySlug: String?=null
    private var categoryTotalPages: Int?=null
    private val categoryPageCache=LinkedHashMap<String,CatalogPage>()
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
            if(target!=null) p.seekTo(target)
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
        activeModal=dialog
        dialog.setOnDismissListener {
            if(activeModal===dialog) activeModal=null
            onDismiss()
            if(foreground && anchor?.isAttachedToWindow==true) anchor.requestFocus()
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
        account=OfficialAccountManager(this,library,{
            tvTools.refreshAccount()
            val status=account.status()
            accountButton?.text=accountLabel()
            tabAccountButton?.text=if(status.signedIn) "红果账号 · ${status.name}" else "扫码登录同步"
            if(!status.signedIn || (favoriteFolderFilter!=null && favoriteFolderFilter!=CloudFavoritesState.UNFILED_FOLDER && favoriteFolderFilter !in status.folders)) {
                favoriteFolderFilter=null
            }
            if(tab==NavTab.FAVORITES) favoriteStatus?.text=favoriteStatusText()
        },::refreshAccountHistory)
        updater=AppUpdater(this) { foreground && library.isLoaded && screen=="catalog" && !tvTools.showing }
        connectivity=getSystemService(ConnectivityManager::class.java)
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback); networkRegistered=true }
        io.execute { refreshNetworkSnapshot() }
        favoriteMonitor=FavoriteMonitor(library,repository) { refreshFavoriteLabels() }
        danmaku=TvDanmaku(this,repository.http,{ player?.takeIf { playbackReady } },{ val d=detail; val ep=d?.episodes?.getOrNull(episodeIndex); if(d!=null && ep!=null) d.series.id to ep else null })
        mediaSession=TvMediaSession(this,{ if(foreground && screen=="player") requestPlayback(true) },{ if(foreground && screen=="player") requestPlayback(false) },{ position -> if(foreground && screen=="player") seekTo(position) },{ direction -> skipEpisode(direction) },{ if(foreground && screen=="player") returnToDetail() })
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
            restoreStoppedPage=false
            when(screen) {
                "player" -> playEpisode(episodeIndex,startPosition,autoplay=false)
                "detail" -> if(detail!=null) showDetail(false) else pendingDetail?.let { openDetail(it,directPlayback,autoplay=false) } ?: showCatalog()
                else -> { showCatalog(load=!localCatalog() && catalog.isEmpty() && tabNeedsInitialLoad()); rebuiltCatalog=true }
            }
        } else {
            val waiting=deferredWork; deferredWork=null; waiting?.apply?.invoke()
        }
        if(needAccountRefresh && !rebuiltCatalog) refreshAccountHistory()
        if(screen=="catalog") {
            if(needAccountRefresh) favoriteMonitor.stop()
            favoriteMonitor.check()
        }
    }
    private fun accountLabel(): String = "红果账号  ·  " + if(account.status().signedIn) "已登录" else "扫码登录"
    private fun refreshAccountHistory() {
        if(!accountReady || !foreground || screen!="catalog") return
        if(tab==NavTab.HOME && collection==null) homeScreen?.updateShelves(homeShelves())
        else if(tab==NavTab.FAVORITES || tab==NavTab.HISTORY || collection=="resume" || collection=="updates") showCatalog()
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
    private fun cancelWork(sync: Boolean=false) {
        deferredWork?.discard?.invoke(); deferredWork=null
        if(sync) workScope?.cancel() else workScope?.cancelAsync(io)
        workScope=null
        workJob?.cancel(true); workJob=null
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }
    private fun invalidatePage() {
        generation++; cancelWork(); artwork.cancelPage()
    }
    private fun releaseCatalogViews() {
        homeScreen?.let { homePosition=it.capturePosition() }
        catalogScroll?.let { scrollPositions[catalogPageKey]=it.scrollY }
        catalogBody=null
        homeScreen=null; selectionPreview=null; catalogScroll=null
        nav.clear(); typeButtons.clear(); searchInput=null; searchButton=null; searchStatus=null; searchActions.clear()
        historyManage=null; rankRefresh=null; rankSubtitle=null; rankGroupButtons.clear(); rankBoardButtons.clear()
        categoryLibraryButtons.clear(); categoryRailButtons.clear(); categoryRefresh=null; categoryStatus=null
        collectionBack=null; favoriteBadges.clear()
        favoriteStatus=null; favoriteCheck=null; favoriteFolderButton=null; tabAccountButton=null; homeUpdates=null; accountButton=null; resumeCards.clear()
        catalogCards.clear(); cardImages.clear()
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
    private fun putBoundedCache(cache: LinkedHashMap<String,CatalogPage>,key: String,value: CatalogPage,maxEntries: Int=24) {
        cache.remove(key)
        cache[key]=value
        while(cache.size>maxEntries) {
            val eldest=cache.keys.firstOrNull() ?: break
            cache.remove(eldest)
        }
    }
    private fun tabNeedsInitialLoad(target: NavTab=tab): Boolean = when(target) {
        NavTab.HOME,NavTab.CATEGORY,NavTab.RANKING -> true
        NavTab.SEARCH -> query.isNotBlank()
        NavTab.FAVORITES,NavTab.HISTORY,NavTab.SETTINGS -> false
    }
    private fun activeCategoryName(): String {
        val slug=selectedCategorySlug ?: return "全部"
        return repository.categories(categoryLibrary).firstOrNull { it.slug==slug }?.name ?: slug
    }
    private fun categoryStatusText(loading: Boolean=false): String {
        val activeName=activeCategoryName()
        return if(loading) "${categoryLibrary.label} · $activeName · 加载中…"
        else "${categoryLibrary.label} · $activeName · 共 ${categoryTotalPages ?: "?"} 页"
    }
    private fun captureFocusedControl(): String? {
        if(categoryRefresh?.hasFocus()==true) return "catrefresh"
        if(rankRefresh?.hasFocus()==true) return "rankrefresh"
        categoryLibraryButtons.entries.firstOrNull { it.value.hasFocus() }?.let { return "catlib:${it.key.slug}" }
        categoryRailButtons.entries.firstOrNull { it.value.hasFocus() }?.let { return "cat:${it.key}" }
        rankGroupButtons.entries.firstOrNull { it.value.hasFocus() }?.let { return "rankgroup:${it.key.id}" }
        rankBoardButtons.entries.firstOrNull { it.value.hasFocus() }?.let { return "rankboard:${it.key}" }
        return null
    }
    private fun requestControlFocus(control: String?): Boolean {
        if(control.isNullOrBlank()) return false
        return when {
            control=="catrefresh" -> categoryRefresh?.requestFocus()==true
            control=="rankrefresh" -> rankRefresh?.requestFocus()==true
            control.startsWith("catlib:") -> categoryLibraryButtons.entries.firstOrNull { it.key.slug==control.removePrefix("catlib:") }?.value?.requestFocus()==true
            control.startsWith("cat:") -> categoryRailButtons[control.removePrefix("cat:")]?.requestFocus()==true
            control.startsWith("rankgroup:") -> rankGroupButtons.entries.firstOrNull { it.key.id==control.removePrefix("rankgroup:") }?.value?.requestFocus()==true
            control.startsWith("rankboard:") -> rankBoardButtons[control.removePrefix("rankboard:")]?.requestFocus()==true
            else -> false
        }
    }
    private fun saveCurrentTabState() {
        val currentToSave=if(tab==NavTab.SEARCH && catalog.isEmpty()) {
            committedSearchState ?: CatalogState(1,emptyList(),false,null)
        } else {
            CatalogState(page,catalog,hasMore,ranking,loadedPages,catalogNotice,foundCount,if(tab==NavTab.CATEGORY) categoryTotalPages else null)
        }
        tabState[tab]=currentToSave; tabFocus[tab]=catalogFocus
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
            showCatalog(load=catalog.isEmpty(),focusControl="grid")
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
        showCatalog(load=(catalog.isEmpty() && tabNeedsInitialLoad(next)),focusControl=if(next==NavTab.CATEGORY && catalog.isEmpty()) "grid" else null)
    }
    private fun switchContentType(type: ContentType) {
        if(library.contentType==type) return
        leaveCollection()
        (searchInput as? EditText)?.let { query=it.text.toString().trim() }
        library.contentType=type
        searchCatalog=newSearchCatalog()
        committedSearchState=null
        for(targetTab in listOf(NavTab.HOME,NavTab.SEARCH)) { tabState.remove(targetTab); tabFocus.remove(targetTab) }
        releaseCatalogViews()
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
    private fun showCatalog(load: Boolean=false,focusNav: Boolean=false,focusType: Boolean=false,forceRefresh: Boolean=false,focusControl: String?=null) {
        if(tab==NavTab.CATEGORY && !categoryLibraryInitialized) {
            categoryLibrary=CategoryLibrary.fromContentType(library.contentType)
            categoryLibraryInitialized=true
        }
        if(tab==NavTab.RANKING && !rankBoardInitialized) {
            selectedRankBoard=CatalogTaxonomy.defaultBoard(library.contentType)
            lastRankBoardByGroup[selectedRankBoard.group]=selectedRankBoard
            rankBoardInitialized=true
        }
        val previousSearch=if(tab==NavTab.SEARCH && catalog.isNotEmpty()) CatalogState(lastSearchPage,catalog,hasMore,ranking,loadedPages,catalogNotice,foundCount) else null
        initialCatalogPending=false; restoreStoppedPage=false; pendingDetail=null
        var needsNetwork=load
        if(load) {
            val categoryKey=if(tab==NavTab.CATEGORY) "${categoryLibrary.slug}:${selectedCategorySlug.orEmpty()}:$page" else ""
            val rankKey=if(tab==NavTab.RANKING) "${selectedRankBoard.slug}:$page" else ""
            val cachedCategory=if(tab==NavTab.CATEGORY && !forceRefresh) categoryPageCache[categoryKey] else null
            val cachedRank=if(tab==NavTab.RANKING && !forceRefresh) rankPageCache[rankKey] else null
            if(cachedCategory!=null) {
                catalog=cachedCategory.items; hasMore=cachedCategory.hasMore; ranking=null; homeFromCache=false
                loadedPages=cachedCategory.loadedPages; catalogNotice=cachedCategory.notice; foundCount=cachedCategory.foundCount; categoryTotalPages=cachedCategory.totalPages
                needsNetwork=false
            } else if(cachedRank!=null) {
                catalog=cachedRank.items; hasMore=cachedRank.hasMore; ranking=cachedRank.ranking; homeFromCache=false
                loadedPages=cachedRank.loadedPages; catalogNotice=cachedRank.notice; foundCount=cachedRank.foundCount
                needsNetwork=false
            } else {
                // Never cache a new page number with the previous page's results while a request is pending.
                val cached=if(tab==NavTab.HOME && page==1) library.cachedHome(library.contentType) else null
                catalog=cached?.items ?: emptyList(); hasMore=cached?.hasMore ?: false; ranking=null; homeFromCache=cached!=null
                loadedPages=cached?.loadedPages ?: 1; catalogNotice=""; foundCount=0
                if(tab==NavTab.CATEGORY) categoryTotalPages=null
            }
        }
        invalidatePage(); cancelPrefetch(); screen="catalog"; releaseCatalogViews(); val container=base()
        if(foreground && library.isLoaded && accountReady && !favoriteMonitor.running) main.post { if(foreground && accountReady && screen=="catalog") favoriteMonitor.check() }
        val largeTop=resources.configuration.fontScale>1.2f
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
        tabs.forEachIndexed { index,navTab ->
            val selectedTab=navTab==tab
            val item=button(navTab.label,selectedTab) { switchTab(navTab) }
            item.isSelected=selectedTab
            item.textSize=if(largeTop) TvStyle.TEXT_META_SP else TvStyle.TEXT_CONTROL_SP
            item.maxLines=1; item.ellipsize=TextUtils.TruncateAt.END
            item.background=TvStyle.accentPillBackground(this,normalFill=Color.TRANSPARENT,radiusDp=8)
            item.setTextColor(TvStyle.accentFocusTextColor(defaultColor=muted,selectedColor=accent))
            item.setTypeface(null,if(selectedTab) Typeface.BOLD else Typeface.NORMAL)
            item.setPadding(navPadH,dp(8),navPadH,dp(8)); item.minHeight=dp(TvStyle.MIN_TARGET_DP)
            item.setOnFocusChangeListener { _,focused ->
                item.setTypeface(null,if(focused || navTab==tab) Typeface.BOLD else Typeface.NORMAL)
                TvStyle.applyFocusElevation(item,focused)
            }
            navDock.addView(item,lp(-2,-2).apply { if(index<tabs.lastIndex) rightMargin=dp(if(largeTop) 2 else 4) })
            nav+=item
        }
        top.addView(navDock,lp(-2,-2))
        container.addView(top)
        container.addView(View(this).apply { setBackgroundColor(TvStyle.outline) },lp(-1,dp(1)).apply { bottomMargin=dp(8) })
        if(tab==NavTab.SETTINGS) {
            val scroll=ScrollView(this); val body=column(); scroll.addView(body); container.addView(scroll,lp(-1,0).apply { weight=1f })
            settings(body); if(focusNav) nav[tab.ordinal].requestFocus(); return
        }
        if(tab==NavTab.HOME || tab==NavTab.SEARCH) {
            val types=row().apply { setPadding(0,dp(6),0,dp(6)) }
            if(!inlineContentFilters()) types.addView(text("片库",TvStyle.TEXT_META_SP,muted),lp(-2,-2).apply { rightMargin=dp(10) })
            val typeDock=row().apply { setPadding(dp(3),dp(3),dp(3),dp(3)); background=TvStyle.panelBackground(this@MainActivity,radiusDp=TvStyle.RADIUS_MD) }
            val entries=ContentType.entries
            val typePadH=dp(if(largeTop) 9 else 12)
            entries.forEachIndexed { idx,type ->
                val selectedType=library.contentType==type
                val btn=button(type.label,selectedType) { switchContentType(type) }.apply {
                    isSelected=selectedType; nextFocusUpId=nav[tab.ordinal].id
                    textSize=TvStyle.TEXT_META_SP; maxLines=1; minHeight=dp(TvStyle.MIN_TARGET_DP); setPadding(typePadH,dp(8),typePadH,dp(8))
                    background=TvStyle.accentPillBackground(this@MainActivity,normalFill=Color.TRANSPARENT,radiusDp=8)
                    setTextColor(TvStyle.accentFocusTextColor(defaultColor=muted,selectedColor=accent))
                    setTypeface(null,if(selectedType) Typeface.BOLD else Typeface.NORMAL)
                }
                typeDock.addView(btn,lp(-2,-2).apply { if(idx<entries.lastIndex) rightMargin=dp(3) })
                typeButtons[type]=btn
            }
            if(inlineContentFilters()) {
                top.addView(Space(this),lp(0,1).apply { weight=1f })
                top.addView(typeDock,lp(-2,-2))
            } else {
                types.addView(typeDock,lp(-2,-2))
                if(tab==NavTab.HOME) types.addView(text("长按确认 · 管理片单",TvStyle.TEXT_META_SP,muted).apply { setPadding(dp(14),0,0,0) })
                container.addView(types)
            }
            nav.forEach { it.nextFocusDownId=typeButtons.getValue(library.contentType).id }
        }
        if(tab==NavTab.SEARCH) {
            val searchRow=row(); val input=EditText(this).apply { id=View.generateViewId(); hint="输入完整剧名，或试试题材关键词"; setText(query); textSize=16f; setTextColor(white); setHintTextColor(muted); isSingleLine=true; maxLines=1; filters=arrayOf(android.text.InputFilter.LengthFilter(80)); imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH; setPadding(dp(14),0,dp(14),0); background=TvStyle.inputBackground(this@MainActivity) }
            searchRow.addView(input,lp(0,dp(45)).apply { weight=1f; rightMargin=dp(10) })
            fun search() { val next=input.text.toString().trim(); if(next.isBlank()) { input.requestFocus(); return }; runSearch(next) }
            searchInput=input; searchButton=addButton(searchRow,"搜索") { search() }; input.nextFocusUpId=typeButtons.getValue(library.contentType).id; searchButton?.nextFocusUpId=input.nextFocusUpId
            lateinit var recent: TextView
            recent=addButton(searchRow,"历史") { showSearchHistory(recent) }; recent.nextFocusUpId=input.nextFocusUpId
            lateinit var phone: TextView
            phone=addButton(searchRow,"手机输入") { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken,0); tvTools.phoneInput(phone) { runSearch(it) } }; phone.nextFocusUpId=input.nextFocusUpId
            searchActions.addAll(listOf(recent,phone))
            typeButtons.values.forEach { it.nextFocusDownId=input.id }
            input.setOnEditorActionListener { _,_,_-> search(); true }; container.addView(searchRow)
            if(inlineContentFilters()) nav.forEach { it.nextFocusDownId=input.id }
        } else if(tab==NavTab.CATEGORY) {
            val heading=row().apply { setPadding(0,dp(4),0,dp(8)) }
            heading.addView(text("内容分类",if(largeTop) 19f else 22f).apply {
                setTypeface(null,Typeface.BOLD); maxLines=1; ellipsize=TextUtils.TruncateAt.END
            },lp(-2,-2).apply { rightMargin=dp(12) })
            val libDock=row().apply { setPadding(dp(3),dp(3),dp(3),dp(3)); background=TvStyle.panelBackground(this@MainActivity,radiusDp=TvStyle.RADIUS_MD) }
            val libEntries=CategoryLibrary.entries
            val libPadH=dp(if(largeTop) 10 else 14)
            libEntries.forEachIndexed { idx,lib ->
                val selectedLib=lib==categoryLibrary
                val btn=button(lib.label,selectedLib) {
                    if(categoryLibrary!=lib) {
                        categoryLibrary=lib; categoryLibraryInitialized=true; selectedCategorySlug=null
                        page=1; catalogFocus=""; categoryTotalPages=null
                        showCatalog(load=true,focusControl="catlib:${lib.slug}")
                    }
                }.apply {
                    isSelected=selectedLib; nextFocusUpId=nav[NavTab.CATEGORY.ordinal].id
                    textSize=TvStyle.TEXT_META_SP; maxLines=1; minHeight=dp(TvStyle.MIN_TARGET_DP); setPadding(libPadH,dp(8),libPadH,dp(8))
                    background=TvStyle.accentPillBackground(this@MainActivity,normalFill=Color.TRANSPARENT,radiusDp=8)
                    setTextColor(TvStyle.accentFocusTextColor(defaultColor=muted,selectedColor=accent))
                    setTypeface(null,if(selectedLib) Typeface.BOLD else Typeface.NORMAL)
                    setOnFocusChangeListener { _,focused ->
                        setTypeface(null,if(focused || lib==categoryLibrary) Typeface.BOLD else Typeface.NORMAL)
                        TvStyle.applyFocusElevation(this,focused)
                    }
                }
                libDock.addView(btn,lp(-2,-2).apply { if(idx<libEntries.lastIndex) rightMargin=dp(3) })
                categoryLibraryButtons[lib]=btn
            }
            heading.addView(libDock,lp(-2,-2))
            categoryStatus=text(categoryStatusText(loading=needsNetwork),TvStyle.TEXT_META_SP,muted).apply {
                maxLines=1; ellipsize=TextUtils.TruncateAt.END; gravity=Gravity.END or Gravity.CENTER_VERTICAL
            }
            heading.addView(categoryStatus,lp(0,-2).apply { weight=1f; leftMargin=dp(12); rightMargin=dp(10) })
            categoryRefresh=addButton(heading,"刷新分类") {
                val prefix="${categoryLibrary.slug}:${selectedCategorySlug.orEmpty()}:"
                categoryPageCache.keys.removeAll { it.startsWith(prefix) }
                page=1; catalogFocus=""; categoryTotalPages=null
                showCatalog(load=true,forceRefresh=true,focusControl="grid")
            }.apply {
                textSize=TvStyle.TEXT_META_SP; minHeight=dp(TvStyle.MIN_TARGET_DP); nextFocusUpId=nav[NavTab.CATEGORY.ordinal].id
                (layoutParams as? LinearLayout.LayoutParams)?.rightMargin=0
            }
            container.addView(heading)
            val headerRow=libEntries.mapNotNull { categoryLibraryButtons[it] }+listOfNotNull(categoryRefresh)
            headerRow.forEachIndexed { idx,btn ->
                btn.nextFocusUpId=nav[NavTab.CATEGORY.ordinal].id
                btn.nextFocusLeftId=headerRow.getOrNull(idx-1)?.id ?: btn.id
                btn.nextFocusRightId=headerRow.getOrNull(idx+1)?.id ?: btn.id
            }
            val activeLibBtn=categoryLibraryButtons[categoryLibrary] ?: nav[NavTab.CATEGORY.ordinal]
            nav.forEach { it.nextFocusDownId=activeLibBtn.id }
        } else if(tab==NavTab.RANKING) {
            val heading=row().apply { setPadding(0,dp(4),0,dp(6)) }
            heading.addView(text(selectedRankBoard.title,if(largeTop) 19f else 22f).apply {
                setTypeface(null,Typeface.BOLD); maxLines=1; ellipsize=TextUtils.TruncateAt.END
            },lp(-2,-2).apply { rightMargin=dp(12) })
            val groupDock=row().apply { setPadding(dp(3),dp(3),dp(3),dp(3)); background=TvStyle.panelBackground(this@MainActivity,radiusDp=TvStyle.RADIUS_MD) }
            val groups=RankGroup.entries
            val groupPadH=dp(if(largeTop) 9 else 13)
            groups.forEachIndexed { idx,group ->
                val selectedGroup=group==selectedRankBoard.group
                val btn=button(group.label,selectedGroup) {
                    if(selectedRankBoard.group!=group) {
                        selectedRankBoard=lastRankBoardByGroup[group] ?: CatalogTaxonomy.boardsFor(group).first()
                        lastRankBoardByGroup[group]=selectedRankBoard
                        page=1; catalogFocus=""
                        showCatalog(load=true,focusControl="rankgroup:${group.id}")
                    }
                }.apply {
                    isSelected=selectedGroup; nextFocusUpId=nav[NavTab.RANKING.ordinal].id
                    textSize=TvStyle.TEXT_META_SP; maxLines=1; minHeight=dp(TvStyle.MIN_TARGET_DP); setPadding(groupPadH,dp(7),groupPadH,dp(7))
                    background=TvStyle.accentPillBackground(this@MainActivity,normalFill=Color.TRANSPARENT,radiusDp=8)
                    setTextColor(TvStyle.accentFocusTextColor(defaultColor=muted,selectedColor=accent))
                    setTypeface(null,if(selectedGroup) Typeface.BOLD else Typeface.NORMAL)
                    setOnFocusChangeListener { _,focused ->
                        setTypeface(null,if(focused || group==selectedRankBoard.group) Typeface.BOLD else Typeface.NORMAL)
                        TvStyle.applyFocusElevation(this,focused)
                    }
                }
                groupDock.addView(btn,lp(-2,-2).apply { if(idx<groups.lastIndex) rightMargin=dp(3) })
                rankGroupButtons[group]=btn
            }
            heading.addView(groupDock,lp(-2,-2))
            heading.addView(Space(this),lp(0,1).apply { weight=1f })
            rankRefresh=addButton(heading,"刷新榜单") {
                val prefix="${selectedRankBoard.slug}:"
                rankPageCache.keys.removeAll { it.startsWith(prefix) }
                page=1; catalogFocus=""
                showCatalog(load=true,forceRefresh=true,focusControl="rankrefresh")
            }.apply {
                textSize=TvStyle.TEXT_META_SP; minHeight=dp(TvStyle.MIN_TARGET_DP); nextFocusUpId=nav[NavTab.RANKING.ordinal].id
                (layoutParams as? LinearLayout.LayoutParams)?.rightMargin=0
            }
            container.addView(heading)
            val boardScroll=HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled=false; clipToPadding=false }
            val boardRow=row().apply { setPadding(0,dp(2),0,dp(4)) }
            val boards=CatalogTaxonomy.boardsFor(selectedRankBoard.group)
            val boardPadH=dp(if(largeTop) 11 else 14)
            boards.forEachIndexed { idx,board ->
                val selectedBoard=board.slug==selectedRankBoard.slug
                val btn=button(board.shortLabel,selectedBoard) {
                    if(selectedRankBoard.slug!=board.slug) {
                        selectedRankBoard=board
                        lastRankBoardByGroup[board.group]=board
                        page=1; catalogFocus=""
                        showCatalog(load=true,focusControl="rankboard:${board.slug}")
                    }
                }.apply {
                    isSelected=selectedBoard
                    textSize=TvStyle.TEXT_META_SP; maxLines=1; minHeight=dp(TvStyle.MIN_TARGET_DP); setPadding(boardPadH,dp(7),boardPadH,dp(7))
                    background=TvStyle.dialogActionBackground(this@MainActivity)
                    setTextColor(TvStyle.accentFocusTextColor())
                    setTypeface(null,if(selectedBoard) Typeface.BOLD else Typeface.NORMAL)
                    setOnFocusChangeListener { _,focused ->
                        setTypeface(null,if(focused || board.slug==selectedRankBoard.slug) Typeface.BOLD else Typeface.NORMAL)
                        TvStyle.applyFocusElevation(this,focused)
                    }
                }
                boardRow.addView(btn,lp(-2,-2).apply { if(idx<boards.lastIndex) rightMargin=dp(8) })
                rankBoardButtons[board.slug]=btn
            }
            boardScroll.addView(boardRow)
            container.addView(boardScroll,lp(-1,-2))
            val defaultSub="官方榜单 · ${selectedRankBoard.title}"
            rankSubtitle=text(if(needsNetwork) "正在读取${selectedRankBoard.title}…" else ranking?.updatedText?.ifBlank { defaultSub } ?: defaultSub,TvStyle.TEXT_META_SP,muted)
                .apply { setPadding(0,dp(2),0,dp(6)) }
            container.addView(rankSubtitle)
            val activeGroupBtn=rankGroupButtons[selectedRankBoard.group]!!
            val activeBoardBtn=rankBoardButtons[selectedRankBoard.slug]!!
            val row1=groups.mapNotNull { rankGroupButtons[it] }+listOfNotNull(rankRefresh)
            row1.forEachIndexed { idx,btn ->
                btn.nextFocusUpId=nav[NavTab.RANKING.ordinal].id
                btn.nextFocusDownId=activeBoardBtn.id
                btn.nextFocusLeftId=row1.getOrNull(idx-1)?.id ?: btn.id
                btn.nextFocusRightId=row1.getOrNull(idx+1)?.id ?: btn.id
            }
            val row2=boards.mapNotNull { rankBoardButtons[it.slug] }
            row2.forEachIndexed { idx,btn ->
                btn.nextFocusUpId=activeGroupBtn.id
                btn.nextFocusDownId=rankRefresh!!.id
                btn.nextFocusLeftId=row2.getOrNull(idx-1)?.id ?: btn.id
                btn.nextFocusRightId=row2.getOrNull(idx+1)?.id ?: btn.id
            }
            nav.forEach { it.nextFocusDownId=activeGroupBtn.id }
        } else if(tab==NavTab.FAVORITES || tab==NavTab.HISTORY) {
            val status=account.status()
            val heading=row().apply { setPadding(0,dp(14),0,dp(6)) }
            heading.addView(text(if(tab==NavTab.FAVORITES) "我的收藏" else "接着上次看",25f).apply { setTypeface(null,Typeface.BOLD) },lp(0,-2).apply { weight=1f })
            if(tab==NavTab.FAVORITES && status.signedIn && status.folders.isNotEmpty()) {
                val filterLabel=when(favoriteFolderFilter) {
                    null -> "全部"
                    CloudFavoritesState.UNFILED_FOLDER -> "未分类"
                    else -> favoriteFolderFilter!!
                }
                favoriteFolderButton=addButton(heading,"收藏夹：$filterLabel") {
                    val labels=mutableListOf("全部")
                    val values=mutableListOf<String?>(null)
                    if(status.hasUnfiledFavorites) { labels+="未分类"; values+=CloudFavoritesState.UNFILED_FOLDER }
                    status.folders.forEach { folder -> labels+=folder; values+=folder }
                    tvTools.choose("筛选官方收藏夹",labels,favoriteFolderButton,{ index ->
                        favoriteFolderFilter=values[index]
                        page=1; catalogFocus=""; showCatalog()
                    })
                }.apply { nextFocusUpId=nav[tab.ordinal].id }
            }
            tabAccountButton=addButton(heading,if(status.signedIn) "红果账号 · ${status.name}" else "扫码登录同步") {
                tvTools.account(account,tabAccountButton)
            }.apply { nextFocusUpId=nav[tab.ordinal].id }
            if(tab==NavTab.FAVORITES) {
                favoriteCheck=addButton(heading,"检查更新") { favoriteMonitor.check(force=true) }.apply { nextFocusUpId=nav[tab.ordinal].id }
            }
            if(tab==NavTab.HISTORY && library.history().isNotEmpty()) {
                historyManage=addButton(heading,"管理记录") {
                    val rows=library.history()
                    tvTools.choose("选择要管理的观看记录",rows.map { it.series.title },historyManage,{ index -> manageHistory(rows[index].series,historyManage) },"清空记录") {
                        tvTools.confirm("清空观看记录","将删除本机所有观看进度，收藏会保留。",historyManage) { library.clearHistory(); catalogFocus=""; showCatalog() }
                    }
                }.apply { nextFocusUpId=nav[tab.ordinal].id }
            }
            container.addView(heading)
            val headingButtons=listOfNotNull(favoriteFolderButton,tabAccountButton,favoriteCheck,historyManage)
            headingButtons.firstOrNull()?.let { first -> nav.forEach { it.nextFocusDownId=first.id } }
            if(tab==NavTab.FAVORITES) {
                favoriteStatus=text(favoriteStatusText(),TvStyle.TEXT_META_SP,muted).apply { setPadding(0,0,0,dp(6)) }; container.addView(favoriteStatus)
            } else if(tab==NavTab.HISTORY) {
                val accountHint=if(status.signedIn) "云端已登录：${status.name} · ${status.message}" else "本机记录 · 点击右上角「扫码登录同步」同步红果观看历史"
                container.addView(text(accountHint,TvStyle.TEXT_META_SP,muted).apply { setPadding(0,0,0,dp(6)) })
            }
        }
        val body=column(); catalogBody=body; container.addView(body,lp(-1,0).apply { weight=1f })
        if(localCatalog()) {
            catalog=localItems(); ranking=null; page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=page*pageSize<catalog.size
        }
        if(needsNetwork) {
            if(tab==NavTab.HOME) catalogGrid(body,focusNav,focusType,loading=true)
            else if(tab==NavTab.CATEGORY) renderCategoryBrowser(body,focusNav,focusControl,loading=true)
            else {
                if(tab==NavTab.SEARCH) { searchStatus=text("正在查找“$query”…",17f,muted).apply { setPadding(0,dp(28),0,dp(18)) }; body.addView(searchStatus) }
                else message(body,if(tab==NavTab.RANKING) "正在加载${selectedRankBoard.title}…" else "正在加载…")
                if(focusControl=="rankrefresh") {
                    rankRefresh?.requestFocus()
                } else if(focusControl=="grid" && tab==NavTab.RANKING) {
                    (rankBoardButtons[selectedRankBoard.slug] ?: nav[tab.ordinal]).requestFocus()
                } else if(!requestControlFocus(focusControl)) {
                    if(focusType) typeButtons[library.contentType]?.requestFocus() else nav[tab.ordinal].requestFocus()
                }
            }
            val requestTab=tab; val requestPage=page; val requestQuery=query; val requestType=library.contentType
            val requestCategoryLibrary=categoryLibrary; val requestCategorySlug=selectedCategorySlug
            val requestRankBoard=selectedRankBoard
            work({
                when(requestTab) {
                    NavTab.HOME -> if(requestPage==1) repository.discover(requestType) else repository.home(requestPage,requestType)
                    NavTab.CATEGORY -> repository.categoryPage(requestCategoryLibrary,requestCategorySlug,requestPage)
                    NavTab.RANKING -> repository.ranking(requestRankBoard,requestPage)
                    else -> searchCatalog.page(requestQuery,requestPage,requestType)
                }
            }, { result ->
                if(requestTab==NavTab.HOME && requestPage==1) library.cacheHome(requestType,result.items,result.hasMore,result.loadedPages)
                if(requestTab==NavTab.HOME && requestPage==1 && (homeFromCache || tvTools.showing || updater.showing)) {
                    homeScreen?.refresh?.text="热门已更新 · 按确认查看"
                    homeScreen?.refresh?.setOnClickListener { catalog=result.items; hasMore=result.hasMore; ranking=result.ranking; loadedPages=result.loadedPages; catalogNotice=result.notice; foundCount=result.foundCount; showCatalog() }
                } else {
                    catalog=result.items; hasMore=result.hasMore; ranking=result.ranking
                    loadedPages=result.loadedPages; catalogNotice=result.notice; foundCount=result.foundCount
                    if(requestTab==NavTab.CATEGORY) {
                        categoryTotalPages=result.totalPages
                        putBoundedCache(categoryPageCache,"${requestCategoryLibrary.slug}:${requestCategorySlug.orEmpty()}:$requestPage",result)
                        categoryStatus?.text=categoryStatusText(loading=false)
                    } else if(requestTab==NavTab.RANKING) {
                        putBoundedCache(rankPageCache,"${requestRankBoard.slug}:$requestPage",result)
                        rankSubtitle?.text=ranking?.updatedText?.ifBlank { "官方榜单 · ${requestRankBoard.title}" } ?: "官方榜单 · ${requestRankBoard.title}"
                    } else if(requestTab==NavTab.SEARCH) {
                        lastSearchPage=requestPage
                        committedSearchState=CatalogState(requestPage,catalog,hasMore,ranking,loadedPages,catalogNotice,foundCount)
                    }
                    val keepNav=nav.any { it.hasFocus() }; val keepType=typeButtons.values.any { it.hasFocus() }
                    val liveControl=captureFocusedControl()
                    val resolvedControl=when {
                        focusControl=="grid" && liveControl=="cat:${requestCategorySlug.orEmpty()}" -> "grid"
                        focusControl=="grid" && liveControl=="rankboard:${requestRankBoard.slug}" -> null
                        focusControl=="rankrefresh" && liveControl==null -> null
                        else -> liveControl ?: focusControl
                    }
                    body.removeAllViews()
                    if(requestTab==NavTab.CATEGORY) renderCategoryBrowser(body,keepNav || focusNav,resolvedControl)
                    else catalogGrid(body,keepNav || focusNav,keepType || focusType,focusControl=resolvedControl)
                }
            }, { problem ->
                if(requestTab==NavTab.HOME && requestPage==1) {
                    homeScreen?.refresh?.text=if(catalog.isNotEmpty()) "当前显示上次内容 · 联网后按确认刷新" else "热门暂时无法加载 · 按确认重试"
                    homeScreen?.refresh?.setOnClickListener { showCatalog(true) }
                    return@work
                }
                catalog=emptyList(); hasMore=false; ranking=null
                if(requestTab==NavTab.CATEGORY) {
                    categoryTotalPages=null
                    categoryStatus?.text="${requestCategoryLibrary.label} · ${activeCategoryName()} · 加载失败"
                    body.removeAllViews()
                    renderCategoryBrowser(body,focusNav=false,focusControl=null,loading=false,errorProblem=problem)
                    return@work
                }
                if(requestTab==NavTab.RANKING) rankSubtitle?.text="${requestRankBoard.title}加载失败"
                if(problem is SearchSessionExpiredException) {
                    page=1; catalogFocus=""
                    Toast.makeText(this,"搜索结果已过期，已回到第 1 页刷新",Toast.LENGTH_LONG).show()
                    showCatalog(true)
                } else {
                    body.removeAllViews()
                    if(requestTab==NavTab.SEARCH && previousSearch!=null) {
                        page=previousSearch.page; catalog=previousSearch.items; hasMore=previousSearch.hasMore; foundCount=previousSearch.foundCount
                        catalogNotice="下一页加载失败，当前结果已保留"
                        val retry=addButton(body,"下一页加载失败 · 按确认重试") { page=requestPage; showCatalog(true) }
                        catalogGrid(body,false); retry.requestFocus()
                    } else {
                        val retryBtn=error(body,problem) { showCatalog(load=true,forceRefresh=true) }
                        if(requestTab==NavTab.RANKING) {
                            rankBoardButtons[selectedRankBoard.slug]?.let { retryBtn.nextFocusUpId=it.id }
                        }
                    }
                    if(resumeCards.isNotEmpty()) resumeCards.first().requestFocus()
                }
            })
        } else if(tab==NavTab.CATEGORY) {
            renderCategoryBrowser(body,focusNav,focusControl)
        } else {
            catalogGrid(body,focusNav,focusType,focusControl=focusControl)
        }
    }
    private fun renderCategoryBrowser(body: LinearLayout,focusNav: Boolean,focusControl: String?=null,loading: Boolean=false,errorProblem: Throwable?=null) {
        resumeCards.clear(); catalogCards.clear(); cardImages.clear(); collectionBack=null; categoryRailButtons.clear()
        catalogPageKey="cat:${categoryLibrary.slug}:${selectedCategorySlug.orEmpty()}:$page"
        val large=resources.configuration.fontScale>1.2f
        val railWidth=if(large) 172 else 156
        val split=row().apply { gravity=Gravity.TOP; clipChildren=false }
        body.addView(split,lp(-1,0).apply { weight=1f })
        val side=column().apply {
            setPadding(dp(8),dp(8),dp(8),dp(8))
            background=TvStyle.panelBackground(this@MainActivity)
        }
        side.addView(text("官方题材",TvStyle.TEXT_META_SP,muted).apply {
            setPadding(dp(8),dp(2),0,dp(8)); setTypeface(null,Typeface.BOLD)
        })
        val railScroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false }
        val rail=column()
        railScroll.addView(rail)
        side.addView(railScroll,lp(-1,0).apply { weight=1f })
        split.addView(side,lp(dp(railWidth),-1).apply { rightMargin=dp(16) })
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
                setTypeface(null,if(selectedCat) Typeface.BOLD else Typeface.NORMAL)
                contentDescription="${categoryLibrary.label}，$catName，确认切换分类"
                setOnFocusChangeListener { _,focused ->
                    TvStyle.applyFocusElevation(this,focused)
                    setTypeface(null,if(focused || isSelected) Typeface.BOLD else Typeface.NORMAL)
                }
                setOnClickListener {
                    if(selectedCategorySlug!=catSlug) {
                        selectedCategorySlug=catSlug; page=1; catalogFocus=""; categoryTotalPages=null
                        showCatalog(load=true,focusControl="cat:$key")
                    } else {
                        (catalogCards[catalogFocus] ?: catalogCards.values.firstOrNull())?.requestFocus()
                    }
                }
                setOnKeyListener { _,code,event ->
                    if(code==KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if(event.action==KeyEvent.ACTION_DOWN) {
                            (catalogCards[catalogFocus] ?: catalogCards.values.firstOrNull() ?: categoryRefresh)?.requestFocus()
                        }
                        true
                    } else false
                }
            }
            rail.addView(btn,lp(-1,-2).apply { bottomMargin=dp(4) })
            categoryRailButtons[key]=btn
        }
        val railList=categoryRailButtons.values.toList()
        val activeRailBtn=categoryRailButtons[selectedCategorySlug.orEmpty()] ?: railList.first()
        railList.forEachIndexed { idx,btn ->
            btn.nextFocusUpId=railList.getOrNull(idx-1)?.id ?: activeLibBtn.id
            btn.nextFocusDownId=railList.getOrNull(idx+1)?.id ?: btn.id
            btn.nextFocusLeftId=btn.id
            btn.nextFocusRightId=categoryRefresh?.id ?: activeLibBtn.id
        }
        railScroll.post {
            if(activeRailBtn.isAttachedToWindow && railScroll.height>0) {
                val targetY=(activeRailBtn.top-(railScroll.height-activeRailBtn.height)/2).coerceAtLeast(0)
                railScroll.scrollTo(0,targetY)
            }
        }
        val pane=column()
        split.addView(pane,lp(0,-1).apply { weight=1f })
        val preview=SeriesPreview(this,compact=false,metadata=true,onLoadCover=::loadCover)
        selectionPreview=preview
        pane.addView(preview,lp(-1,-2).apply { bottomMargin=dp(8) })
        val scroll=ScrollView(this).apply { isFillViewport=false; isVerticalScrollBarEnabled=false; clipToPadding=false }
        catalogScroll=scroll
        val list=column(); scroll.addView(list)
        pane.addView(scroll,lp(-1,0).apply { weight=1f })
        if(errorProblem!=null) {
            preview.show(null,"")
            val retryBtn=error(list,errorProblem) { showCatalog(load=true,forceRefresh=true,focusControl="grid") }
            retryBtn.nextFocusLeftId=activeRailBtn.id
            retryBtn.nextFocusUpId=activeLibBtn.id
            railList.forEach { it.nextFocusRightId=retryBtn.id }
            categoryLibraryButtons.values.forEach { it.nextFocusDownId=retryBtn.id }
            categoryRefresh?.nextFocusDownId=retryBtn.id
            return
        }
        val displayed=catalog
        displayed.firstOrNull()?.let { preview.show(it,selectionStatus(it)) } ?: preview.show(null,"")
        if(displayed.isEmpty()) {
            message(list,if(loading) "正在加载「${activeCategoryName()}」…" else "该分类暂无可显示的剧集，可切换其他题材或刷新重试。")
            val emptyActions=mutableListOf<View>()
            if(!loading && page>1) emptyActions+=addButton(list,"上一页") { page--; catalogFocus=""; showCatalog(load=true,focusControl="grid") }
            if(!loading && hasMore) emptyActions+=addButton(list,"下一页") { page++; catalogFocus=""; showCatalog(load=true,focusControl="grid") }
            val rightFallback=emptyActions.firstOrNull()?.id ?: categoryRefresh?.id ?: activeLibBtn.id
            railList.forEach { it.nextFocusRightId=rightFallback }
            emptyActions.forEach { it.nextFocusLeftId=activeRailBtn.id; it.nextFocusUpId=activeLibBtn.id }
            categoryLibraryButtons.values.forEach { it.nextFocusDownId=activeRailBtn.id }
            categoryRefresh?.nextFocusDownId=emptyActions.firstOrNull()?.id ?: activeRailBtn.id
            when {
                focusNav -> nav[NavTab.CATEGORY.ordinal].requestFocus()
                focusControl=="grid" -> activeRailBtn.requestFocus()
                requestControlFocus(focusControl) -> Unit
                else -> activeRailBtn.requestFocus()
            }
            return
        }
        var restoringScroll=true
        val cards=mutableListOf<View>()
        val columns=if(large || widthDp()<900) 4 else 5
        val gap=dp(12)
        val width=((resources.displayMetrics.widthPixels*.9f-dp(railWidth+16)-gap*(columns-1))/columns).toInt().coerceAtLeast(dp(80))
        displayed.chunked(columns).forEach { items ->
            val line=row(); line.gravity=Gravity.TOP
            items.forEachIndexed { columnIndex,item ->
                val card=column(); card.setPadding(dp(6),dp(6),dp(6),dp(9)); focusStyle(card); card.background=TvStyle.cardBackground(this); card.contentDescription=item.title; card.tag=item.id; catalogCards[item.id]=card
                val artwork=FrameLayout(this); card.addView(artwork,lp(-1,((width-dp(12))/TvStyle.POSTER_ASPECT).toInt()))
                val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER; background=TvStyle.shape(this@MainActivity,bg,radius=TvStyle.RADIUS_SM,borderDp=0); clipToOutline=true; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }; artwork.addView(image,FrameLayout.LayoutParams(-1,-1)); cardImages[item.id]=image to item.cover
                card.addView(text(item.title,14f).apply { maxLines=2; minLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(7),dp(3),0) },lp(-1,-2).apply { weight=1f })
                val badge=text(item.badge,TvStyle.TEXT_BADGE_SP,muted).apply { maxLines=1; minLines=1; minHeight=dp(19); ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),0,0,0) }
                card.addView(badge,lp(-1,-2))
                card.setOnClickListener { catalogFocus=item.id; openDetail(item,false) }
                card.setOnLongClickListener { catalogFocus=item.id; quickActions(item,card); true }
                card.setOnKeyListener { _,key,event ->
                    when {
                        key==KeyEvent.KEYCODE_MENU -> { if(event.action==KeyEvent.ACTION_UP) { catalogFocus=item.id; quickActions(item,card) }; true }
                        key==KeyEvent.KEYCODE_DPAD_LEFT && columnIndex==0 -> { if(event.action==KeyEvent.ACTION_DOWN) activeRailBtn.requestFocus(); true }
                        key==KeyEvent.KEYCODE_DPAD_DOWN && cards.indexOf(card)/columns==cards.lastIndex/columns -> {
                            val target=card.rootView.findViewById<View>(card.nextFocusDownId)
                            if(target!=null && target!==card && target.isFocusable) { if(event.action==KeyEvent.ACTION_DOWN) target.requestFocus(); true } else false
                        }
                        else -> false
                    }
                }
                card.setOnFocusChangeListener { _,focused ->
                    TvStyle.applyFocusElevation(card,focused)
                    if(focused) {
                        catalogFocus=item.id
                        railList.forEach { it.nextFocusRightId=card.id }
                        if(!restoringScroll) loadCover(image,item.cover)
                        preview.show(item,selectionStatus(item))
                        if(!restoringScroll) scroll.post { scroll.smoothScrollTo(0,when { line.top<scroll.scrollY -> line.top; line.bottom>scroll.scrollY+scroll.height -> (line.bottom-scroll.height).coerceAtLeast(0); else -> scroll.scrollY }) }
                    }
                }
                line.addView(card,lp(width,-1).apply { if(columnIndex<columns-1) rightMargin=gap }); cards+=card
            }
            list.addView(line,lp(-1,-2).apply { bottomMargin=dp(10) })
        }
        val paging=row().apply { gravity=Gravity.CENTER }
        val prev=addButton(paging,"上一页") { if(page>1) { page--; catalogFocus=""; showCatalog(load=true,focusControl="grid") } }.apply { isEnabled=page>1; isFocusable=page>1; alpha=if(page>1) 1f else .4f }
        paging.addView(text(if(categoryTotalPages!=null) "第 $page / $categoryTotalPages 页" else "第 $page 页",TvStyle.TEXT_META_SP,muted).apply { gravity=Gravity.CENTER },lp(dp(if(categoryTotalPages!=null) 135 else 95),dp(44)))
        val next=addButton(paging,"下一页") { if(hasMore) { page++; catalogFocus=""; showCatalog(load=true,focusControl="grid") } }.apply { isEnabled=hasMore; isFocusable=hasMore; alpha=if(hasMore) 1f else .4f }
        pane.addView(paging,lp(-1,dp(50)))
        listOf(prev,next).forEach { it.nextFocusUpId=cards.last().id; it.nextFocusDownId=it.id }
        prev.nextFocusLeftId=activeRailBtn.id
        prev.nextFocusRightId=if(next.isFocusable) next.id else prev.id
        next.nextFocusLeftId=if(prev.isFocusable) prev.id else activeRailBtn.id
        next.nextFocusRightId=next.id
        cards.forEachIndexed { index,card ->
            card.nextFocusLeftId=if(index%columns==0) activeRailBtn.id else cards[index-1].id
            card.nextFocusRightId=if(index%columns==columns-1 || index==cards.lastIndex) card.id else cards[index+1].id
            card.nextFocusUpId=if(index<columns) activeLibBtn.id else cards[index-columns].id
            card.nextFocusDownId=if(index+columns<cards.size) cards[index+columns].id else if(index/columns<cards.lastIndex/columns) cards.last().id else next.takeIf { it.isFocusable }?.id ?: prev.takeIf { it.isFocusable }?.id ?: card.id
        }
        val preferredCard=cards[displayed.indexOfFirst { it.id==catalogFocus }.coerceAtLeast(0)]
        val targetGridId=(catalogCards[catalogFocus] ?: cards.first()).id
        railList.forEach { it.nextFocusRightId=targetGridId }
        categoryLibraryButtons.values.forEach { it.nextFocusDownId=targetGridId }
        categoryRefresh?.nextFocusDownId=targetGridId
        when {
            focusNav -> nav[NavTab.CATEGORY.ordinal].requestFocus()
            focusControl=="grid" -> (catalogCards[catalogFocus] ?: preferredCard).requestFocus()
            requestControlFocus(focusControl) -> Unit
            else -> (catalogCards[catalogFocus] ?: preferredCard).requestFocus()
        }
        val savedScroll=scrollPositions[catalogPageKey]
        scroll.viewTreeObserver.addOnGlobalLayoutListener(object: ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if(catalogScroll!==scroll) { if(scroll.viewTreeObserver.isAlive) scroll.viewTreeObserver.removeOnGlobalLayoutListener(this); return }
                if(scroll.height<=0) return
                var changed=false
                cards.chunked(columns).forEach { group ->
                    val captions=group.maxOf { TvStyle.captionHeight(it as LinearLayout) }
                    val target=minOf(((width-dp(12))/TvStyle.POSTER_ASPECT).toInt(),(scroll.height-captions-dp(10)).coerceAtLeast(dp(64)))
                    group.forEach { card -> (card as LinearLayout).getChildAt(0).let { image ->
                        if(image.layoutParams.height!=target) { changed=true; image.layoutParams=image.layoutParams.apply { height=target } }
                    } }
                }
                if(changed) return
                if(scroll.viewTreeObserver.isAlive) scroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                savedScroll?.let { scroll.scrollTo(0,it) }
                (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                    val y=when {
                        line.top<scroll.scrollY -> line.top
                        line.bottom>scroll.scrollY+scroll.height -> if(line.height>=scroll.height) line.top else line.bottom-scroll.height
                        else -> scroll.scrollY
                    }
                    scroll.scrollTo(0,y.coerceAtLeast(0))
                }
                restoringScroll=false
                cardImages.values.forEach { (img,url) -> loadCover(img,url) }
            }
        })
    }
    private fun catalogGrid(body: LinearLayout,focusNav: Boolean,focusType: Boolean=false,loading: Boolean=false,focusControl: String?=null) {
        if(tab==NavTab.HOME && page==1 && collection==null) { renderHome(body,focusNav,focusType,loading); return }
        if(tab==NavTab.CATEGORY) { renderCategoryBrowser(body,focusNav,focusControl,loading); return }
        resumeCards.clear(); catalogCards.clear(); cardImages.clear(); collectionBack=null
        if(collection!=null) {
            val heading=row()
            collectionBack=addButton(heading,"‹ 返回首页") { leaveCollection(); showCatalog() }.apply {
                nextFocusUpId=typeButtons[library.contentType]?.id ?: nav[tab.ordinal].id
                nextFocusDownId=id
            }
            heading.addView(text(when(collection) { "later" -> "稍后看"; "updates" -> "收藏有更新"; "hot" -> "全部热门"; "resume" -> "接着看"; else -> DiscoveryShelves.from(collectionReturn?.items.orEmpty()).firstOrNull { "topic:${it.key}"==collection }?.title ?: "片库" },22f))
            body.addView(heading)
            typeButtons.values.forEach { it.nextFocusDownId=collectionBack!!.id }
        }
        catalogPageKey=when(tab) {
            NavTab.RANKING -> "rank:${selectedRankBoard.slug}:$page"
            else -> "${tab.name}:${collection.orEmpty()}:$page:$query"
        }
        val compactPreview=tab==NavTab.SEARCH || (tab==NavTab.RANKING && resources.configuration.fontScale>1.2f)
        val showPreviewMeta=if(tab==NavTab.SEARCH || tab==NavTab.RANKING) resources.configuration.fontScale<=1.2f else true
        val preview=SeriesPreview(this,compact=compactPreview,metadata=showPreviewMeta); selectionPreview=preview; body.addView(preview,lp(-1,-2).apply { bottomMargin=dp(8) })
        if(tab==NavTab.SEARCH && query.isNotBlank()) body.addView(text("找到 $foundCount 部${library.contentType.label} · ${if(hasMore) "可继续翻页" else "已全部展示"}"+(if(catalogNotice.isBlank()) "" else " · "+catalogNotice.replace(Regex("官网片库 · 已检索 \\d+ 部"),"搜索范围：官网公开片库")),TvStyle.TEXT_META_SP,muted).apply { maxLines=2; setPadding(0,0,0,dp(6)) })
        val scroll=ScrollView(this).apply { isFillViewport=false; isVerticalScrollBarEnabled=false; clipToPadding=false }; catalogScroll=scroll
        val list=column(); scroll.addView(list); body.addView(scroll,lp(-1,0).apply { weight=1f })
        var restoringScroll=true
        val displayed=if(localCatalog()) catalog.drop((page-1)*pageSize).take(pageSize) else if(tab==NavTab.HOME) catalog.filterNot { it.id in library.hidden() } else catalog
        displayed.firstOrNull()?.let { preview.show(it,selectionStatus(it)) }
        val supportsPaging=tab==NavTab.HOME || tab==NavTab.SEARCH || tab==NavTab.RANKING || localCatalog()
        if(displayed.isEmpty()) {
            message(list,if(loading) "正在加载推荐…" else when(tab) { NavTab.SEARCH -> if(query.isBlank()) "输入关键词，用遥控器确认搜索" else "没有找到相关${library.contentType.label}，换个关键词试试"; NavTab.FAVORITES -> "在剧集详情中选择收藏，喜欢的剧就会出现在这里"; NavTab.HISTORY -> "播放过的剧集会自动保存在这里"; else -> "本页没有更多内容" })
            if(supportsPaging && page>1) addButton(list,"上一页") { page--; showCatalog(!localCatalog()) }
            if(supportsPaging && hasMore) addButton(list,"下一页") { page++; showCatalog(!localCatalog()) }
            if(resumeCards.isNotEmpty()) {
                typeButtons.values.forEach { it.nextFocusDownId=resumeCards.first().id }
                resumeCards.forEach { it.nextFocusDownId=it.id }
            }
            if(requestControlFocus(focusControl)) return
            if(focusType) typeButtons[library.contentType]?.requestFocus() else if(collectionBack!=null && !focusNav) collectionBack?.requestFocus() else if(focusNav || resumeCards.isEmpty()) nav[tab.ordinal].requestFocus() else resumeCards.first().requestFocus()
            return
        }
        val cards=mutableListOf<View>(); val count=if(resources.configuration.fontScale>1.2f) 5 else 6; val gap=dp(14); val width=((resources.displayMetrics.widthPixels*.9f-gap*(count-1))/count).toInt()
        displayed.chunked(count).forEach { items ->
            val line=row(); line.gravity=Gravity.TOP
            items.forEachIndexed { columnIndex,item ->
                val card=column(); card.setPadding(dp(6),dp(6),dp(6),dp(9)); focusStyle(card); card.background=TvStyle.cardBackground(this); card.contentDescription=item.title; card.tag=item.id; catalogCards[item.id]=card
                val position=if(tab==NavTab.RANKING) ranking?.positions?.get(item.id) else null
                val artwork=FrameLayout(this); card.addView(artwork,lp(-1,((width-dp(12))/TvStyle.POSTER_ASPECT).toInt()))
                val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER; background=TvStyle.shape(this@MainActivity,bg,radius=TvStyle.RADIUS_SM,borderDp=0); clipToOutline=true; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }; artwork.addView(image,FrameLayout.LayoutParams(-1,-1)); cardImages[item.id]=image to item.cover
                if(tab==NavTab.RANKING) {
                    val rankLabel=position?.rank?.let { "第 $it 名" } ?: "名次暂无"
                    val isTop3=(position?.rank ?: Int.MAX_VALUE)<=3
                    artwork.addView(text(rankLabel,15f,if(isTop3) TvStyle.onAccent else white).apply { setTypeface(null,Typeface.BOLD); setPadding(dp(8),dp(5),dp(8),dp(5)); background=if(isTop3) TvStyle.shape(this@MainActivity,accent,radius=TvStyle.RADIUS_SM,borderDp=0) else TvStyle.shape(this@MainActivity,surface,TvStyle.outline,radius=TvStyle.RADIUS_SM,borderDp=TvStyle.HAIRLINE_DP) },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START))
                    card.contentDescription="$rankLabel，${item.title}，${position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"}"
                }
                card.addView(text(item.title,14f).apply { maxLines=2; minLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(7),dp(3),0) },lp(-1,-2).apply { weight=1f })
                val progress=if(tab==NavTab.HISTORY || collection=="resume") library.progress(item.id) else null
                val badge=text(if(tab==NavTab.FAVORITES) favoriteBadgeText(item.id) else if(tab==NavTab.RANKING) position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无" else if(progress!=null) if(library.watched(item.id)) "整剧已看完" else "第 ${progress.episodeIndex+1} 集 · ${formatTime(progress.position)}" else item.badge,TvStyle.TEXT_BADGE_SP,if(tab==NavTab.RANKING || tab==NavTab.FAVORITES) accent else muted).apply { maxLines=1; minLines=1; minHeight=dp(19); ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),0,0,0) }
                card.addView(badge,lp(-1,-2)); if(tab==NavTab.FAVORITES) favoriteBadges[item.id]=badge
                card.setOnClickListener { catalogFocus=item.id; openDetail(item,tab==NavTab.HISTORY || collection=="resume" || collection=="updates") }
                card.setOnLongClickListener { catalogFocus=item.id; quickActions(item,card); true }
                card.setOnKeyListener { _,key,event ->
                    if(key==KeyEvent.KEYCODE_MENU) { if(event.action==KeyEvent.ACTION_UP) { catalogFocus=item.id; quickActions(item,card) }; true }
                    else if(key==KeyEvent.KEYCODE_DPAD_DOWN && cards.indexOf(card)/count==cards.lastIndex/count) {
                        val target=card.rootView.findViewById<View>(card.nextFocusDownId)
                        if(target!=null && target!==card && target.isFocusable) { if(event.action==KeyEvent.ACTION_DOWN) target.requestFocus(); true } else false
                    } else false
                }
                card.setOnFocusChangeListener { _,focused -> TvStyle.applyFocusElevation(card,focused); if(focused) { catalogFocus=item.id; if(!restoringScroll) loadCover(image,item.cover); preview.show(item,selectionStatus(item)); if(!restoringScroll) scroll.post { scroll.smoothScrollTo(0,when { line.top<scroll.scrollY -> line.top; line.bottom>scroll.scrollY+scroll.height -> (line.bottom-scroll.height).coerceAtLeast(0); else -> scroll.scrollY }) } } }
                // The row measures its tallest card, then stretches siblings to keep badges aligned.
                line.addView(card,lp(width,-1).apply { if(columnIndex<count-1) rightMargin=gap }); cards+=card
            }
            list.addView(line,lp(-1,-2).apply { bottomMargin=dp(10) })
        }
        val paging=row(); paging.gravity=Gravity.CENTER
        var prev: View?=null; var next: View?=null
        if(supportsPaging) {
            val pageFocusControl=if(tab==NavTab.RANKING) "grid" else null
            prev=addButton(paging,"上一页") { if(page>1) { page--; catalogFocus=""; showCatalog(!localCatalog(),focusControl=pageFocusControl) } }.apply { isEnabled=page>1; isFocusable=page>1; alpha=if(page>1) 1f else .4f }
            paging.addView(text(if(localCatalog()) "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页" else if(tab==NavTab.RANKING && ranking!=null) "第 $page / ${ranking!!.totalPages} 页" else "第 $page 页",14f,muted).apply { gravity=Gravity.CENTER },lp(dp(if(tab==NavTab.RANKING) 135 else 95),dp(44)))
            next=addButton(paging,"下一页") { if(hasMore) { page++; catalogFocus=""; showCatalog(!localCatalog(),focusControl=pageFocusControl) } }.apply { isEnabled=hasMore; isFocusable=hasMore; alpha=if(hasMore) 1f else .4f }
            if(collection=="hot" && !hasMore && collectionReturn?.hasMore==true) {
                next=addButton(paging,"下一批热门") { val nextPage=(collectionReturn?.loadedPages ?: 1)+1; collection=null; collectionReturn=null; page=nextPage; catalogFocus=""; showCatalog(true) }
            }
            body.addView(paging,lp(-1,dp(50)))
            listOfNotNull(prev,next).forEach { it.nextFocusUpId=cards.last().id; it.nextFocusDownId=it.id }
        }
        val activeRankGroupBtn=if(tab==NavTab.RANKING) rankGroupButtons[selectedRankBoard.group] else null
        val activeRankBoardBtn=if(tab==NavTab.RANKING) rankBoardButtons[selectedRankBoard.slug] else null
        cards.forEachIndexed { index,card ->
            card.nextFocusLeftId=if(index%count==0) card.id else cards[index-1].id
            card.nextFocusRightId=if(index%count==count-1 || index==cards.lastIndex) card.id else cards[index+1].id
            card.nextFocusUpId=if(index<count) (searchInput?.id ?: collectionBack?.id ?: activeRankBoardBtn?.id ?: typeButtons[library.contentType]?.id ?: rankRefresh?.id ?: favoriteFolderButton?.id ?: tabAccountButton?.id ?: favoriteCheck?.id ?: historyManage?.id ?: resumeCards.getOrNull(minOf(index,2))?.id ?: nav[tab.ordinal].id) else cards[index-count].id
            card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else if(index/count<cards.lastIndex/count) cards.last().id else next?.takeIf { it.isFocusable }?.id ?: prev?.takeIf { it.isFocusable }?.id ?: card.id
        }
        nav.forEach { it.nextFocusDownId=if(tab==NavTab.SEARCH && inlineContentFilters()) searchInput!!.id else activeRankGroupBtn?.id ?: typeButtons[library.contentType]?.id ?: rankRefresh?.id ?: favoriteFolderButton?.id ?: tabAccountButton?.id ?: favoriteCheck?.id ?: historyManage?.id ?: cards.first().id }
        if(tab==NavTab.RANKING) {
            rankBoardButtons.values.forEach { it.nextFocusDownId=cards.first().id }
        } else {
            rankRefresh?.nextFocusDownId=cards.first().id
        }
        favoriteFolderButton?.nextFocusDownId=cards.first().id
        tabAccountButton?.nextFocusDownId=cards.first().id
        historyManage?.nextFocusDownId=cards.first().id
        favoriteCheck?.nextFocusDownId=cards.first().id
        collectionBack?.nextFocusDownId=cards.first().id
        resumeCards.forEachIndexed { index,v -> v.nextFocusDownId=cards[minOf(index,cards.lastIndex)].id }
        if(resumeCards.isNotEmpty()) cards.take(count).forEachIndexed { index,v -> v.nextFocusUpId=resumeCards[minOf(index,resumeCards.lastIndex)].id }
        else homeUpdates?.let { updates -> updates.nextFocusUpId=typeButtons[library.contentType]?.id ?: nav[NavTab.HOME.ordinal].id; updates.nextFocusDownId=cards.first().id; cards.take(count).forEach { it.nextFocusUpId=updates.id } }
        typeButtons.values.forEach { it.nextFocusDownId=searchInput?.id ?: collectionBack?.id ?: resumeCards.firstOrNull()?.id ?: homeUpdates?.id ?: cards.first().id }
        searchInput?.nextFocusDownId=cards.first().id
        searchButton?.nextFocusDownId=cards[minOf(4,cards.lastIndex)].id
        searchActions.forEach { it.nextFocusDownId=cards[minOf(4,cards.lastIndex)].id }
        if(requestControlFocus(focusControl)) Unit
        else if(focusType) typeButtons[library.contentType]?.requestFocus() else if(focusNav) nav[tab.ordinal].requestFocus()
        else if(resumeCards.isNotEmpty() && (catalogFocus.isEmpty() || catalogFocus.startsWith("resume:"))) (resumeCards.firstOrNull { it.tag==catalogFocus } ?: resumeCards.first()).requestFocus()
        else cards[displayed.indexOfFirst { it.id==catalogFocus }.coerceAtLeast(0)].requestFocus()
        val savedScroll=scrollPositions[catalogPageKey]
        // Caption measurements are valid after layout, not merely after posting a runnable.
        scroll.viewTreeObserver.addOnGlobalLayoutListener(object: ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if(catalogScroll!==scroll) { if(scroll.viewTreeObserver.isAlive) scroll.viewTreeObserver.removeOnGlobalLayoutListener(this); return }
                if(scroll.height<=0) return
                var changed=false
                cards.chunked(count).forEach { group ->
                    val captions=group.maxOf { TvStyle.captionHeight(it as LinearLayout) }
                    val target=minOf(((width-dp(12))/TvStyle.POSTER_ASPECT).toInt(),(scroll.height-captions-dp(10)).coerceAtLeast(dp(48)))
                    group.forEach { card -> (card as LinearLayout).getChildAt(0).let { image ->
                        if(image.layoutParams.height!=target) { changed=true; image.layoutParams=image.layoutParams.apply { height=target } }
                    } }
                }
                if(changed) return
                if(scroll.viewTreeObserver.isAlive) scroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                savedScroll?.let { scroll.scrollTo(0,it) }
                (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                    val y=when {
                        line.top<scroll.scrollY -> line.top
                        line.bottom>scroll.scrollY+scroll.height -> if(line.height>=scroll.height) line.top else line.bottom-scroll.height
                        else -> scroll.scrollY
                    }
                    scroll.scrollTo(0,y.coerceAtLeast(0))
                }
                restoringScroll=false
                cardImages.values.forEach { (img,url) -> loadCover(img,url) }
            }
        })
    }
    private fun selectionStatus(series: Series): String {
        val progress=library.progress(series.id)
        val folder=if(account.status().signedIn) account.favoriteFolder(series.id) else ""
        return listOf(if(library.favorite(series.id)) (if(folder.isNotBlank()) "已收藏 · $folder" else "已收藏") else "",if(library.queued(series.id)) "稍后看" else "",
            if(library.watched(series.id)) "整剧已看完" else progress?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
    }
    private fun favoriteBadgeText(id: String): String {
        val folder=if(account.status().signedIn) account.favoriteFolder(id) else ""
        val update=library.favoriteLabel(id)
        return if(folder.isNotBlank()) "$folder · $update" else update
    }
    private fun favoriteStatusText(): String {
        val status=account.status()
        val accountHint=if(status.signedIn) "云端已登录：${status.name} · ${status.message}" else "未登录 · 点击右上角「扫码登录同步」同步红果收藏与进度"
        return "${favoriteMonitor.status} · $accountHint"
    }
    private fun renderHome(body: LinearLayout,focusNav: Boolean,focusType: Boolean,loading: Boolean) {
        homeScreen?.let { homePosition=it.capturePosition() }
        homeUpdateCount=library.updatedFavorites()
        val preview=SeriesPreview(this,compact=false,metadata=true,onLoadCover=::loadCover); selectionPreview=preview
        val top=if(inlineContentFilters()) nav[NavTab.HOME.ordinal] else typeButtons.getValue(library.contentType)
        val home=HomeScreen(this,top,preview,::loadCover,{ item,label -> preview.show(item,if(label.startsWith("第 ")) selectionStatus(item) else listOf(label,selectionStatus(item)).filter { it.isNotBlank() }.joinToString(" · ")) },
            { item,resume -> openDetail(item,resume) },::quickActions,{ catalogFocus=it },{ id ->
                typeButtons.values.forEach { it.nextFocusDownId=id }
                if(inlineContentFilters()) nav.forEach { it.nextFocusDownId=id }
            })
        homeScreen=home; body.addView(home,lp(-1,0).apply { weight=1f })
        val hot=catalog.filterNot { it.id in library.hidden() }
        home.render(homeShelves(),catalogFocus,!focusNav && !focusType,
            if(hasMore) { { page=loadedPages+1; catalogFocus=""; showCatalog(true) } } else null,homePosition,
            openCategories={ openCategoryBrowser(CategoryLibrary.fromContentType(library.contentType)) })
        home.refresh.text=if(loading) if(homeFromCache) "已显示上次内容 · 正在更新片库…" else "正在发现好故事…" else "刷新片库 · 已载入 ${catalog.size} 部"+(if(catalogNotice.isBlank()) "" else " · $catalogNotice")
        home.refresh.setOnClickListener { showCatalog(true) }
        typeButtons.values.forEach { it.nextFocusDownId=home.firstId() }
        if(inlineContentFilters()) nav.forEach { it.nextFocusDownId=home.firstId() }
        if(focusNav) nav[NavTab.HOME.ordinal].requestFocus() else if(focusType) typeButtons.getValue(library.contentType).requestFocus()
        if(hot.isNotEmpty() && !homeContentLogged) {
            homeContentLogged=true
            body.post { android.util.Log.i("HongguoTV","Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}") }
        }
        if(launchStarted>0) {
            val started=launchStarted; launchStarted=0
            body.post { android.util.Log.i("HongguoTV","Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}") }
        }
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
        return listOf(HomeScreen.Shelf("hot","热门发现",hot.map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) }))+personal+DiscoveryShelves.channels(hot).filterNot { it.key=="hot" }.map { shelf ->
            HomeScreen.Shelf(shelf.key,shelf.title,
                shelf.items.map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) },
                null)
        }
    }
    private fun refreshLibraryCards(changedId: String,removed: Boolean=false) {
        if(screen!="catalog") return
        val home=homeScreen
        if(home!=null) { home.updateShelves(homeShelves(),requestFocus=true); home.refreshSelection(); return }
        if(removed && (localCatalog() || tab==NavTab.HOME)) {
            val oldIds=catalogCards.keys.toList(); val index=oldIds.indexOf(changedId).coerceAtLeast(0)
            if(localCatalog()) {
                catalog=localItems(); page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=page*pageSize<catalog.size
            }
            val remaining=if(localCatalog()) catalog.drop((page-1)*pageSize).take(pageSize) else catalog.filterNot { it.id in library.hidden() }
            catalogFocus=remaining.getOrNull(index.coerceAtMost((remaining.size-1).coerceAtLeast(0)))?.id.orEmpty()
            val y=catalogScroll?.scrollY ?: 0; scrollPositions[catalogPageKey]=y
            artwork.cancelPage(); favoriteBadges.clear()
            catalogBody?.let { body -> body.removeAllViews(); catalogGrid(body,false) }
        } else {
            catalog.firstOrNull { it.id==changedId }?.let { selectionPreview?.show(it,selectionStatus(it)) }
            favoriteBadges[changedId]?.text=library.favoriteLabel(changedId)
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
        favoriteBadges.forEach { (id,label) -> val value=favoriteBadgeText(id); if(label.text.toString()!=value) label.text=value }
        favoriteStatus?.text=favoriteStatusText()
        favoriteCheck?.text=if(favoriteMonitor.running) "正在检查…" else "检查更新"
        homeUpdates?.text="收藏更新 ${library.updatedFavorites()} 部"
        val home=homeScreen
        if(screen=="catalog" && tab==NavTab.HOME && page==1 && collection==null && home!=null && library.updatedFavorites()!=homeUpdateCount) {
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
        lateinit var danmakuSetting: TextView
        danmakuSetting=setting(playback,"弹幕设置  ·  ${if(danmaku.enabled) "已开启" else "已关闭"}") {
            danmaku.showSettings(danmakuSetting) {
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
            val d=AlertDialog.Builder(this).setTitle("开源许可").setMessage("本原生版以 GPL-3.0 发布。\n内容协议与加密处理移植自 drpys（22261ad）。\nAndroidX Media3 / OkHttp：Apache-2.0\nKotlin：Apache-2.0\nBouncy Castle：MIT\n完整源码和许可证见 GitHub：N3urda/hongguoTV-updates。").setPositiveButton("关闭",null).create()
            showTrackedModal(d,license)
        }
        val left=listOf(qualityButton,defaultSpeed,frame,autoNextButton,danmakuSetting); val right=listOf(playbackCacheButton,accountSetting,backup,hidden,updates,license)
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
        nextSeasonDetail=null
        currentCollection=library.seasonCollection(series.id)
        pendingDetail=series; detailAutoplay=autoplay
        invalidatePage(); releaseCatalogViews(); screen="detail"; directPlayback=resume; detail=null; synopsisExpanded=false
        val body=base(series.title); message(body,"正在加载剧集…")
        work({ repository.detail(series) }, { result ->
            detail=result; library.observeFavorite(series.id,trackedEpisodesFor(series.id,result.episodes.size,currentCollection),System.currentTimeMillis(),acknowledge=true)
            val progress=library.progress(series.id)
            val target=ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true,progress?.episodeIndex)
            episodeIndex=target.index; group=episodeIndex/20
            if(resume) { playEpisode(target.index,target.position,autoplay=detailAutoplay); loadSeasonCollection(result.series,result.episodes.size) }
            else showDetail(false)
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
        loadSeasonCollection(data.series,data.episodes.size)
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
        cancelCachePrefetch()
        val data=detail ?: return
        if(data.episodes.isEmpty()) return
        val playbackStarted=android.os.SystemClock.elapsedRealtime()
        val reuse=screen=="player" && player!=null && playerView!=null && !recovering && !playError
        library.setWatched(data.series.id,false)
        val selectedIndex=index.coerceIn(0,data.episodes.lastIndex)
        if(!recovering) decoderFallbackQuality=null
        val maxQuality=decoderFallbackQuality ?: library.maxQuality
        val prefetched=if(!recovering) preparedNext.take("${data.episodes[selectedIndex]}:$maxQuality") else null
        val matchedPrefetchItem=if(reuse && position==0L && prefetched!=null && prefetchMediaItem?.mediaId==data.episodes[selectedIndex]) prefetchMediaItem else null
        val prefetchedSource=matchedPrefetchItem?.let { preloadManager?.getMediaSource(it) }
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
            main.removeCallbacks(hideHud); cancelPendingSeek(); cancelDeferredBuffering()
        } else {
            outgoingVideos=emptyList()
            stalePreloadItems=emptyList()
            releasePlayer(preserveDecoderFallback=recovering)
        }
        switchingSeason=false
        prewarmedProfileKey=""
        if(!reuse) artwork.cancelPage(clearMemory=true)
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
            playbackTitle=text("",23f).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END; setTypeface(null,Typeface.BOLD) }; dock.addView(playbackTitle)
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
                if(preparedNext.complete(ticket,key,entry.remote)) {
                    prefetchedFor=key
                    prefetchMediaItem=null
                    preloadCompletedItem=null
                } else {
                    retirePlaylistVideo(p,entry.remote)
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
                val load=DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000,45_000,250,1_000)
                    .setBackBuffer(10_000,true)
                    .setTargetBufferBytes(16*1024*1024)
                    .build()
                val renderers=androidx.media3.exoplayer.DefaultRenderersFactory(this).setEnableDecoderFallback(true)
                // Shared builder keeps sample preloading and playback on the same allocator/looper.
                val builder=DefaultPreloadManager.Builder(this) { _: Int -> DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(3000) }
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
                            if(cur+1<livePlayer.mediaItemCount) {
                                trimPlaylistRange(livePlayer,cur+1,livePlayer.mediaItemCount,parkNext=false)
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
                    player=created; playerView?.player=created
                    created.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
                    created.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
                    created.setHandleAudioBecomingNoisy(true)
                    created.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS)
                    created.setSeekBackIncrementMs(10_000L)
                    created.setSeekForwardIncrementMs(10_000L)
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
                            // 1. Save outgoing episode progress ONCE using captured outgoing position / activeDurationMs
                            if(prev!=null && playbackReady) {
                                val outDetail=detail
                                if(outDetail!=null && outDetail.series.id==prev.seriesId && prev.episodeIndex in outDetail.episodes.indices) {
                                    val dur=activeDurationMs.coerceAtLeast(0L)
                                    val pos=if(auto && dur>0L) dur else capturedOutgoingPosMs.coerceAtLeast(0L)
                                    library.save(WatchProgress(outDetail.series,prev.episodeId,prev.episodeIndex,pos,dur,auto,System.currentTimeMillis()))
                                    lastSaved=android.os.SystemClock.elapsedRealtime()
                                }
                            }

                            // 2. Check sleepTimer on REASON_AUTO (safety net for afterMinutes boundary races)
                            val sleepTriggered=auto && sleepTimer.episodeEnded()

                            // 3. Promote next (including atomic cross-season promotion if crossing season boundary)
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
                                library.observeFavorite(nextSeason.series.id,trackedEpisodesFor(nextSeason.series.id,nextSeason.episodes.size,currentCollection),System.currentTimeMillis(),acknowledge=true)
                                loadSeasonCollection(nextSeason.series,nextSeason.episodes.size)
                                if(auto && !sleepTriggered) {
                                    val epInfo=if(nextSeason.episodes.isNotEmpty()) "（共 ${nextSeason.episodes.size} 集）" else ""
                                    Toast.makeText(this@MainActivity,"自动连播下一季：${nextSeason.series.title}$epInfo",Toast.LENGTH_SHORT).show()
                                }
                            }

                            // 4. Update active playback state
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
                            prewarmedProfileKey=""; decoderFallbackQuality=null
                            firstReadyLogged=true; firstFrameLogged=true
                            cancelCachePrefetch(); cancelDeferredBuffering()

                            // 5. Remove next.preloadItem from preloadManager AFTER ExoPlayer has called createPeriod() (#90 #1):
                            // On REASON_AUTO, createPeriod() already ran before this callback; on REASON_SEEK, wait for
                            // playbackLooper FIFO barrier past MSG_SEEK_TO so PreloadMediaSource samples are never discarded!
                            next.preloadItem?.let { item ->
                                if(auto) {
                                    preloadManager?.remove(item)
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

                            // 6. Prune playlist: immediately prune 0 until cur on cross-season promotion,
                            // otherwise prune BOTH ends to [cur - 1, cur, cur + 1]
                            val cur=created.currentMediaItemIndex
                            if(cur>=0) {
                                if(crossedSeason) {
                                    if(cur>0) trimPlaylistRange(created,0,cur,parkNext=false)
                                } else {
                                    if(cur>1) trimPlaylistRange(created,0,cur-1,parkNext=false)
                                }
                                val curAfter=created.currentMediaItemIndex
                                if(curAfter>=0 && curAfter+2<created.mediaItemCount) {
                                    trimPlaylistRange(created,curAfter+2,created.mediaItemCount,parkNext=false)
                                }
                            }
                            cancelStalePendingPrefetch(created)

                            // 7. Update title / HUD / MediaSession / Danmaku without invalidatePage or artwork.cancelPage
                            detail?.let { curDetail -> playbackTitle.text="${curDetail.series.title}  ·  第 ${episodeIndex+1} 集" }
                            if(hud.visibility==View.VISIBLE) updatePlaybackText()
                            syncMediaSession()
                            danmaku.notifyPlayerStateChanged(discontinuity=true)
                            android.util.Log.i("HongguoTV","Gapless transition episode=${episodeIndex+1} reason=$reason crossSeason=$crossedSeason playlistSize=${created.mediaItemCount}")

                            if(sleepTriggered) {
                                created.pause()
                                stopForSleep(save=false)
                                return
                            }

                            // 8. Re-sync playlist with updated policy and trigger prefetch for N+2
                            syncQueuedNextWithPolicy()
                            maybePrefetch()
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
                            if(alive() && activeEntry!=null && (created.currentMediaItem==null || created.currentMediaItem?.mediaId==activeEntry?.episodeId)) {
                                playerFailure(error)
                            }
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
    private fun videoSource(remote: RemoteVideo,item: MediaItem)=ProgressiveMediaSource.Factory { VideoDataSource(remote) }.createMediaSource(item)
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
            if(activeItem==null) {
                preloadManager?.reset()
            } else {
                prefetchMediaItem?.takeIf { it!=activeItem }?.let { preloadManager?.remove(it) }
                preloadCompletedItem?.takeIf { it!=activeItem && it!=prefetchMediaItem }?.let { preloadManager?.remove(it) }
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
            prefetchAttempts<3 && (prefetchAttempts==0 || now-prefetchAttemptAt>=15_000) &&
            !networkMetered() && networkAvailable()
        if(!canStartPrefetch && readySince>0L && elapsedSinceReady>=1_500L && prewarmedProfileKey!=key &&
            prefetchJob?.isDone!=false && !networkMetered() && networkAvailable()
        ) {
            prewarmedProfileKey=key
            profilePrewarmScope?.cancelAsync(io); profilePrewarmJob?.cancel(true)
            val scope=RequestScope(); profilePrewarmScope=scope
            profilePrewarmJob=prefetchWorker.submit {
                runCatching { scope.run { PlaybackDeviceSession.shared.prewarmFreshProfile(prefetchHttp) } }
            }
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
        panel=false; controls.visibility=View.GONE; controls.clearFocus(); hud.visibility=View.INVISIBLE
    }
    private fun showHud() {
        if(screen!="player") return
        hud.visibility=View.VISIBLE; updatePlaybackText(); main.removeCallbacks(hideHud)
        if(!panel && player?.isPlaying==true) main.postDelayed(hideHud,4500)
    }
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
        playbackText.text="$state  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $quality  ·  ${PlaybackSpeed.label(p.playbackParameters.speed)}"+(if(sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else "")
        progressBar.progress=if(duration>0) (position*1000/duration).toInt().coerceIn(0,1000) else 0
        progressBar.secondaryProgress=if(duration>0) (p.bufferedPosition.coerceAtLeast(0)*1000/duration).toInt().coerceIn(0,1000) else 0
    }
    private fun requestPlayback(play: Boolean) {
        if(switchingSeason) return
        requestedAutoplay=play; pausedForLifecycle=!play
        if(play) sleepStopped=false
        if(!play) { player?.pause(); retryAutoplay=false; saveProgress() }
        else if(playError) { playEpisode(episodeIndex,retryPosition,true); return }
        else if(episodePanel==null) { if(player?.playbackState==Player.STATE_ENDED) player?.seekTo(0); player?.play(); syncQueuedNextWithPolicy() }
        if(!play || episodePanel!=null) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHud(); updatePlaybackText(); syncMediaSession(); if(panel && episodePanel==null) showPanel()
    }
    private fun togglePlayback()=requestPlayback(!(if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay))
    private fun seekTo(position: Long) {
        if(switchingSeason) return
        val p=player ?: return; if(!playbackReady || p.duration<=0) return
        cancelPendingSeek()
        p.seekTo(position.coerceIn(0,(p.duration-500).coerceAtLeast(0))); danmaku.notifyPlayerStateChanged(discontinuity=true); updatePlaybackText(); syncMediaSession(); showHud()
    }
    private fun skipEpisode(direction: Int) {
        if(!foreground || screen!="player" || switchingSeason) return
        val data=detail ?: return
        val target=episodeIndex+direction
        if(target !in data.episodes.indices) return
        val p=player
        if(p!=null && !playError) {
            val cur=p.currentMediaItemIndex
            val targetIdx=cur+direction
            if(cur>=0 && targetIdx in 0 until p.mediaItemCount) {
                val entry=p.getMediaItemAt(targetIdx).localConfiguration?.tag as? QueuedEntry
                val expectedQuality=decoderFallbackQuality ?: library.maxQuality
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
                    if(panel) hidePlaybackOverlay()
                    if(direction>0) p.seekToNextMediaItem() else p.seekToPreviousMediaItem()
                    if(requestedAutoplay && !pausedForLifecycle && episodePanel==null && !sleepStopped) {
                        p.play()
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
        if(switchingSeason) return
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
            tvTools.choose("播放设置",listOf("倍速 ${PlaybackSpeed.label(library.playbackSpeed)}","清晰度 ${library.maxQuality}P","画面 ${library.frameMode.label}","定时 ${sleepTimer.label()}","弹幕设置 (${if(danmaku.enabled) "开" else "关"})","从头播放"),more,{ choice ->
                main.post {
                    if(screen=="player" && more.isAttachedToWindow) when(choice) {
                        0 -> showSpeedPicker(more)
                        1 -> showQualityPicker(more,true)
                        2 -> showFramePicker(more,true)
                        3 -> showSleepPicker(more)
                        4 -> danmaku.showSettings(more) { danmakuBtn.text="弹幕 ${if(danmaku.enabled) "开" else "关"}" }
                        5 -> { seekTo(0); hidePanel() }
                    }
                }
            })
        }.apply { tag="playback-settings" }
        play.requestFocus()
    }
    private fun showSpeedPicker(anchor: TextView,inPlayer: Boolean=true) {
        if(speedDialog!=null) return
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
            speedDialog=null
            if(anchor.isAttachedToWindow) { anchor.requestFocus(); if(inPlayer) showHud() }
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
                else { resumeOnClose=false; episodePanel?.dismiss(); playEpisode(selected) }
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
                    episodePanel?.dismiss()
                    showSeasonPicker(collection,anchor,inPlayer=true) { restoreAfterModal() }
                }
            },
        )
        episodePanel=next; next.show()
    }
    private fun hidePanel() { if(playError) return; panel=false; controls.visibility=View.GONE; controls.clearFocus(); showHud() }
    private fun formatTime(millis: Long): String { val seconds=(millis.coerceAtLeast(0)/1000); return "%02d:%02d".format(seconds/60,seconds%60) }
    private fun saveProgress(completed: Boolean=false) {
        val p=player ?: return; val data=detail ?: return; if(!playbackReady || episodeIndex !in data.episodes.indices) return
        val pos=(pendingSeek ?: p.currentPosition).coerceAtLeast(0)
        library.save(WatchProgress(data.series,data.episodes[episodeIndex],episodeIndex,pos,p.duration.coerceAtLeast(0),completed || p.playbackState==Player.STATE_ENDED,System.currentTimeMillis()))
    }
    private fun releasePlayer(preserveDecoderFallback: Boolean=false,syncClose: Boolean=false) {
        switchingSeason=false
        prewarmedProfileKey=""
        if(!preserveDecoderFallback) decoderFallbackQuality=null
        if(::danmaku.isInitialized) danmaku.foreground(false)
        cancelDeferredBuffering(); cancelRecovery(); cancelCachePrefetch(sync=syncClose); mediaSession.deactivate(); tvTools.close(); dismissModals()
        val oldPanel=episodePanel; episodePanel=null; oldPanel?.dismiss()
        main.removeCallbacks(hideHud); cancelPendingSeek()
        playerGeneration++
        playerListener?.let { player?.removeListener(it) }; playerListener=null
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
                    KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                    KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1)
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1)
                    KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1,0)
                    KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1,0)
                    else -> togglePlayback()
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
        if(!library.isLoaded) return
        when(screen) {
            "player" -> if(!switchingSeason) { val position=currentPosition(); val autoplay=player?.playWhenReady==true && !pausedForLifecycle; playEpisode(episodeIndex,position,autoplay) }
            "detail" -> if(detail!=null) showDetail(false)
            else -> showCatalog()
        }
    }
    override fun onResume() {
        super.onResume(); foreground=true; main.removeCallbacks(tick); main.post(tick)
        if(library.isLoaded && accountReady) {
            reconcileForegroundAfterReady(fromAccountRestore=false)
        } else libraryLoadError?.let(::showLibraryError)
        if(library.isLoaded && screen=="player" && !restoreStoppedPage) {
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
        foreground=false; main.removeCallbacks(tick); saveProgress(); cancelPendingSeek(); cancelDeferredBuffering(); cancelRecovery(); cancelPrefetch(); cancelCachePrefetch(); mediaSession.deactivate()
        sleepTimer.cancel(); favoriteMonitor.stop(); detailAutoplay=false; requestedAutoplay=false; pausedForLifecycle=true
        if(::danmaku.isInitialized) danmaku.foreground(false)
        player?.pause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        library.flush(); account.requestSync(); super.onPause()
    }
    override fun onStop() {
        restoreStoppedPage=true; generation++; cancelWork(); tvTools.close(); dismissModals()
        if(screen=="player") {
            if(switchingSeason && pendingDetail!=null) {
                // Preserve pending cross-season target across stop/resume instead of reverting to old season.
                releasePlayer()
                screen="detail"; detail=null; directPlayback=true
            } else {
                startPosition=currentPosition(); saveProgress(); releasePlayer()
            }
        }
        artwork.cancelPage(clearMemory=true); library.flush(); super.onStop()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if(::artwork.isInitialized) artwork.trimMemory(level)
        if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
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
        artwork.close(); releaseCatalogViews(); mediaSession.release(); main.removeCallbacksAndMessages(null)
        io.shutdownNow(); prefetchWorker.shutdownNow(); cachePrefetchWorker.shutdownNow()
        Thread({ repository.http.dispatcher.cancelAll(); repository.http.connectionPool.evictAll(); repository.http.dispatcher.executorService.shutdown() },"hongguotv-network-cleanup").start()
        super.onDestroy()
    }
}
