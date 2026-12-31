// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.Player
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RequestScope
import com.hongguotv.core.TimedComments
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import okhttp3.OkHttpClient

/**
 * Dedicated Real-Time SurfaceView Danmaku Engine (`THREAD_PRIORITY_DISPLAY`):
 * 1. Bypasses `Looper.getMainLooper()` and `ViewRootImpl` traversals completely during playback:
 *    a dedicated real-time `HandlerThread("hongguotv-danmaku-render", THREAD_PRIORITY_DISPLAY)` owns its
 *    own hardware-VSYNC `Choreographer` and draws directly to a translucent `MediaOverlay` `SurfaceView`
 *    via `SurfaceHolder.lockHardwareCanvas()` (`HardwareRenderer`), so UI-thread messages or ExoPlayer
 *    listener callbacks can NEVER delay a danmaku VSYNC frame.
 * 2. Display VSYNC period quantization snaps normal consecutive VSYNC deltas to the exact panel refresh
 *    interval (50Hz / 59.94Hz / 60Hz / 120Hz), eliminating `DispSync` timestamp phase micro-judder.
 * 3. `DanmakuLayout.assign`, `Paint.measureText`, stroked-CJK `Bitmap` pre-rasterization, and
 *    `Bitmap.prepareToDraw()` GPU texture upload all run ahead-of-time on `prepWorker`; when no bullets
 *    are on screen, the surface clears once and idles at 0% GPU / 0 BufferQueue swaps.
 */
