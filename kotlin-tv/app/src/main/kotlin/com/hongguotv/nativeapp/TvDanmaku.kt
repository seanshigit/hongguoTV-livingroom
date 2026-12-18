// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.Player
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RequestScope
import com.hongguotv.core.TimedComments
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import okhttp3.OkHttpClient

/**
 * Zero-stutter Android TV danmaku engine:
 * 1. Network HTTP + JSON parsing runs on [netWorker]; all text measurement (`Paint.measureText`), sorting/lane layout
 *    (`DanmakuLayout.assign`), and ahead-of-time stroked-CJK `Bitmap` pre-rasterization + `Bitmap.prepareToDraw()` GPU
 *    texture upload run on [prepWorker] (`THREAD_PRIORITY_BACKGROUND`) — 0ms HarfBuzz / SkStroke stalls on UI or RenderThread.
 * 2. Eliminates Skia GPU Glyph Atlas thrashing (`8x` subpixel + stroke CJK strikes in `LAYER_TYPE_NONE`) by drawing
 *    pooled single-owner pre-uploaded `BitmapSlab` quads recycled after a 1-frame sync barrier.
 * 3. Eliminates per-bullet main-thread `ViewPropertyAnimator` (`ValueAnimator`) instances, `ANIMATOR_DURATION_SCALE`
 *    distortion, and `clipChildren` `PFLAG2_VIEW_QUICK_REJECTED` parent DisplayList rebuilds via a single monotonic
 *    nanosecond-VSYNC velocity loop (`currentX -= pxPerMediaMs * dtMediaMs`).
 */
class TvDanmaku(
    private val activity: Activity,
    http: OkHttpClient,
    private val player: () -> Player?,
    private val identity: () -> Pair<String, String>?,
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
        const val PARKED_X = 100_000f
        const val SEEK_RESET_THRESHOLD_MS = 1800.0
        const val DRIFT_SNAP_FUTURE_ONLY_MS = 250.0
        const val PLL_GAIN = 0.045
        const val BUFFER_PAUSE_DEBOUNCE_MS = 450L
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
        val slotAlpha: Float,
        val merge: Boolean,
        val density: DanmakuDensity,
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

    private val main = Handler(Looper.getMainLooper())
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

    // Thread-confined to prepWorker: never accessed on UI thread.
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
    @Volatile private var freeSlabCount = 0

    private val timed = TimedComments(http, PlaybackDeviceSession.shared)
    private val prefs = activity.getSharedPreferences("danmaku-v1", 0)
    private var active = false
    private var key: Pair<String, String>? = null
    private var scope: RequestScope? = null
    private var generation = 0
    private var stage: DanmakuStageView? = null
    private var loading = false
    private var failedAt = 0L
    private var dialog: AlertDialog? = null
    private val pageRanges = linkedMapOf<Long, CommentWindowRange>()
    private val pageItems = linkedMapOf<Long, List<DanmakuItem>>()

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", true)
        set(value) {
            prefs.edit().putBoolean("enabled", value).apply()
            stage?.onEnabledChanged(value)
        }

    fun toggleEnabled(): Boolean {
        val next = !enabled
        enabled = next
        return next
    }

    /** Instant notification from MainActivity Player.Listener. */
    fun notifyPlayerStateChanged(discontinuity: Boolean = false) {
        if (!active) return
        stage?.syncPlaybackState(discontinuity = discontinuity)
        if (discontinuity) {
            main.removeCallbacks(tick)
            main.post(tick)
        }
    }

    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()

    private fun offerFreeSlab(slab: BitmapSlab?) {
        if (slab == null) return
        if (freeSlabCount >= MAX_FREE_SLABS) return
        freeSlabs.offerFirst(slab)
        freeSlabCount = freeSlabs.size
    }

    /** Defers returning a View-detached slab until after the current VSYNC traversal syncs with RenderThread. */
    private fun releaseViewSlabAfterFrame(slab: BitmapSlab?) {
        if (slab == null) return
        main.post { offerFreeSlab(slab) }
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
                continue
            }
            if (candidate.bucketWidth in bucketW..maxAcceptW) {
                iter.remove()
                freeSlabCount = freeSlabs.size
                return candidate
            }
        }
        freeSlabCount = freeSlabs.size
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
            if (!active) return
            val next = identity()
            if (next != key) {
                reset()
                key = next
            }
            val p = player()
            stage?.onPeriodicPlayerSample(p)
            stage?.scheduleLookaheadPrewarm()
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
        stage?.let {
            it.clearAll()
            (it.parent as? ViewGroup)?.removeView(it)
        }
        stage = DanmakuStageView().also {
            it.isFocusable = false
            it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            root.addView(it, FrameLayout.LayoutParams(-1, -1))
        }
        updateOverlayRows(incremental = false, forceRespawn = true)
    }

    fun dismissSettings() {
        val open = dialog
        dialog = null
        open?.dismiss()
    }

    fun foreground(value: Boolean) {
        active = value
        main.removeCallbacks(tick)
        if (value) {
            stage?.syncPlaybackState(discontinuity = true)
            main.post(tick)
        } else {
            dismissSettings()
            reset()
            stage?.clearAll()
        }
    }

    fun reset() {
        generation++
        scope?.cancel()
        scope = null
        loading = false
        failedAt = 0L
        pageRanges.clear()
        pageItems.clear()
        stage?.clearAll()
        key = null
    }

    fun destroy() {
        dismissSettings()
        foreground(false)
        stage?.clearAll()
        freeSlabs.clear()
        freeSlabCount = 0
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

    private fun updateOverlayRows(incremental: Boolean, forceRespawn: Boolean = false) {
        val view = stage ?: return
        view.submitItemsAsync(snapshotCombinedItems(), incremental = incremental, forceRespawn = forceRespawn)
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
                    if (ticket != generation || !active) return@post
                    loading = false
                    pageRanges[start] = range
                    pageItems[start] = parsed
                    while (pageRanges.size > 96) {
                        val evict = pageRanges.keys.maxBy { abs(it - start) }
                        pageRanges.remove(evict)
                        pageItems.remove(evict)
                    }
                    updateOverlayRows(incremental = true)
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

    fun showSettings(anchor: View, onChanged: () -> Unit = {}) {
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
            return arrayOf(
                "弹幕开关：${if (enabled) "已开启" else "已关闭"}",
                "显示区域：${curArea.label}",
                "弹幕字号：$fontLabel",
                "不透明度：$curAlpha%",
                "滚动速度：$speedLabel",
                "弹幕密度：${curDensity.label}",
                "合并重复弹幕：${if (merge) "开启" else "关闭"}",
                "重新加载本集弹幕",
            )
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
                    if (active) {
                        main.removeCallbacks(tick)
                        main.post(tick)
                    }
                } else {
                    stage?.rebuildStyleAndRespawn()
                }
                onChanged()
                popup.dismiss()
                if (which != 7) {
                    main.post { if (anchor.isAttachedToWindow) showSettings(anchor, onChanged) }
                }
            }
            .setNegativeButton("关闭", null)
        val d = builder.create()
        dialog = d
        d.setOnDismissListener {
            if (dialog === d) dialog = null
            if (anchor.isAttachedToWindow) anchor.requestFocus()
        }
        d.show()
    }

    /**
     * Permanently VISIBLE leaf View parked off-screen when idle.
     * Draws a single pre-uploaded GPU texture quad (`slab.bitmap`), falling back to non-subpixel
     * text only on immediate un-warmed seek frames.
     */
    private inner class BulletSlotView(
        private val bitmapPaint: Paint,
        private val fallbackFill: Paint,
        private val fallbackOutline: Paint,
    ) : View(activity) {
        var bullet: ScheduledDanmaku? = null
        var slab: BitmapSlab? = null
        var slotWidth = 0
        var slotHeight = 0
        var textBaseline = 0f
        var padX = 0f
        var currentX = PARKED_X.toDouble()
        var endX = 0.0
        var pxPerMediaMs = 0.0

        init {
            isFocusable = false
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = VISIBLE
            translationX = PARKED_X
        }

        override fun hasOverlappingRendering(): Boolean = false

        override fun onDraw(canvas: Canvas) {
            val b = bullet ?: return
            val s = slab
            if (s != null) {
                canvas.drawBitmap(s.bitmap, 0f, 0f, bitmapPaint)
            } else {
                canvas.drawText(b.text, padX, textBaseline, fallbackOutline)
                canvas.drawText(b.text, padX, textBaseline, fallbackFill)
            }
        }
    }

    private inner class DanmakuStageView : ViewGroup(activity), Choreographer.FrameCallback {
        private val choreographer = Choreographer.getInstance()
        private var loopPosted = false
        private var playing = false
        private var playbackSpeed = 1.0
        private var clockInitialized = false
        private var renderClockMs = 0.0
        private var targetDriftMs = 0.0
        private var lastFrameNanos = 0L
        private var bufferPausePending = false
        private var styleGeneration = 0
        private var scheduleRevision = 0
        private var awaitingWindowFill = true
        private var style: StyleConfig? = null

        private val bufferPauseRunnable = Runnable {
            bufferPausePending = false
            val p = player()
            val actuallyPlaying = active && enabled && p != null && p.playWhenReady && p.isPlaying
            if (!actuallyPlaying && playing) {
                playing = false
                stopLoop()
            }
        }

        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        // Fallback paints purposely omit SUBPIXEL_TEXT_FLAG so even instant seeks never multiply glyph strikes 4x.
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

        private val idleSlots = ArrayDeque<BulletSlotView>(POOL_SIZE)
        private val activeSlots = ArrayList<BulletSlotView>(POOL_SIZE)
        private val activeKeys = HashSet<String>(POOL_SIZE * 2)
        private val readySlabs = LinkedHashMap<String, BitmapSlab>(MAX_READY_SLABS + 8)
        private val inflightRasterKeys = HashSet<String>(MAX_READY_SLABS * 2)

        private var rawItems: List<DanmakuItem> = emptyList()
        private var scheduled: List<ScheduledDanmaku> = emptyList()
        private var nextSpawnIndex = 0

        init {
            // clipChildren = false prevents View.java from setting PFLAG2_VIEW_QUICK_REJECTED on parked/edge
            // slots, avoiding full 36-child parent DisplayList rebuilds when translationX enters/exits screen edges.
            clipChildren = false
            clipToPadding = false
            isFocusable = false
            repeat(POOL_SIZE) {
                val slot = BulletSlotView(bitmapPaint, fallbackFill, fallbackOutline)
                addView(slot, LayoutParams(0, 0))
                idleSlots.addLast(slot)
            }
        }

        override fun shouldDelayChildPressedState(): Boolean = false

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            // Slots are positioned explicitly via slot.layout(...) upon spawn; zero parent relayout passes.
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
                val hadSize = oldw > 0 && oldh > 0
                refreshStyleConfig(w, h)
                if (!hadSize) {
                    recycleAllActive()
                    submitItemsAsync(rawItems, incremental = false, forceRespawn = true)
                } else {
                    submitItemsAsync(rawItems, incremental = true, forceRespawn = false)
                }
            }
        }

        private fun refreshStyleConfig(viewW: Int = width, viewH: Int = height): StyleConfig? {
            if (viewW <= 0 || viewH <= 0) return null
            val fontDp = prefs.getInt("font", DEFAULT_FONT_DP).coerceIn(14, 36)
            val textSizePx = dp(fontDp)
            val strokePx = dp(DEFAULT_STROKE_DP).coerceAtLeast(1)
            val padPx = strokePx + 2
            val alphaPercent = prefs.getInt("alpha", DEFAULT_OPACITY).coerceIn(20, 100)
            val slotAlpha = alphaPercent / 100f

            fallbackFill.textSize = textSizePx.toFloat()
            fallbackFill.alpha = 255
            fallbackOutline.textSize = fallbackFill.textSize
            fallbackOutline.alpha = 240
            fallbackOutline.strokeWidth = strokePx * 1.35f

            val metrics = fallbackFill.fontMetricsInt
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
            val next = StyleConfig(
                generation = ++styleGeneration,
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
                slotAlpha = slotAlpha,
                merge = prefs.getBoolean("merge", true),
                density = DanmakuDensity.fromPreference(prefs.getString("density", null)),
            )
            style = next
            return next
        }

        private fun cancelBufferPause() {
            if (bufferPausePending) {
                bufferPausePending = false
                main.removeCallbacks(bufferPauseRunnable)
            }
        }

        private fun clearReadySlabs() {
            for (slab in readySlabs.values) offerFreeSlab(slab)
            readySlabs.clear()
            inflightRasterKeys.clear()
        }

        fun onEnabledChanged(on: Boolean) {
            cancelBufferPause()
            if (!on) {
                stopLoop()
                recycleAllActive()
                clearReadySlabs()
            } else {
                if (scheduled.isEmpty() && rawItems.isNotEmpty()) {
                    submitItemsAsync(rawItems, incremental = false, forceRespawn = true)
                } else {
                    syncPlaybackState(discontinuity = true, forceRespawn = true)
                }
            }
        }

        fun clearAll() {
            cancelBufferPause()
            stopLoop()
            recycleAllActive()
            clearReadySlabs()
            scheduleRevision++
            awaitingWindowFill = true
            rawItems = emptyList()
            scheduled = emptyList()
            nextSpawnIndex = 0
            clockInitialized = false
            renderClockMs = 0.0
            targetDriftMs = 0.0
        }

        fun rebuildStyleAndRespawn() {
            cancelBufferPause()
            stopLoop()
            recycleAllActive()
            clearReadySlabs()
            refreshStyleConfig()
            submitItemsAsync(rawItems, incremental = false, forceRespawn = true)
        }

        fun submitItemsAsync(values: List<DanmakuItem>, incremental: Boolean, forceRespawn: Boolean) {
            rawItems = values
            val rev = ++scheduleRevision
            if (values.isEmpty()) {
                scheduled = emptyList()
                nextSpawnIndex = 0
                return
            }
            val curStyle = style ?: refreshStyleConfig() ?: return
            val sessionTicket = generation
            val pinned = if (incremental && !forceRespawn && activeSlots.isNotEmpty()) {
                activeSlots.mapNotNull { it.bullet }
            } else emptyList()
            val approxNowMs = player()?.currentPosition?.coerceAtLeast(0L)
                ?: renderClockMs.toLong().coerceAtLeast(0L)
            val alreadyWarmKeys = HashSet<String>(activeKeys.size + readySlabs.size + inflightRasterKeys.size).apply {
                addAll(activeKeys)
                addAll(readySlabs.keys)
                addAll(inflightRasterKeys)
            }

            prepWorker.submit {
                if (sessionTicket != generation) return@submit
                configureWorkerPaints(curStyle)
                val assigned = DanmakuLayout.assign(
                    items = values,
                    lanes = curStyle.lanes,
                    travelMs = curStyle.travelMs,
                    viewportWidthPx = curStyle.viewportWidth,
                    gapPx = curStyle.gapPx,
                    merge = curStyle.merge,
                    allowOverlap = false,
                    density = curStyle.density,
                    pinned = pinned,
                    measureText = { text -> workerWidthCache.getOrPut(text) { workerFillPaint.measureText(text) } },
                )
                // Pre-rasterize initial / upcoming lookahead window off-thread BEFORE handing schedule to UI thread.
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
                main.post {
                    if (sessionTicket != generation || rev != scheduleRevision || curStyle.generation != style?.generation) {
                        for (item in rasterized) offerFreeSlab(item.slab)
                        return@post
                    }
                    storeRasterizedBatch(rasterized)
                    val hadScheduled = scheduled.isNotEmpty()
                    scheduled = assigned
                    if (!active || !enabled) return@post
                    if (forceRespawn || !clockInitialized || ((!hadScheduled || awaitingWindowFill) && activeSlots.isEmpty())) {
                        syncPlaybackState(discontinuity = true, forceRespawn = true)
                    } else {
                        nextSpawnIndex = DanmakuLayout.firstStartingAfter(scheduled, renderClockMs.toLong() - 40L)
                        if (playing && !loopPosted && isAttachedToWindow) startLoop()
                    }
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
            while (readySlabs.size > MAX_READY_SLABS) {
                val eldestKey = readySlabs.keys.first()
                offerFreeSlab(readySlabs.remove(eldestKey))
            }
        }

        fun scheduleLookaheadPrewarm() {
            if (!active || !enabled || scheduled.isEmpty()) return
            val curStyle = style ?: return
            val nowLong = renderClockMs.toLong()
            val until = nowLong + PREWARM_AHEAD_MS
            val startIdx = DanmakuLayout.firstStartingAfter(scheduled, nowLong - 1L)
            var candidates: ArrayList<ScheduledDanmaku>? = null
            var i = startIdx
            while (i < scheduled.size) {
                val b = scheduled[i]
                if (b.startMs > until) break
                if (b.key !in activeKeys && !readySlabs.containsKey(b.key) && inflightRasterKeys.size < MAX_READY_SLABS) {
                    if (inflightRasterKeys.add(b.key)) {
                        if (candidates == null) candidates = ArrayList(12)
                        candidates.add(b)
                        if (candidates.size >= 12) break
                    }
                }
                i++
            }
            val batchToWarm = candidates ?: return
            val sessionTicket = generation
            prepWorker.submit {
                if (sessionTicket != generation) return@submit
                configureWorkerPaints(curStyle)
                val out = ArrayList<RasterizedItem>(batchToWarm.size)
                for (j in batchToWarm.indices) {
                    if (sessionTicket != generation) break
                    val b = batchToWarm[j]
                    rasterizeOnWorker(b, curStyle)?.let { slab ->
                        out += RasterizedItem(b.key, slab)
                    }
                }
                main.post {
                    if (!active || sessionTicket != generation || curStyle.generation != style?.generation) {
                        for (j in batchToWarm.indices) inflightRasterKeys.remove(batchToWarm[j].key)
                        for (item in out) offerFreeSlab(item.slab)
                        return@post
                    }
                    for (j in batchToWarm.indices) inflightRasterKeys.remove(batchToWarm[j].key)
                    storeRasterizedBatch(out)
                }
            }
        }

        fun syncPlaybackState(discontinuity: Boolean, forceRespawn: Boolean = false) {
            val p = player()
            if (!enabled || !active || p == null) {
                cancelBufferPause()
                playing = false
                stopLoop()
                if (!enabled || !active) recycleAllActive()
                return
            }

            playbackSpeed = p.playbackParameters.speed.toDouble().coerceIn(0.25, 4.0)
            val pos = p.currentPosition.coerceAtLeast(0L).toDouble()
            val firstInit = !clockInitialized
            val bigSeek = discontinuity && abs(pos - renderClockMs) > SEEK_RESET_THRESHOLD_MS
            if (firstInit || forceRespawn || bigSeek) {
                cancelBufferPause()
                renderClockMs = pos
                targetDriftMs = 0.0
                clockInitialized = true
                recycleAllActive()
                val activelyPlaying = p.playWhenReady && p.isPlaying
                playing = activelyPlaying
                respawnVisibleAtCurrentClock()
                scheduleLookaheadPrewarm()
                if (activelyPlaying && isAttachedToWindow) startLoop() else stopLoop()
                return
            }

            val drift = pos - renderClockMs
            if (drift > DRIFT_SNAP_FUTURE_ONLY_MS) {
                renderClockMs = pos
                targetDriftMs = 0.0
                nextSpawnIndex = DanmakuLayout.firstStartingAfter(scheduled, pos.toLong())
            } else {
                targetDriftMs = drift
            }

            applyRunState(p)
        }

        fun onPeriodicPlayerSample(p: Player?) {
            if (p == null || !enabled || !active) {
                cancelBufferPause()
                if (playing) {
                    playing = false
                    stopLoop()
                }
                return
            }
            playbackSpeed = p.playbackParameters.speed.toDouble().coerceIn(0.25, 4.0)
            val pos = p.currentPosition.coerceAtLeast(0L).toDouble()

            if (!clockInitialized) {
                renderClockMs = pos
                targetDriftMs = 0.0
                clockInitialized = true
                val activelyPlaying = p.playWhenReady && p.isPlaying
                playing = activelyPlaying
                respawnVisibleAtCurrentClock()
                if (activelyPlaying && isAttachedToWindow) startLoop() else stopLoop()
                return
            }

            val drift = pos - renderClockMs
            if (abs(drift) > SEEK_RESET_THRESHOLD_MS) {
                // Genuine external/MediaSession seek (>1.8s): reset cleanly.
                cancelBufferPause()
                renderClockMs = pos
                targetDriftMs = 0.0
                recycleAllActive()
                val activelyPlaying = p.playWhenReady && p.isPlaying
                playing = activelyPlaying
                respawnVisibleAtCurrentClock()
                scheduleLookaheadPrewarm()
                if (activelyPlaying && isAttachedToWindow) startLoop() else stopLoop()
                return
            } else if (drift > DRIFT_SNAP_FUTURE_ONLY_MS) {
                // Forward settle drift (250ms..1800ms): align future spawns only, never touching active bullets.
                renderClockMs = pos
                targetDriftMs = 0.0
                nextSpawnIndex = DanmakuLayout.firstStartingAfter(scheduled, pos.toLong())
            } else {
                // Includes gentle negative drift after transient micro-buffering so renderClockMs never jumps backwards.
                targetDriftMs = drift
            }

            applyRunState(p)
        }

        private fun applyRunState(p: Player) {
            val userWantsPlay = p.playWhenReady && p.playbackState != Player.STATE_ENDED && p.playbackState != Player.STATE_IDLE
            val activelyPlaying = userWantsPlay && p.isPlaying

            if (!userWantsPlay) {
                // Explicit user pause or episode ended -> freeze in 0ms without tearing down any slot state.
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
                    if (isAttachedToWindow) startLoop()
                } else if (!loopPosted && isAttachedToWindow) {
                    startLoop()
                }
            } else if (playing && !bufferPausePending) {
                // Transient STATE_BUFFERING while playWhenReady == true: debounce 450ms so brief
                // network jitter never freezes bullets mid-screen.
                bufferPausePending = true
                main.postDelayed(bufferPauseRunnable, BUFFER_PAUSE_DEBOUNCE_MS)
            }
        }

        private fun respawnVisibleAtCurrentClock() {
            val curStyle = style ?: refreshStyleConfig() ?: return
            if (!enabled || !active || scheduled.isEmpty()) {
                awaitingWindowFill = true
                return
            }
            val now = renderClockMs
            val nowLong = now.toLong()
            val windowCovered = pageRanges.values.any { it.startMs <= nowLong && it.nextMs > nowLong }
            awaitingWindowFill = !windowCovered
            val first = DanmakuLayout.firstStartingAfter(scheduled, nowLong - curStyle.travelMs)
            val end = DanmakuLayout.firstStartingAfter(scheduled, nowLong)
            for (i in first until end) {
                val b = scheduled[i]
                if (now >= b.startMs && now < b.endMs - 80L) {
                    spawnSlot(b, now, curStyle)
                }
            }
            nextSpawnIndex = end
        }

        private fun spawnSlot(b: ScheduledDanmaku, nowMs: Double, curStyle: StyleConfig) {
            if (b.key in activeKeys) return
            val top = curStyle.region.topPx + b.lane * curStyle.lineHeightPx
            if (top + curStyle.slotHeightPx > curStyle.region.topPx + curStyle.region.heightPx + curStyle.padPx) return
            val slot = idleSlots.removeFirstOrNull() ?: return
            val w = (ceil(b.widthPx.toDouble()).toInt() + curStyle.padPx * 2).coerceIn(1, 4096)
            val h = curStyle.slotHeightPx.coerceIn(1, 512)
            val claimedSlab = readySlabs.remove(b.key)
            val drawW = if (claimedSlab != null) maxOf(w, claimedSlab.bucketWidth) else w

            slot.bullet = b
            slot.slab = claimedSlab
            slot.slotWidth = w
            slot.slotHeight = h
            slot.padX = curStyle.padPx.toFloat()
            slot.textBaseline = curStyle.textBaseline
            slot.alpha = curStyle.slotAlpha
            slot.layout(0, top, drawW, top + h)

            val initialX = (b.xAt(nowMs, curStyle.viewportWidth) - curStyle.padPx).toDouble()
            val durationMs = (b.endMs - b.startMs).coerceAtLeast(1L).toDouble()
            slot.currentX = initialX
            slot.endX = -(w + curStyle.padPx).toDouble()
            slot.pxPerMediaMs = (curStyle.viewportWidth + b.widthPx).toDouble() / durationMs
            slot.translationX = initialX.toFloat()
            slot.invalidate()

            activeSlots += slot
            activeKeys += b.key
        }

        private fun recycleSlotAt(index: Int) {
            val lastIdx = activeSlots.lastIndex
            val slot = activeSlots[index]
            if (index != lastIdx) {
                activeSlots[index] = activeSlots[lastIdx]
            }
            activeSlots.removeAt(lastIdx)
            detachAndParkSlot(slot)
        }

        private fun detachAndParkSlot(slot: BulletSlotView) {
            slot.bullet?.let { activeKeys.remove(it.key) }
            slot.bullet = null
            val oldSlab = slot.slab
            slot.slab = null
            slot.currentX = PARKED_X.toDouble()
            slot.pxPerMediaMs = 0.0
            slot.translationX = PARKED_X
            slot.invalidate()
            idleSlots.addLast(slot)
            releaseViewSlabAfterFrame(oldSlab)
        }

        private fun recycleAllActive() {
            if (activeSlots.isEmpty()) return
            for (i in activeSlots.indices) {
                val slot = activeSlots[i]
                slot.bullet = null
                val oldSlab = slot.slab
                slot.slab = null
                slot.currentX = PARKED_X.toDouble()
                slot.pxPerMediaMs = 0.0
                slot.translationX = PARKED_X
                slot.invalidate()
                idleSlots.addLast(slot)
                releaseViewSlabAfterFrame(oldSlab)
            }
            activeSlots.clear()
            activeKeys.clear()
        }

        private fun startLoop() {
            if (loopPosted) return
            loopPosted = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(this)
        }

        private fun stopLoop() {
            if (!loopPosted) return
            loopPosted = false
            lastFrameNanos = 0L
            choreographer.removeFrameCallback(this)
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!loopPosted) return
            if (!active || !enabled || !playing || !isAttachedToWindow) {
                loopPosted = false
                lastFrameNanos = 0L
                return
            }

            var dtMediaMs = 0.0
            if (lastFrameNanos != 0L) {
                val rawDtMs = ((frameTimeNanos - lastFrameNanos).coerceIn(0L, 85_000_000L)) / 1_000_000.0
                dtMediaMs = rawDtMs * playbackSpeed
                // Monotonic clamped PLL: renderClockMs never steps backwards even after micro-buffering.
                val correction = (targetDriftMs * PLL_GAIN).coerceAtLeast(-dtMediaMs * 0.45)
                renderClockMs += dtMediaMs + correction
                targetDriftMs -= correction
            }
            lastFrameNanos = frameTimeNanos

            if (dtMediaMs > 0.0 && activeSlots.isNotEmpty()) {
                var i = activeSlots.lastIndex
                while (i >= 0) {
                    val slot = activeSlots[i]
                    val nextX = slot.currentX - slot.pxPerMediaMs * dtMediaMs
                    if (nextX <= slot.endX) {
                        recycleSlotAt(i)
                    } else {
                        slot.currentX = nextX
                        slot.translationX = nextX.toFloat()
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
                        spawnSlot(candidate, now, curStyle)
                    }
                }
            }

            choreographer.postFrameCallback(this)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            syncPlaybackState(discontinuity = true, forceRespawn = true)
        }

        override fun onDetachedFromWindow() {
            cancelBufferPause()
            stopLoop()
            recycleAllActive()
            clearReadySlabs()
            super.onDetachedFromWindow()
        }
    }
}