class TvDanmaku(
    private val activity: Activity,
    http: OkHttpClient,
    private val player: () -> Player?,
    private val identity: () -> Pair<String, String>?,
    private val isForeground: () -> Boolean = { true },
    private val styleDialog: (AlertDialog) -> Unit = {},
    private val cancelExecutor: Executor? = null,
) {
    private companion object {
        const val DEFAULT_FONT_DP = 22
        const val DEFAULT_TRAVEL_MS = 8500
        const val DEFAULT_OPACITY = 85
        const val DEFAULT_STROKE_DP = 2
        const val MAX_LANES = 8
        const val POOL_SIZE = 36
        const val MAX_FREE_SLABS = 56
        const val MAX_READY_SLABS = 48
        const val PREWARM_AHEAD_MS = 12_000L
        const val SLAB_WIDTH_STEP = 128
        const val SEEK_RESET_THRESHOLD_MS = 1800.0
        const val DRIFT_SNAP_FUTURE_ONLY_MS = 250.0
        const val PLL_GAIN = 0.045
        const val BUFFER_PAUSE_DEBOUNCE_MS = 450L
        const val DEFAULT_VSYNC_NANOS = 16_666_667L
    }

    private data class StyleConfig(
        val generation: Int,
        val viewportWidth: Int,
        val viewportHeight: Int,
        val textSizePx: Int,
        val strokePx: Int,
        val padPx: Int,
        val textHeightPx: Int,
        val slotHeightPx: Int,
        val lineHeightPx: Int,
        val textBaseline: Float,
        val region: DanmakuRegion,
        val lanes: Int,
        val travelMs: Int,
        val gapPx: Int,
        val alphaInt: Int,
        val merge: Boolean,
        val density: DanmakuDensity,
    )

    private data class PlayerSample(
        val ticket: Int,
        val hasPlayer: Boolean,
        val enabled: Boolean,
        val active: Boolean,
        val positionMs: Long,
        val speed: Double,
        val playWhenReady: Boolean,
        val playbackState: Int,
        val isPlaying: Boolean,
        val discontinuity: Boolean,
        val forceRespawn: Boolean,
    )

    private class BitmapSlab(
        val bitmap: Bitmap,
        val bucketWidth: Int,
        val height: Int,
    )

    private data class RasterizedItem(
        val key: String,
        val slab: BitmapSlab,
    )

    private class ActiveBullet {
        var bullet: ScheduledDanmaku? = null
        var slab: BitmapSlab? = null
        var drawW = 0
        var drawH = 0
        var topY = 0f
        var padX = 0f
        var textBaseline = 0f
        var currentX = 0.0
        var endX = 0.0
        var pxPerMediaMs = 0.0
    }

    private val main = Handler(Looper.getMainLooper())
    private val constrainedRam: Boolean = run {
        val am = activity.applicationContext.getSystemService(android.app.ActivityManager::class.java)
        val info = android.app.ActivityManager.MemoryInfo()
        val totalMem = if (am != null) { am.getMemoryInfo(info); info.totalMem } else 0L
        am?.isLowRamDevice == true || (totalMem in 1L..(2600L * 1024L * 1024L))
    }
    private val maxFreeSlabs = if (constrainedRam) 24 else MAX_FREE_SLABS
    private val maxReadySlabs = if (constrainedRam) 20 else MAX_READY_SLABS

    private val renderThreadLock = Any()
    @Volatile private var renderThread: HandlerThread? = null
    @Volatile private var renderHandler: Handler? = null

    private fun ensureRenderHandler(): Handler? {
        if (destroyed) return null
        renderHandler?.let { return it }
        synchronized(renderThreadLock) {
            if (destroyed) return null
            renderHandler?.let { return it }
            val thread = HandlerThread("hongguotv-danmaku-render", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
            val handler = Handler(thread.looper)
            renderThread = thread
            renderHandler = handler
            return handler
        }
    }

    private fun postRender(createIfNeeded: Boolean = false, task: () -> Unit): Boolean {
        if (destroyed) return false
        val h = if (createIfNeeded) ensureRenderHandler() else renderHandler
        return h?.post(task) == true
    }

    private val netWorker = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "hongguotv-danmaku-net")
    }
    private val prepWorker = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "hongguotv-danmaku-prep")
    }

    // Thread-confined to prepWorker: never accessed on UI thread or renderThread.
    private val workerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        color = Color.WHITE
    }
    private val workerOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(235, 0, 0, 0)
    }
    private val workerCanvas = Canvas()
    private val workerWidthCache = HashMap<String, Float>(512)
    private var workerStyleSig = ""

    private val freeSlabs = ConcurrentLinkedDeque<BitmapSlab>()
    private val freeSlabCount = AtomicInteger(0)

    // Protects SurfaceHolder lifecycle between MainThread surfaceDestroyed and renderThread lockHardwareCanvas.
    private val surfaceLock = Any()
    private var currentHolder: SurfaceHolder? = null
    private var surfaceValid = false
    private var hwCanvasSupported = true
    @Volatile private var vsyncPeriodNanos = DEFAULT_VSYNC_NANOS
    @Volatile private var destroyed = false

    private val timed = TimedComments(http, PlaybackDeviceSession.shared)
    private val prefs = activity.getSharedPreferences("danmaku-v1", 0)
    @Volatile private var active = false
    @Volatile private var generation = 0
    private var styleCounter = 0
    private var key: Pair<String, String>? = null
    private var scope: RequestScope? = null
    private var surfaceView: DanmakuSurfaceView? = null
    private var loading = false
    private var failedAt = 0L
    private var dialog: AlertDialog? = null
    val showing: Boolean get() = dialog?.isShowing == true
    private val pageRanges = linkedMapOf<Long, CommentWindowRange>()
    private val pageItems = linkedMapOf<Long, List<DanmakuItem>>()

    private val engine = RenderEngine()

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", true)
        set(value) {
            prefs.edit().putBoolean("enabled", value).apply()
            surfaceView?.visibility = if (value) View.VISIBLE else View.GONE
            pushPlayerSample(discontinuity = true, forceRespawn = value)
            main.removeCallbacks(tick)
            if (value && active) {
                main.post(tick)
            }
        }

    fun toggleEnabled(): Boolean {
        val next = !enabled
        enabled = next
        return next
    }

    /** Instant notification from MainActivity Player.Listener (runs on UI thread). */
    fun notifyPlayerStateChanged(discontinuity: Boolean = false) {
        if (!active || destroyed) return
        val next = identity()
        if (next != key) {
            reset()
            key = next
        }
        pushPlayerSample(discontinuity = discontinuity, forceRespawn = false)
        if (discontinuity && enabled) {
            main.removeCallbacks(tick)
            main.post(tick)
        }
    }

    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    private fun refreshDisplayVsyncPeriod() {
        val hz = runCatching {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display
            else activity.windowManager.defaultDisplay
            disp?.refreshRate ?: 60f
        }.getOrDefault(60f).coerceIn(24f, 240f)
        vsyncPeriodNanos = (1_000_000_000.0 / hz.toDouble()).toLong().coerceIn(4_000_000L, 50_000_000L)
    }

    private fun buildStyleConfig(viewW: Int, viewH: Int): StyleConfig? {
        if (viewW <= 0 || viewH <= 0) return null
        val fontDp = prefs.getInt("font", DEFAULT_FONT_DP).coerceIn(14, 36)
        val textSizePx = dp(fontDp)
        val strokePx = dp(DEFAULT_STROKE_DP).coerceAtLeast(1)
        val padPx = strokePx + 2
        val alphaPercent = prefs.getInt("alpha", DEFAULT_OPACITY).coerceIn(20, 100)
        val alphaInt = ((alphaPercent / 100f) * 255f).roundToInt().coerceIn(51, 255)

        val probePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = textSizePx.toFloat()
        }
        val metrics = probePaint.fontMetricsInt
        val textHeightPx = (metrics.bottom - metrics.top + strokePx * 2).coerceAtLeast(1)
        val slotHeightPx = textHeightPx + padPx
        val textBaseline = padPx - metrics.top.toFloat()
        val lineHeightPx = maxOf(textHeightPx, (textSizePx * 15 + 9) / 10)
        val region = DanmakuArea.fromPreference(prefs.getString("area", null)).region(
            viewHeightPx = viewH,
            topInsetPx = minOf(dp(24), viewH / 16),
            bottomInsetPx = minOf(dp(44), viewH / 8),
            textHeightPx = textHeightPx,
        )
        val travelMs = prefs.getInt("travel", DEFAULT_TRAVEL_MS).coerceIn(3000, 15000)
        val lanes = region.laneCount(textHeightPx, lineHeightPx, MAX_LANES)
        return StyleConfig(
            generation = ++styleCounter,
            viewportWidth = viewW,
            viewportHeight = viewH,
            textSizePx = textSizePx,
            strokePx = strokePx,
            padPx = padPx,
            textHeightPx = textHeightPx,
            slotHeightPx = slotHeightPx,
            lineHeightPx = lineHeightPx,
            textBaseline = textBaseline,
            region = region,
            lanes = lanes,
            travelMs = travelMs,
            gapPx = dp(14) + strokePx,
            alphaInt = alphaInt,
            merge = prefs.getBoolean("merge", true),
            density = DanmakuDensity.fromPreference(prefs.getString("density", null)),
        )
    }

    private fun capturePlayerSample(discontinuity: Boolean, forceRespawn: Boolean): PlayerSample {
        val p = player()
        return if (p == null) {
            PlayerSample(
                ticket = generation,
                hasPlayer = false,
                enabled = enabled,
                active = active,
                positionMs = 0L,
                speed = 1.0,
                playWhenReady = false,
                playbackState = Player.STATE_IDLE,
                isPlaying = false,
                discontinuity = discontinuity,
                forceRespawn = forceRespawn,
            )
        } else {
            PlayerSample(
                ticket = generation,
                hasPlayer = true,
                enabled = enabled,
                active = active,
                positionMs = p.currentPosition.coerceAtLeast(0L),
                speed = p.playbackParameters.speed.toDouble().coerceIn(0.25, 4.0),
                playWhenReady = p.playWhenReady,
                playbackState = p.playbackState,
                isPlaying = p.isPlaying,
                discontinuity = discontinuity,
                forceRespawn = forceRespawn,
            )
        }
    }

    private fun pushPlayerSample(discontinuity: Boolean, forceRespawn: Boolean, periodic: Boolean = false) {
        if (destroyed) return
        val isEnabled = enabled
        if (!isEnabled && renderHandler == null) return
        val sample = capturePlayerSample(discontinuity = discontinuity, forceRespawn = forceRespawn)
        postRender(createIfNeeded = isEnabled && active) {
            engine.onPlayerSample(sample, periodic = periodic)
        }
    }

    private fun offerFreeSlab(slab: BitmapSlab?) {
        if (slab == null || destroyed) return
        if (freeSlabCount.get() >= maxFreeSlabs) return
        freeSlabs.offerFirst(slab)
        freeSlabCount.incrementAndGet()
    }

    private fun acquireWorkerSlab(requiredWidth: Int, height: Int): BitmapSlab? {
        val clampedW = requiredWidth.coerceIn(1, 4096)
        val bucketW = (((clampedW + SLAB_WIDTH_STEP - 1) / SLAB_WIDTH_STEP) * SLAB_WIDTH_STEP).coerceIn(SLAB_WIDTH_STEP, 4096)
        val maxAcceptW = (bucketW + SLAB_WIDTH_STEP * 2).coerceAtMost(4096)
        val iter = freeSlabs.iterator()
        while (iter.hasNext()) {
            val candidate = iter.next()
            if (candidate.height != height) {
                iter.remove()
                freeSlabCount.decrementAndGet()
                continue
            }
            if (candidate.bucketWidth in bucketW..maxAcceptW) {
                iter.remove()
                freeSlabCount.decrementAndGet()
                return candidate
            }
        }
        return runCatching {
            val bmp = Bitmap.createBitmap(bucketW, height.coerceIn(1, 512), Bitmap.Config.ARGB_8888)
            BitmapSlab(bmp, bucketW, height.coerceIn(1, 512))
        }.getOrNull()
    }

    private fun configureWorkerPaints(style: StyleConfig) {
        val sig = "${style.textSizePx}:${style.strokePx}"
        if (sig != workerStyleSig) {
            workerStyleSig = sig
            workerWidthCache.clear()
        }
        workerFillPaint.textSize = style.textSizePx.toFloat()
        workerFillPaint.alpha = 255
        workerOutlinePaint.textSize = workerFillPaint.textSize
        workerOutlinePaint.alpha = 240
        workerOutlinePaint.strokeWidth = style.strokePx * 1.35f
    }

    private fun rasterizeOnWorker(b: ScheduledDanmaku, style: StyleConfig): BitmapSlab? {
        val reqW = (ceil(b.widthPx.toDouble()).toInt() + style.padPx * 2).coerceIn(1, 4096)
        val slab = acquireWorkerSlab(reqW, style.slotHeightPx) ?: return null
        val bmp = slab.bitmap
        bmp.eraseColor(Color.TRANSPARENT)
        workerCanvas.setBitmap(bmp)
        val x = style.padPx.toFloat()
        val y = style.textBaseline
        workerCanvas.drawText(b.text, x, y, workerOutlinePaint)
        workerCanvas.drawText(b.text, x, y, workerFillPaint)
        workerCanvas.setBitmap(null)
        bmp.prepareToDraw()
        return slab
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active || destroyed || !enabled) return
            val next = identity()
            if (next != key) {
                reset()
                key = next
            }
            pushPlayerSample(discontinuity = false, forceRespawn = false, periodic = true)
            val p = player()
            if (
                p != null &&
                next != null &&
                enabled &&
                !loading &&
                p.duration in 1..86400000 &&
                p.currentPosition < p.duration &&
                (failedAt == 0L || SystemClock.elapsedRealtime() - failedAt > 12000)
            ) {
                TimedCommentWindows.nextFromRanges(pageRanges.values, p.currentPosition, p.duration)
                    ?.let { loadTimed(next, it, p.duration) }
            }
            main.postDelayed(this, 400)
        }
    }

    fun attach(root: FrameLayout) {
        if (destroyed) return
        refreshDisplayVsyncPeriod()
        surfaceView?.let { old ->
            synchronized(surfaceLock) {
                if (currentHolder === old.holder) {
                    surfaceValid = false
                    currentHolder = null
                }
            }
            (old.parent as? ViewGroup)?.removeView(old)
        }
        val view = DanmakuSurfaceView().apply {
            visibility = if (enabled) View.VISIBLE else View.GONE
        }
        surfaceView = view
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        if (enabled) dispatchOverlayRowsToRenderThread(incremental = false, forceRespawn = true)
    }

    fun dismissSettings() {
        val open = dialog
        dialog = null
        open?.dismiss()
    }

    fun foreground(value: Boolean) {
        if (destroyed) return
        active = value
        main.removeCallbacks(tick)
        if (value) {
            refreshDisplayVsyncPeriod()
            surfaceView?.visibility = if (enabled) View.VISIBLE else View.GONE
            pushPlayerSample(discontinuity = true, forceRespawn = false)
            if (enabled) main.post(tick)
        } else {
            dismissSettings()
            reset()
            postRender(createIfNeeded = false) { engine.onClear() }
        }
    }

    fun reset() {
        generation++
        val oldScope = scope
        scope = null
        if (!destroyed) {
            runCatching { oldScope?.cancelAsync(cancelExecutor ?: prepWorker) }.onFailure { oldScope?.cancel() }
        } else {
            oldScope?.cancel()
        }
        loading = false
        failedAt = 0L
        pageRanges.clear()
        pageItems.clear()
        key = null
        if (!destroyed) {
            postRender(createIfNeeded = false) { engine.onClear() }
        }
    }

    fun destroy() {
        if (destroyed) return
        dismissSettings()
        foreground(false)
        destroyed = true
        synchronized(surfaceLock) {
            surfaceValid = false
            currentHolder = null
        }
        val h: Handler?
        val t: HandlerThread?
        synchronized(renderThreadLock) {
            h = renderHandler; renderHandler = null
            t = renderThread; renderThread = null
        }
        h?.removeCallbacksAndMessages(null)
        t?.quitSafely()
        freeSlabs.clear()
        freeSlabCount.set(0)
        netWorker.shutdownNow()
        prepWorker.shutdownNow()
    }

    private fun snapshotCombinedItems(): List<DanmakuItem> {
        val total = pageItems.values.sumOf { it.size }
        if (total == 0) return emptyList()
        val combined = ArrayList<DanmakuItem>(total)
        for (chunk in pageItems.values) combined.addAll(chunk)
        return combined
    }

    private fun dispatchOverlayRowsToRenderThread(incremental: Boolean, forceRespawn: Boolean = false) {
        if (destroyed) return
        val isEnabled = enabled
        if (!isEnabled && renderHandler == null) return
        val ticket = generation
        val items = snapshotCombinedItems()
        val ranges = pageRanges.values.toList()
        val sample = capturePlayerSample(discontinuity = forceRespawn, forceRespawn = forceRespawn)
        postRender(createIfNeeded = isEnabled) {
            engine.onItemsSubmitted(ticket, items, ranges, incremental = incremental, forceRespawn = forceRespawn, latestSample = sample)
        }
    }

    private fun loadTimed(ids: Pair<String, String>, start: Long, duration: Long) {
        loading = true
        val ticket = generation
        val request = RequestScope()
        scope = request
        val cursor = pageRanges.values.filter { it.nextMs == start }
            .maxByOrNull { it.startMs }?.nextCursor.orEmpty()
        netWorker.submit {
            try {
                val page = request.run { timed.read(ids.first, ids.second, start, duration, cursor) }
                val range = CommentWindowRange(
                    startMs = page.optLong("startMS", start),
                    nextMs = page.optLong("nextMS", start + 30_000L),
                    nextCursor = page.optString("nextCursor"),
                )
                val arr = page.getJSONArray("items")
                val parsed = ArrayList<DanmakuItem>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val text = obj.optString("text").trim()
                    val at = obj.optLong("timeMS", -1L)
                    if (text.isNotEmpty() && at >= 0L) {
                        parsed += DanmakuItem(obj.optString("id"), text, at)
                    }
                }
                main.post {
                    if (ticket != generation || !active || destroyed) return@post
                    loading = false
                    pageRanges[start] = range
                    pageItems[start] = parsed
                    while (pageRanges.size > 96) {
                        val evict = pageRanges.keys.maxBy { abs(it - start) }
                        pageRanges.remove(evict)
                        pageItems.remove(evict)
                    }
                    dispatchOverlayRowsToRenderThread(incremental = true)
                }
            } catch (_: Exception) {
                main.post {
                    if (ticket == generation) {
                        loading = false
                        failedAt = SystemClock.elapsedRealtime()
                    }
                }
            }
        }
    }

    fun showSettings(
        anchor: View,
        inPlayer: Boolean = true,
        initialSelection: Int = 0,
        onChanged: () -> Unit = {},
    ) {
        if (destroyed || !isForeground()) return
        dialog?.dismiss()
        val fontSteps = listOf(18 to "小", 22 to "标准", 26 to "大", 30 to "特大")
        val speedSteps = listOf(11000 to "较慢", DEFAULT_TRAVEL_MS to "标准", 6200 to "较快")
        val alphaSteps = listOf(100, 85, 70, 50)
        val areaSteps = DanmakuArea.entries
        val densitySteps = DanmakuDensity.entries

        fun labels(): Array<String> {
            val curFont = prefs.getInt("font", DEFAULT_FONT_DP)
            val fontLabel = fontSteps.firstOrNull { it.first == curFont }?.second ?: "${curFont}dp"
            val curTravel = prefs.getInt("travel", DEFAULT_TRAVEL_MS)
            val speedLabel = speedSteps.firstOrNull { it.first == curTravel }?.second ?: "标准"
            val curAlpha = prefs.getInt("alpha", DEFAULT_OPACITY)
            val curArea = DanmakuArea.fromPreference(prefs.getString("area", null))
            val curDensity = DanmakuDensity.fromPreference(prefs.getString("density", null))
            val merge = prefs.getBoolean("merge", true)
            val base = mutableListOf(
                "弹幕开关：${if (enabled) "已开启" else "已关闭"}",
                "显示区域：${curArea.label}",
                "弹幕字号：$fontLabel",
                "不透明度：$curAlpha%",
                "滚动速度：$speedLabel",
                "弹幕密度：${curDensity.label}",
                "合并重复弹幕：${if (merge) "开启" else "关闭"}",
            )
            if (inPlayer) base += "重新加载本集弹幕"
            return base.toTypedArray()
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle("弹幕设置")
            .setItems(labels()) { popup, which ->
                when (which) {
                    0 -> toggleEnabled()
                    1 -> {
                        val cur = DanmakuArea.fromPreference(prefs.getString("area", null))
                        val next = areaSteps[(areaSteps.indexOf(cur) + 1) % areaSteps.size]
                        prefs.edit().putString("area", next.preference).apply()
                    }
                    2 -> {
                        val cur = prefs.getInt("font", DEFAULT_FONT_DP)
                        val idx = fontSteps.indexOfFirst { it.first == cur }
                        val next = fontSteps[(idx + 1) % fontSteps.size].first
                        prefs.edit().putInt("font", next).apply()
                    }
                    3 -> {
                        val cur = prefs.getInt("alpha", DEFAULT_OPACITY)
                        val idx = alphaSteps.indexOf(cur)
                        val next = alphaSteps[(idx + 1) % alphaSteps.size]
                        prefs.edit().putInt("alpha", next).apply()
                    }
                    4 -> {
                        val cur = prefs.getInt("travel", DEFAULT_TRAVEL_MS)
                        val idx = speedSteps.indexOfFirst { it.first == cur }
                        val next = speedSteps[(idx + 1) % speedSteps.size].first
                        prefs.edit().putInt("travel", next).apply()
                    }
                    5 -> {
                        val cur = DanmakuDensity.fromPreference(prefs.getString("density", null))
                        val next = densitySteps[(densitySteps.indexOf(cur) + 1) % densitySteps.size]
                        prefs.edit().putString("density", next.preference).apply()
                    }
                    6 -> prefs.edit().putBoolean("merge", !prefs.getBoolean("merge", true)).apply()
                    7 -> {
                        timed.clearCache()
                        reset()
                    }
                }
                if (which == 7) {
                    if (active && enabled) {
                        main.removeCallbacks(tick)
                        main.post(tick)
                    }
                } else if (!(which == 0 && !enabled)) {
                    val sv = surfaceView
                    if (sv != null && sv.width > 0 && sv.height > 0 && !destroyed && enabled) {
                        val nextStyle = buildStyleConfig(sv.width, sv.height)
                        val sample = capturePlayerSample(discontinuity = true, forceRespawn = true)
                        val items = snapshotCombinedItems()
                        val ranges = pageRanges.values.toList()
                        val ticket = generation
                        if (nextStyle != null) {
                            postRender(createIfNeeded = true) {
                                engine.onStyleChanged(ticket, nextStyle, items, ranges, sample)
                            }
                        }
                    }
                }
                onChanged()
                popup.dismiss()
                if (which != 7) {
                    main.post {
                        if (!destroyed && isForeground() && anchor.isAttachedToWindow) {
                            showSettings(anchor, inPlayer = inPlayer, initialSelection = which, onChanged = onChanged)
                        }
                    }
                }
            }
            .setNegativeButton("关闭", null)
        val d = builder.create()
        dialog = d
        d.setOnDismissListener {
            if (dialog === d) {
                dialog = null
                if (!destroyed && isForeground() && anchor.isAttachedToWindow) anchor.requestFocus()
            }
        }
        d.show()
        styleDialog(d)
        d.listView?.let { lv ->
            val maxIdx = (lv.count - 1).coerceAtLeast(0)
            lv.setSelection(initialSelection.coerceIn(0, maxIdx))
            lv.requestFocus()
        }
    }

    /**
     * Translucent media-overlay SurfaceView positioned between ExoPlayer's video SurfaceView (Z = -2)
     * and the HUD / dialogs in the app UI window (Z >= 0).
     */
    private inner class DanmakuSurfaceView : SurfaceView(activity), SurfaceHolder.Callback {
        init {
            isFocusable = false
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setZOrderMediaOverlay(true)
            holder.setFormat(PixelFormat.TRANSLUCENT)
            holder.addCallback(this)
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            refreshDisplayVsyncPeriod()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (destroyed) return
            refreshDisplayVsyncPeriod()
            synchronized(surfaceLock) {
                currentHolder = holder
                surfaceValid = width > 0 && height > 0
                hwCanvasSupported = true
            }
            val nextStyle = buildStyleConfig(width, height) ?: return
            val sample = capturePlayerSample(discontinuity = true, forceRespawn = false)
            val items = snapshotCombinedItems()
            val ranges = pageRanges.values.toList()
            val ticket = generation
            postRender(createIfNeeded = enabled) {
                engine.onSurfaceSizeChanged(ticket, nextStyle, items, ranges, sample)
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            // Synchronously blocks (<0.5ms) if renderThread is mid-post, guaranteeing holder is never touched after return.
            synchronized(surfaceLock) {
                if (currentHolder === holder) {
                    surfaceValid = false
                    currentHolder = null
                }
            }
            if (!destroyed) {
                postRender(createIfNeeded = false) { engine.onSurfaceLost() }
            }
        }
    }

    /**
     * 100% thread-confined to [renderThread] (`hongguotv-danmaku-render`, `THREAD_PRIORITY_DISPLAY`).
     */
    private inner class RenderEngine : Choreographer.FrameCallback {
        private var choreographer: Choreographer? = null
        private var loopPosted = false
        private var playing = false
        private var enabledState = true
        private var activeState = false
        private var playbackSpeed = 1.0
        private var clockInitialized = false
        private var renderClockMs = 0.0
        private var targetDriftMs = 0.0
        private var lastFrameNanos = 0L
        private var bufferPausePending = false
        private var surfaceDirtyWithPixels = false
        private var awaitingWindowFill = true

        private var style: StyleConfig? = null
        private var scheduleRevision = 0
        private var rawItems: List<DanmakuItem> = emptyList()
        private var ranges: List<CommentWindowRange> = emptyList()
        private var scheduled: List<ScheduledDanmaku> = emptyList()
        private var nextSpawnIndex = 0
        private var lastSample: PlayerSample? = null

        private val idleBullets = ArrayDeque<ActiveBullet>(POOL_SIZE)
        private val activeBullets = ArrayList<ActiveBullet>(POOL_SIZE)
        private val activeKeys = HashSet<String>(POOL_SIZE * 2)
        private val readySlabs = LinkedHashMap<String, BitmapSlab>(MAX_READY_SLABS + 8)
        private val inflightRasterKeys = HashSet<String>(MAX_READY_SLABS * 2)

        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val srcRect = Rect()
        private val dstRect = RectF()
        private val fallbackFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }
        private val fallbackOutline = Paint(fallbackFill).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(235, 0, 0, 0)
        }

        private val bufferPauseRunnable = Runnable {
            bufferPausePending = false
            val s = lastSample
            val actuallyPlaying = activeState && enabledState && s != null && s.hasPlayer && s.playWhenReady && s.isPlaying
            if (!actuallyPlaying && playing) {
                playing = false
                stopLoop()
            }
        }

        private var sleepWallMs = 0L
        private var wakeLoopPosted = false
        private val wakeLoopRunnable = Runnable {
            wakeLoopPosted = false
            if (destroyed || !activeState || !enabledState || !playing) return@Runnable
            if (sleepWallMs != 0L) {
                val nowWall = SystemClock.elapsedRealtime()
                renderClockMs += (nowWall - sleepWallMs).coerceIn(0L, 5_000L) * playbackSpeed
                sleepWallMs = nowWall
            }
            if (nextSpawnIndex < scheduled.size) startLoop()
        }

        init {
            repeat(POOL_SIZE) { idleBullets.addLast(ActiveBullet()) }
        }

        private fun ensureChoreographer(): Choreographer =
            choreographer ?: Choreographer.getInstance().also { choreographer = it }

        private fun cancelBufferPause() {
            if (bufferPausePending) {
                bufferPausePending = false
                renderHandler?.removeCallbacks(bufferPauseRunnable)
            }
        }

        private fun cancelWakeLoop() {
            if (wakeLoopPosted) {
                wakeLoopPosted = false
                renderHandler?.removeCallbacks(wakeLoopRunnable)
            }
        }

        private fun scheduleWakeForNextBullet() {
            cancelWakeLoop()
            if (destroyed || !activeState || !enabledState || !playing) return
            if (nextSpawnIndex >= scheduled.size) return
            val nextStartMs = scheduled[nextSpawnIndex].startMs.toDouble()
            val deltaMediaMs = (nextStartMs - renderClockMs).coerceAtLeast(0.0)
            val delayRealMs = (deltaMediaMs / playbackSpeed.coerceAtLeast(0.25)).toLong().coerceIn(16L, 2_000L)
            if (renderHandler?.postDelayed(wakeLoopRunnable, delayRealMs) == true) {
                wakeLoopPosted = true
            }
        }

        private fun applyFallbackStyle(s: StyleConfig) {
            bitmapPaint.alpha = s.alphaInt
            fallbackFill.textSize = s.textSizePx.toFloat()
            fallbackFill.alpha = s.alphaInt
            fallbackOutline.textSize = fallbackFill.textSize
            fallbackOutline.alpha = (s.alphaInt * 240) / 255
            fallbackOutline.strokeWidth = s.strokePx * 1.35f
        }

        private fun clearReadySlabs() {
            for (slab in readySlabs.values) offerFreeSlab(slab)
            readySlabs.clear()
            inflightRasterKeys.clear()
        }

        private fun recycleAllActive(): List<BitmapSlab> {
            if (activeBullets.isEmpty()) return emptyList()
            val released = ArrayList<BitmapSlab>(activeBullets.size)
            for (i in activeBullets.indices) {
                val b = activeBullets[i]
                b.bullet = null
                b.slab?.let { released += it }
                b.slab = null
                idleBullets.addLast(b)
            }
            activeBullets.clear()
            activeKeys.clear()
            return released
        }

        private fun releaseSlabsAfterDraw(slabs: List<BitmapSlab>) {
            if (slabs.isEmpty() || destroyed) return
            val h = renderHandler
            if (h == null) {
                for (i in slabs.indices) offerFreeSlab(slabs[i])
                return
            }
            h.postDelayed({
                for (i in slabs.indices) offerFreeSlab(slabs[i])
            }, 34L)
        }

        fun onClear() {
            cancelBufferPause()
            stopLoop()
            val released = recycleAllActive()
            clearReadySlabs()
            scheduleRevision++
            awaitingWindowFill = true
            rawItems = emptyList()
            ranges = emptyList()
            scheduled = emptyList()
            nextSpawnIndex = 0
            clockInitialized = false
            renderClockMs = 0.0
            targetDriftMs = 0.0
            sleepWallMs = 0L
            clearSurfaceIfDirty()
            releaseSlabsAfterDraw(released)
        }

        fun onSurfaceLost() {
            surfaceDirtyWithPixels = false
            stopLoop()
        }

        fun onSurfaceSizeChanged(
            ticket: Int,
            newStyle: StyleConfig,
            items: List<DanmakuItem>,
            windowRanges: List<CommentWindowRange>,
            sample: PlayerSample,
        ) {
            if (ticket != generation) return
            val hadStyle = style != null
            val sameMetrics = style?.let {
                it.textSizePx == newStyle.textSizePx && it.strokePx == newStyle.strokePx && it.slotHeightPx == newStyle.slotHeightPx
            } == true
            style = newStyle
            applyFallbackStyle(newStyle)
            if (!sameMetrics) clearReadySlabs()
            surfaceDirtyWithPixels = true
            onPlayerSample(sample, periodic = false)
            onItemsSubmitted(
                ticket = ticket,
                items = items,
                windowRanges = windowRanges,
                incremental = hadStyle && sameMetrics,
                forceRespawn = !hadStyle,
                latestSample = sample,
            )
            drawCurrentFrame()
        }

        fun onStyleChanged(
            ticket: Int,
            newStyle: StyleConfig,
            items: List<DanmakuItem>,
            windowRanges: List<CommentWindowRange>,
            sample: PlayerSample,
        ) {
            if (ticket != generation) return
            cancelBufferPause()
            stopLoop()
            val released = recycleAllActive()
            clearReadySlabs()
            style = newStyle
            applyFallbackStyle(newStyle)
            surfaceDirtyWithPixels = true
            clearSurfaceIfDirty()
            releaseSlabsAfterDraw(released)
            onItemsSubmitted(
                ticket = ticket,
                items = items,
                windowRanges = windowRanges,
                incremental = false,
                forceRespawn = true,
                latestSample = sample,
            )
        }

        fun onItemsSubmitted(
            ticket: Int,
            items: List<DanmakuItem>,
            windowRanges: List<CommentWindowRange>,
            incremental: Boolean,
            forceRespawn: Boolean,
            latestSample: PlayerSample,
        ) {
            if (ticket != generation) return
            rawItems = items
            ranges = windowRanges
            lastSample = latestSample
            val rev = ++scheduleRevision
            if (items.isEmpty()) {
                scheduled = emptyList()
                nextSpawnIndex = 0
                if (forceRespawn) {
                    val released = recycleAllActive()
                    clearSurfaceIfDirty()
                    releaseSlabsAfterDraw(released)
                }
                return
            }
            val curStyle = style ?: return
            val pinned = if (incremental && !forceRespawn && activeBullets.isNotEmpty()) {
                activeBullets.mapNotNull { it.bullet }
            } else emptyList()
            val approxNowMs = if (latestSample.hasPlayer) latestSample.positionMs else renderClockMs.toLong().coerceAtLeast(0L)
            val alreadyWarmKeys = HashSet<String>(activeKeys.size + readySlabs.size + inflightRasterKeys.size).apply {
                addAll(activeKeys)
                addAll(readySlabs.keys)
                addAll(inflightRasterKeys)
            }

            prepWorker.submit {
                if (ticket != generation || destroyed) return@submit
                configureWorkerPaints(curStyle)
                val assigned = DanmakuLayout.assign(
                    items = items,
                    lanes = curStyle.lanes,
                    travelMs = curStyle.travelMs,
                    viewportWidthPx = curStyle.viewportWidth,
                    gapPx = curStyle.gapPx,
                    merge = curStyle.merge,
                    allowOverlap = false,
                    density = curStyle.density,
                    pinned = pinned,
                    measureText = { text ->
                        workerWidthCache[text] ?: run {
                            if (workerWidthCache.size >= 2048) workerWidthCache.clear()
                            workerFillPaint.measureText(text).also { workerWidthCache[text] = it }
                        }
                    },
                )
                val prewarmStart = approxNowMs - curStyle.travelMs
                val prewarmEnd = approxNowMs + PREWARM_AHEAD_MS
                val firstIdx = DanmakuLayout.firstStartingAfter(assigned, prewarmStart - 1L)
                val rasterized = ArrayList<RasterizedItem>(24)
                var i = firstIdx
                while (i < assigned.size && rasterized.size < 28) {
                    val b = assigned[i]
                    if (b.startMs > prewarmEnd) break
                    if (b.endMs > approxNowMs && b.key !in alreadyWarmKeys) {
                        rasterizeOnWorker(b, curStyle)?.let { slab ->
                            rasterized += RasterizedItem(b.key, slab)
                        }
                    }
                    i++
                }
                if (destroyed) return@submit
                val posted = postRender(createIfNeeded = false) {
                    if (ticket != generation || rev != scheduleRevision || curStyle.generation != style?.generation) {
                        for (item in rasterized) offerFreeSlab(item.slab)
                        return@postRender
                    }
                    storeRasterizedBatch(rasterized)
                    val hadScheduled = scheduled.isNotEmpty()
                    scheduled = assigned
                    if (!activeState || !enabledState) return@postRender
                    if (forceRespawn || !clockInitialized || ((!hadScheduled || awaitingWindowFill) && activeBullets.isEmpty())) {
                        val s = lastSample ?: latestSample
                        onPlayerSample(s.copy(discontinuity = true, forceRespawn = true), periodic = false)
                    } else {
                        nextSpawnIndex = DanmakuLayout.firstStartingAfter(scheduled, renderClockMs.toLong() - 40L)
                        if (playing && !loopPosted) {
                            cancelWakeLoop()
                            startLoop()
                        }
                    }
                }
                if (!posted) {
                    for (item in rasterized) offerFreeSlab(item.slab)
                }
            }
        }

        private fun storeRasterizedBatch(batch: List<RasterizedItem>) {
            for (i in batch.indices) {
                val item = batch[i]
                inflightRasterKeys.remove(item.key)
                if (item.key in activeKeys || readySlabs.containsKey(item.key)) {
                    offerFreeSlab(item.slab)
                } else {
                    readySlabs[item.key] = item.slab
                }
            }
            while (readySlabs.size > maxReadySlabs) {
                val eldestKey = readySlabs.keys.first()
                offerFreeSlab(readySlabs.remove(eldestKey))
            }
        }

        private fun scheduleLookaheadPrewarm() {
            if (!activeState || !enabledState || scheduled.isEmpty() || destroyed) return
            val curStyle = style ?: return
            val nowLong = renderClockMs.toLong()
            val until = nowLong + PREWARM_AHEAD_MS
            val startIdx = DanmakuLayout.firstStartingAfter(scheduled, nowLong - 1L)
            var candidates: ArrayList<ScheduledDanmaku>? = null
            var i = startIdx
            while (i < scheduled.size) {
                val b = scheduled[i]
                if (b.startMs > until) break
                if (b.key !in activeKeys && !readySlabs.containsKey(b.key) && inflightRasterKeys.size < maxReadySlabs) {
                    if (inflightRasterKeys.add(b.key)) {
                        if (candidates == null) candidates = ArrayList(12)
                        candidates.add(b)
                        if (candidates.size >= 12) break
                    }
                }
                i++
            }
            val batchToWarm = candidates ?: return
            val ticket = generation
            try {
                prepWorker.submit {
                    val out = ArrayList<RasterizedItem>(batchToWarm.size)
                    var posted = false
                    try {
                        if (ticket == generation && !destroyed) {
                            configureWorkerPaints(curStyle)
                            for (j in batchToWarm.indices) {
                                if (ticket != generation || destroyed) break
                                val b = batchToWarm[j]
                                rasterizeOnWorker(b, curStyle)?.let { slab ->
                                    out += RasterizedItem(b.key, slab)
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        if (!destroyed) {
                            posted = postRender(createIfNeeded = false) {
                                for (j in batchToWarm.indices) inflightRasterKeys.remove(batchToWarm[j].key)
                                if (!activeState || ticket != generation || curStyle.generation != style?.generation) {
                                    for (item in out) offerFreeSlab(item.slab)
                                    return@postRender
                                }
                                storeRasterizedBatch(out)
                            }
                        }
                        if (!posted) {
                            for (item in out) offerFreeSlab(item.slab)
                        }
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                for (j in batchToWarm.indices) inflightRasterKeys.remove(batchToWarm[j].key)
            }
        }

        fun onPlayerSample(sample: PlayerSample, periodic: Boolean) {
            if (sample.ticket != generation) return
            lastSample = sample
            enabledState = sample.enabled
            activeState = sample.active

            if (!sample.enabled || !sample.active || !sample.hasPlayer) {
                cancelBufferPause()
                playing = false
                stopLoop()
                if (!sample.enabled || !sample.active) {
                    val released = recycleAllActive()
                    if (!sample.enabled) clearReadySlabs()
                    clearSurfaceIfDirty()
                    releaseSlabsAfterDraw(released)
                }
                return
            }

            playbackSpeed = sample.speed
            val pos = sample.positionMs.toDouble()
            val firstInit = !clockInitialized
            val bigSeek = (sample.discontinuity || periodic) && abs(pos - renderClockMs) > SEEK_RESET_THRESHOLD_MS

            if (firstInit || sample.forceRespawn || bigSeek) {
                cancelBufferPause()
                renderClockMs = pos
                targetDriftMs = 0.0
                clockInitialized = true
                val released = recycleAllActive()
                val activelyPlaying = sample.playWhenReady && sample.isPlaying
                playing = activelyPlaying
                respawnVisibleAtCurrentClock()
                drawCurrentFrame()
                releaseSlabsAfterDraw(released)
                scheduleLookaheadPrewarm()
                if (activelyPlaying) startLoop() else stopLoop()
                return
            }

            val drift = pos - renderClockMs
            if (!loopPosted) {
                renderClockMs = pos
                targetDriftMs = 0.0
                sleepWallMs = SystemClock.elapsedRealtime()
                while (nextSpawnIndex < scheduled.size && scheduled[nextSpawnIndex].endMs <= pos + 80L) {
                    nextSpawnIndex++
                }
            } else if (drift > DRIFT_SNAP_FUTURE_ONLY_MS) {
                renderClockMs = pos
                targetDriftMs = 0.0
                nextSpawnIndex = DanmakuLayout.firstStartingAfter(scheduled, pos.toLong())
            } else {
                targetDriftMs = drift
            }

            if (periodic) scheduleLookaheadPrewarm()
            applyRunState(sample)
        }

        private fun applyRunState(sample: PlayerSample) {
            val userWantsPlay = sample.playWhenReady &&
                sample.playbackState != Player.STATE_ENDED &&
                sample.playbackState != Player.STATE_IDLE
            val activelyPlaying = userWantsPlay && sample.isPlaying

            if (!userWantsPlay) {
                cancelBufferPause()
                if (playing) {
                    playing = false
                    stopLoop()
                }
                return
            }

            if (activelyPlaying) {
                cancelBufferPause()
                if (!playing) {
                    playing = true
                }
                if (!loopPosted) {
                    val hasDueNow = activeBullets.isNotEmpty() || surfaceDirtyWithPixels ||
                        (nextSpawnIndex < scheduled.size && scheduled[nextSpawnIndex].startMs <= renderClockMs + 16.0)
                    if (hasDueNow) startLoop() else scheduleWakeForNextBullet()
                }
            } else if (playing && !bufferPausePending) {
                bufferPausePending = true
                renderHandler?.postDelayed(bufferPauseRunnable, BUFFER_PAUSE_DEBOUNCE_MS)
            }
        }

        private fun respawnVisibleAtCurrentClock() {
            val curStyle = style ?: return
            if (!enabledState || !activeState || scheduled.isEmpty()) {
                awaitingWindowFill = true
                return
            }
            val now = renderClockMs
            val nowLong = now.toLong()
            val windowCovered = ranges.any { it.startMs <= nowLong && it.nextMs > nowLong }
            awaitingWindowFill = !windowCovered
            val first = DanmakuLayout.firstStartingAfter(scheduled, nowLong - curStyle.travelMs)
            val end = DanmakuLayout.firstStartingAfter(scheduled, nowLong)
            for (i in first until end) {
                val b = scheduled[i]
                if (now >= b.startMs && now < b.endMs - 80L) {
                    spawnBullet(b, now, curStyle)
                }
            }
            nextSpawnIndex = end
        }

        private fun spawnBullet(b: ScheduledDanmaku, nowMs: Double, curStyle: StyleConfig) {
            if (b.key in activeKeys) return
            val top = curStyle.region.topPx + b.lane * curStyle.lineHeightPx
            if (top + curStyle.slotHeightPx > curStyle.region.topPx + curStyle.region.heightPx + curStyle.padPx) return
            val slot = idleBullets.removeFirstOrNull() ?: return
            val w = (ceil(b.widthPx.toDouble()).toInt() + curStyle.padPx * 2).coerceIn(1, 4096)
            val h = curStyle.slotHeightPx.coerceIn(1, 512)
            val claimedSlab = readySlabs.remove(b.key)

            slot.bullet = b
            slot.slab = claimedSlab
            slot.drawW = if (claimedSlab != null) minOf(w, claimedSlab.bitmap.width) else w
            slot.drawH = if (claimedSlab != null) minOf(h, claimedSlab.bitmap.height) else h
            slot.topY = top.toFloat()
            slot.padX = curStyle.padPx.toFloat()
            slot.textBaseline = curStyle.textBaseline

            val initialX = (b.xAt(nowMs, curStyle.viewportWidth) - curStyle.padPx).toDouble()
            val durationMs = (b.endMs - b.startMs).coerceAtLeast(1L).toDouble()
            slot.currentX = initialX
            slot.endX = -(w + curStyle.padPx).toDouble()
            slot.pxPerMediaMs = (curStyle.viewportWidth + b.widthPx).toDouble() / durationMs

            activeBullets += slot
            activeKeys += b.key
        }

        private fun startLoop() {
            cancelWakeLoop()
            sleepWallMs = 0L
            if (loopPosted || destroyed) return
            loopPosted = true
            lastFrameNanos = 0L
            ensureChoreographer().postFrameCallback(this)
        }

        private fun stopLoop() {
            cancelWakeLoop()
            if (!loopPosted) return
            loopPosted = false
            lastFrameNanos = 0L
            choreographer?.removeFrameCallback(this)
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!loopPosted) return
            if (destroyed || !activeState || !enabledState || !playing) {
                loopPosted = false
                lastFrameNanos = 0L
                return
            }

            var dtMediaMs = 0.0
            if (lastFrameNanos != 0L) {
                val rawDeltaNanos = (frameTimeNanos - lastFrameNanos).coerceIn(0L, 100_000_000L)
                val period = vsyncPeriodNanos
                val ratio = rawDeltaNanos.toDouble() / period.toDouble()
                // Snap consecutive non-dropped VSYNCs to exact display refresh period to eliminate DispSync phase jitter.
                val effectiveNanos = when {
                    ratio in 0.70..1.30 -> period.toDouble()
                    ratio in 1.75..2.25 -> period.toDouble() * 2.0
                    else -> rawDeltaNanos.toDouble()
                }
                dtMediaMs = (effectiveNanos / 1_000_000.0) * playbackSpeed
                val correction = (targetDriftMs * PLL_GAIN).coerceAtLeast(-dtMediaMs * 0.45)
                renderClockMs += dtMediaMs + correction
                targetDriftMs -= correction
            }
            lastFrameNanos = frameTimeNanos

            var exitedSlabs: ArrayList<BitmapSlab>? = null
            if (dtMediaMs > 0.0 && activeBullets.isNotEmpty()) {
                var i = activeBullets.lastIndex
                while (i >= 0) {
                    val slot = activeBullets[i]
                    val nextX = slot.currentX - slot.pxPerMediaMs * dtMediaMs
                    if (nextX <= slot.endX) {
                        val lastIdx = activeBullets.lastIndex
                        if (i != lastIdx) activeBullets[i] = activeBullets[lastIdx]
                        activeBullets.removeAt(lastIdx)
                        slot.bullet?.let { activeKeys.remove(it.key) }
                        slot.bullet = null
                        slot.slab?.let { slab ->
                            if (exitedSlabs == null) exitedSlabs = ArrayList(4)
                            exitedSlabs!!.add(slab)
                        }
                        slot.slab = null
                        idleBullets.addLast(slot)
                    } else {
                        slot.currentX = nextX
                    }
                    i--
                }
            }

            val curStyle = style
            if (curStyle != null && nextSpawnIndex < scheduled.size) {
                val now = renderClockMs
                while (nextSpawnIndex < scheduled.size) {
                    val candidate = scheduled[nextSpawnIndex]
                    if (candidate.startMs > now) break
                    nextSpawnIndex++
                    if (now < candidate.endMs - 80L) {
                        spawnBullet(candidate, now, curStyle)
                    }
                }
            }

            if (activeBullets.isNotEmpty() || surfaceDirtyWithPixels) {
                drawCurrentFrame()
            }
            exitedSlabs?.let(::releaseSlabsAfterDraw)

            if (activeBullets.isEmpty() && !surfaceDirtyWithPixels) {
                sleepWallMs = SystemClock.elapsedRealtime()
                stopLoop()
                scheduleWakeForNextBullet()
                return
            }

            ensureChoreographer().postFrameCallback(this)
        }

        private fun clearSurfaceIfDirty() {
            if (!surfaceDirtyWithPixels) return
            synchronized(surfaceLock) {
                val holder = currentHolder
                if (!surfaceValid || holder == null) {
                    surfaceDirtyWithPixels = false
                    return
                }
                var canvas: Canvas? = null
                try {
                    canvas = lockSurfaceCanvas(holder) ?: return
                    canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                    surfaceDirtyWithPixels = false
                } catch (_: Throwable) {
                } finally {
                    if (canvas != null) {
                        runCatching { holder.unlockCanvasAndPost(canvas) }
                    }
                }
            }
        }

        private fun drawCurrentFrame() {
            synchronized(surfaceLock) {
                val holder = currentHolder
                if (!surfaceValid || holder == null) return
                if (activeBullets.isEmpty() && !surfaceDirtyWithPixels) return
                var canvas: Canvas? = null
                try {
                    canvas = lockSurfaceCanvas(holder) ?: return
                    canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                    val count = activeBullets.size
                    if (count == 0) {
                        surfaceDirtyWithPixels = false
                    } else {
                        for (i in 0 until count) {
                            val slot = activeBullets[i]
                            val b = slot.bullet ?: continue
                            val x = slot.currentX.toFloat()
                            val y = slot.topY
                            val s = slot.slab
                            if (s != null) {
                                srcRect.set(0, 0, slot.drawW, slot.drawH)
                                dstRect.set(x, y, x + slot.drawW, y + slot.drawH)
                                canvas.drawBitmap(s.bitmap, srcRect, dstRect, bitmapPaint)
                            } else {
                                val tx = x + slot.padX
                                val ty = y + slot.textBaseline
                                canvas.drawText(b.text, tx, ty, fallbackOutline)
                                canvas.drawText(b.text, tx, ty, fallbackFill)
                            }
                        }
                        surfaceDirtyWithPixels = true
                    }
                } catch (_: Throwable) {
                } finally {
                    if (canvas != null) {
                        runCatching { holder.unlockCanvasAndPost(canvas) }
                    }
                }
            }
        }

        private fun lockSurfaceCanvas(holder: SurfaceHolder): Canvas? {
            if (hwCanvasSupported) {
                val hw = runCatching { holder.lockHardwareCanvas() }.getOrNull()
                if (hw != null) return hw
                if (!surfaceValid) return null
                hwCanvasSupported = false
            }
            return runCatching { holder.lockCanvas() }.getOrNull()
        }
    }
}
