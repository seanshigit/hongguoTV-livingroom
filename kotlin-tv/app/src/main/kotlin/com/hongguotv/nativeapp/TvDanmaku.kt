// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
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
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import androidx.media3.common.Player
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RequestScope
import com.hongguotv.core.TimedComments
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import okhttp3.OkHttpClient
import org.json.JSONObject

/**
 * High-framerate Android TV danmaku engine powered by pooled GPU hardware layers + RenderThread C++ translationX:
 * - Zero CPU Bitmap allocations and zero glTexImage2D uploads.
 * - Each bullet slot renders its stroked+filled glyphs ONCE into a GPU LAYER_TYPE_HARDWARE FBO upon spawn,
 *   then glides across the screen via native RenderThread ViewPropertyAnimator (0 onDraw calls during flight).
 * - Automatically falls back to Choreographer RenderNode.setTranslationX if system animator_duration_scale is 0.
 * - Direct child.layout(...) inside DanmakuStageView avoids any requestLayout() bubbling up to PlayerView/root.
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
        const val SNAP_DRIFT_MS = 220.0
        const val PLL_GAIN = 0.06
        val LINEAR = LinearInterpolator()
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "hongguotv-danmaku")
    }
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
    private val pages = linkedMapOf<Long, JSONObject>()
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

    /** Instant notification from MainActivity Player.Listener (0ms play/pause/speed/seek response). */
    fun notifyPlayerStateChanged(discontinuity: Boolean = false) {
        if (!active) return
        stage?.syncPlaybackState(discontinuity = discontinuity)
        if (discontinuity) {
            main.removeCallbacks(tick)
            main.post(tick)
        }
    }

    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()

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
            if (
                p != null &&
                next != null &&
                enabled &&
                !loading &&
                p.duration in 1..86400000 &&
                p.currentPosition < p.duration &&
                (failedAt == 0L || SystemClock.elapsedRealtime() - failedAt > 12000)
            ) {
                TimedCommentWindows.next(pages.values.toList(), p.currentPosition, p.duration)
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
        updateOverlayRows(incremental = false)
    }

    fun foreground(value: Boolean) {
        active = value
        main.removeCallbacks(tick)
        if (value) {
            stage?.syncPlaybackState(discontinuity = true)
            main.post(tick)
        } else {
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
        pages.clear()
        pageItems.clear()
        stage?.clearAll()
        key = null
    }

    fun destroy() {
        dialog?.dismiss()
        dialog = null
        foreground(false)
        stage?.clearAll()
        worker.shutdownNow()
    }

    private fun updateOverlayRows(incremental: Boolean) {
        val view = stage ?: return
        val combined = ArrayList<DanmakuItem>(pageItems.values.sumOf { it.size })
        pageItems.values.forEach { combined.addAll(it) }
        view.setItems(combined, incremental = incremental)
    }

    private fun loadTimed(ids: Pair<String, String>, start: Long, duration: Long) {
        loading = true
        val ticket = generation
        val request = RequestScope()
        scope = request
        val cursor = pages.values.filter { it.optLong("nextMS") == start }
            .maxByOrNull { it.optLong("startMS") }?.optString("nextCursor").orEmpty()
        worker.submit {
            try {
                val page = request.run { timed.read(ids.first, ids.second, start, duration, cursor) }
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
                    pages[start] = page
                    pageItems[start] = parsed
                    while (pages.size > 96) {
                        val evict = pages.keys.maxBy { abs(it - start) }
                        pages.remove(evict)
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
                stage?.rebuildStyleAndRespawn()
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

    /** Ultra-lightweight leaf View drawn ONCE into a GPU LAYER_TYPE_HARDWARE FBO per flight. */
    private inner class BulletSlotView(
        private val fill: Paint,
        private val outline: Paint,
    ) : View(activity) {
        var bullet: ScheduledDanmaku? = null
        var slotWidth = 0
        var slotHeight = 0
        var textBaseline = 0f
        var padX = 0f
        var animatingOnRenderThread = false
        var armGeneration = 0

        init {
            isFocusable = false
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = INVISIBLE
        }

        override fun hasOverlappingRendering(): Boolean = false

        override fun onDraw(canvas: Canvas) {
            val b = bullet ?: return
            canvas.drawText(b.text, padX, textBaseline, outline)
            canvas.drawText(b.text, padX, textBaseline, fill)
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

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }
        private val outline = Paint(fill).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(235, 0, 0, 0)
        }
        private val layerPaint = Paint()
        private val widthCache = HashMap<String, Float>(256)
        private var cachedStyleSig = ""

        private val idleSlots = ArrayDeque<BulletSlotView>(POOL_SIZE)
        private val activeSlots = ArrayList<BulletSlotView>(POOL_SIZE)
        private val activeKeys = HashSet<String>(POOL_SIZE * 2)

        private var items: List<DanmakuItem> = emptyList()
        private var scheduled: List<ScheduledDanmaku> = emptyList()
        private var nextSpawnIndex = 0
        private var region = DanmakuRegion(0, 0)
        private var travelMs = DEFAULT_TRAVEL_MS
        private var strokePx = dp(DEFAULT_STROKE_DP)
        private var padPx = 4
        private var textTopOffset = 0f
        private var slotHeightPx = 1
        private var lineHeightPx = 1

        init {
            clipChildren = true
            clipToPadding = false
            isFocusable = false
            repeat(POOL_SIZE) {
                val slot = BulletSlotView(fill, outline)
                addView(slot, LayoutParams(0, 0))
                idleSlots.addLast(slot)
            }
        }

        override fun shouldDelayChildPressedState(): Boolean = false

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            // Slots are positioned explicitly via slot.layout(...) upon spawn so child updates
            // never trigger parent/root relayout passes.
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
                recycleAllActive()
                updateSchedule(incremental = false)
                respawnVisibleAtCurrentClock()
            }
        }

        fun onEnabledChanged(on: Boolean) {
            if (!on) {
                stopLoop()
                recycleAllActive()
            } else {
                syncPlaybackState(discontinuity = true)
            }
        }

        fun clearAll() {
            stopLoop()
            recycleAllActive()
            items = emptyList()
            scheduled = emptyList()
            nextSpawnIndex = 0
            clockInitialized = false
            renderClockMs = 0.0
            targetDriftMs = 0.0
        }

        fun rebuildStyleAndRespawn() {
            stopLoop()
            recycleAllActive()
            widthCache.clear()
            updateSchedule(incremental = false)
            syncPlaybackState(discontinuity = true)
        }

        fun setItems(values: List<DanmakuItem>, incremental: Boolean) {
            items = values
            updateSchedule(incremental = incremental)
            if (!clockInitialized) {
                syncPlaybackState(discontinuity = true)
            } else {
                // Re-align nextSpawnIndex without disturbing already-active slots.
                nextSpawnIndex = DanmakuLayout.firstStartingAfter(scheduled, renderClockMs.toLong() - 60L)
                if (playing && !loopPosted && scheduled.isNotEmpty() && isAttachedToWindow) {
                    startLoop()
                }
            }
        }

        private fun measureCached(text: String): Float =
            widthCache.getOrPut(text) { fill.measureText(text) }

        private fun updateSchedule(incremental: Boolean) {
            val fontDp = prefs.getInt("font", DEFAULT_FONT_DP).coerceIn(14, 36)
            val textSizePx = dp(fontDp)
            strokePx = dp(DEFAULT_STROKE_DP).coerceAtLeast(1)
            padPx = strokePx + 2
            val alphaPercent = prefs.getInt("alpha", DEFAULT_OPACITY).coerceIn(20, 100)
            val sig = "$textSizePx:$strokePx"
            if (sig != cachedStyleSig) {
                cachedStyleSig = sig
                widthCache.clear()
            }
            fill.textSize = textSizePx.toFloat()
            fill.alpha = 255
            outline.textSize = fill.textSize
            outline.alpha = 240
            outline.strokeWidth = strokePx * 1.35f
            layerPaint.alpha = alphaPercent * 255 / 100

            val metrics = fill.fontMetricsInt
            val textHeightPx = (metrics.bottom - metrics.top + strokePx * 2).coerceAtLeast(1)
            slotHeightPx = textHeightPx + padPx
            textTopOffset = padPx - metrics.top.toFloat()
            lineHeightPx = maxOf(textHeightPx, (textSizePx * 15 + 9) / 10)
            region = DanmakuArea.fromPreference(prefs.getString("area", null)).region(
                viewHeightPx = height,
                topInsetPx = minOf(dp(24), height / 16),
                bottomInsetPx = minOf(dp(44), height / 8),
                textHeightPx = textHeightPx,
            )
            val newTravel = prefs.getInt("travel", DEFAULT_TRAVEL_MS).coerceIn(3000, 15000)
            val lanes = region.laneCount(textHeightPx, lineHeightPx, MAX_LANES)
            val pinned = if (incremental && newTravel == travelMs && activeSlots.isNotEmpty()) {
                activeSlots.mapNotNull { it.bullet }
            } else emptyList()
            travelMs = newTravel
            scheduled = if (width <= 0 || height <= 0) emptyList() else DanmakuLayout.assign(
                items = items,
                lanes = lanes,
                travelMs = travelMs,
                viewportWidthPx = width,
                gapPx = dp(14) + strokePx,
                merge = prefs.getBoolean("merge", true),
                allowOverlap = false,
                density = DanmakuDensity.fromPreference(prefs.getString("density", null)),
                pinned = pinned,
                measureText = ::measureCached,
            )
        }

        fun syncPlaybackState(discontinuity: Boolean) {
            val p = player()
            val shouldRun = active && enabled && p != null && p.isPlaying && p.playbackState == Player.STATE_READY
            val newSpeed = (p?.playbackParameters?.speed ?: 1f).toDouble().coerceIn(0.25, 4.0)
            val speedChanged = abs(newSpeed - playbackSpeed) > 0.01
            playbackSpeed = newSpeed

            var snapped = false
            if (p != null) {
                val pos = p.currentPosition.coerceAtLeast(0L).toDouble()
                if (!clockInitialized || discontinuity || abs(pos - renderClockMs) > SNAP_DRIFT_MS) {
                    renderClockMs = pos
                    targetDriftMs = 0.0
                    clockInitialized = true
                    snapped = true
                } else {
                    targetDriftMs = pos - renderClockMs
                }
            }

            if (!enabled || !active) {
                playing = false
                stopLoop()
                recycleAllActive()
                return
            }

            if (snapped) {
                recycleAllActive()
                playing = shouldRun
                respawnVisibleAtCurrentClock()
                if (shouldRun && scheduled.isNotEmpty() && isAttachedToWindow) startLoop() else stopLoop()
                return
            }

            if (shouldRun != playing) {
                playing = shouldRun
                if (shouldRun) {
                    resumeActiveSlots()
                    if (scheduled.isNotEmpty() && isAttachedToWindow) startLoop()
                } else {
                    pauseActiveSlots()
                    stopLoop()
                }
            } else if (shouldRun && speedChanged) {
                resumeActiveSlots()
            }
        }

        fun onPeriodicPlayerSample(p: Player?) {
            if (p == null) {
                if (playing) {
                    playing = false
                    pauseActiveSlots()
                    stopLoop()
                }
                return
            }
            val shouldRun = active && enabled && p.isPlaying && p.playbackState == Player.STATE_READY
            val newSpeed = p.playbackParameters.speed.toDouble().coerceIn(0.25, 4.0)
            val speedChanged = abs(newSpeed - playbackSpeed) > 0.01
            playbackSpeed = newSpeed
            val pos = p.currentPosition.coerceAtLeast(0L).toDouble()

            if (!clockInitialized || abs(pos - renderClockMs) > SNAP_DRIFT_MS) {
                renderClockMs = pos
                targetDriftMs = 0.0
                clockInitialized = true
                recycleAllActive()
                playing = shouldRun
                if (enabled && active) respawnVisibleAtCurrentClock()
                if (shouldRun && scheduled.isNotEmpty() && isAttachedToWindow) startLoop() else stopLoop()
                return
            }

            targetDriftMs = pos - renderClockMs
            if (shouldRun != playing) {
                playing = shouldRun
                if (shouldRun) {
                    resumeActiveSlots()
                    if (scheduled.isNotEmpty() && isAttachedToWindow) startLoop()
                } else {
                    pauseActiveSlots()
                    stopLoop()
                }
            } else if (shouldRun) {
                if (speedChanged) resumeActiveSlots()
                if (!loopPosted && scheduled.isNotEmpty() && isAttachedToWindow) startLoop()
            }
        }

        private fun respawnVisibleAtCurrentClock() {
            if (!enabled || !active || width <= 0 || height <= 0 || scheduled.isEmpty()) return
            val now = renderClockMs
            val nowLong = now.toLong()
            val first = DanmakuLayout.firstStartingAfter(scheduled, nowLong - travelMs)
            val end = DanmakuLayout.firstStartingAfter(scheduled, nowLong)
            for (i in first until end) {
                val b = scheduled[i]
                if (now >= b.startMs && now < b.endMs - 80L) {
                    spawnSlot(b, now)
                }
            }
            nextSpawnIndex = end
        }

        private fun spawnSlot(b: ScheduledDanmaku, nowMs: Double) {
            if (b.key in activeKeys) return
            val top = region.topPx + b.lane * lineHeightPx
            if (top + slotHeightPx > region.topPx + region.heightPx + padPx) return
            val slot = idleSlots.removeFirstOrNull() ?: return
            val w = (ceil(b.widthPx.toDouble()).toInt() + padPx * 2).coerceIn(1, 4096)
            val h = slotHeightPx.coerceIn(1, 512)

            slot.armGeneration++
            val ticket = slot.armGeneration
            slot.bullet = b
            slot.slotWidth = w
            slot.slotHeight = h
            slot.padX = padPx.toFloat()
            slot.textBaseline = textTopOffset
            slot.animatingOnRenderThread = false
            slot.layout(0, top, w, top + h)
            val initialX = b.xAt(nowMs, width) - padPx
            slot.translationX = initialX
            slot.visibility = VISIBLE
            slot.setLayerType(LAYER_TYPE_HARDWARE, layerPaint)
            slot.invalidate()

            activeSlots += slot
            activeKeys += b.key

            if (playing && ValueAnimator.areAnimatorsEnabled()) {
                // Wait 1 VSync so the GPU LAYER_TYPE_HARDWARE FBO is already recorded & backed,
                // guaranteeing ViewPropertyAnimatorRT runs translationX in C++ on RenderThread.
                slot.postOnAnimation {
                    if (slot.armGeneration == ticket && slot.bullet === b && playing && active && enabled) {
                        launchRenderThreadFlight(slot, ticket, syncToClock = true)
                    }
                }
            }
        }

        private fun launchRenderThreadFlight(slot: BulletSlotView, ticket: Int, syncToClock: Boolean = false) {
            val b = slot.bullet ?: return
            val endX = -(slot.slotWidth + padPx).toFloat()
            val curX = if (syncToClock) (b.xAt(renderClockMs, width) - padPx).also { slot.translationX = it } else slot.translationX
            val totalDist = (width + slot.slotWidth).toFloat().coerceAtLeast(1f)
            val remDist = (curX - endX).coerceAtLeast(0f)
            val remMs = ((remDist / totalDist) * travelMs / playbackSpeed).toLong()
            if (remMs <= 16L) {
                recycleSlot(slot)
                return
            }
            slot.animatingOnRenderThread = true
            slot.animate().cancel()
            slot.animate()
                .translationX(endX)
                .setDuration(remMs)
                .setInterpolator(LINEAR)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (slot.armGeneration == ticket && slot.animatingOnRenderThread) {
                            recycleSlot(slot)
                        }
                    }
                })
                .start()
        }

        private fun pauseActiveSlots() {
            for (i in activeSlots.indices) {
                val slot = activeSlots[i]
                slot.armGeneration++
                val frozenX = slot.translationX
                slot.animatingOnRenderThread = false
                slot.animate().setListener(null)
                slot.animate().cancel()
                slot.translationX = frozenX
            }
        }

        private fun resumeActiveSlots() {
            val useRt = ValueAnimator.areAnimatorsEnabled()
            val snapshot = activeSlots.toList()
            for (slot in snapshot) {
                val b = slot.bullet ?: continue
                slot.armGeneration++
                val ticket = slot.armGeneration
                val frozenX = slot.translationX
                slot.animatingOnRenderThread = false
                slot.animate().setListener(null)
                slot.animate().cancel()
                slot.translationX = frozenX
                if (useRt) {
                    launchRenderThreadFlight(slot, ticket)
                }
            }
        }

        private fun recycleSlot(slot: BulletSlotView) {
            slot.armGeneration++
            slot.animatingOnRenderThread = false
            slot.animate().setListener(null)
            slot.animate().cancel()
            slot.bullet?.let { activeKeys.remove(it.key) }
            slot.bullet = null
            slot.visibility = INVISIBLE
            slot.setLayerType(LAYER_TYPE_NONE, null)
            if (activeSlots.remove(slot)) {
                idleSlots.addLast(slot)
            }
        }

        private fun recycleAllActive() {
            val copy = activeSlots.toList()
            activeSlots.clear()
            activeKeys.clear()
            for (slot in copy) {
                slot.armGeneration++
                slot.animatingOnRenderThread = false
                slot.animate().setListener(null)
                slot.animate().cancel()
                slot.bullet = null
                slot.visibility = INVISIBLE
                slot.setLayerType(LAYER_TYPE_NONE, null)
                idleSlots.addLast(slot)
            }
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
            if (lastFrameNanos != 0L) {
                val dtMs = ((frameTimeNanos - lastFrameNanos).coerceIn(0L, 80_000_000L) / 1_000_000.0) * playbackSpeed
                val correction = targetDriftMs * PLL_GAIN
                renderClockMs += dtMs + correction
                targetDriftMs -= correction
            }
            lastFrameNanos = frameTimeNanos

            val now = renderClockMs
            // Spawn any newly due bullets (most frames spawn 0 bullets = ~5ns integer check!).
            while (nextSpawnIndex < scheduled.size) {
                val candidate = scheduled[nextSpawnIndex]
                if (candidate.startMs > now) break
                nextSpawnIndex++
                if (now < candidate.endMs - 80L) {
                    spawnSlot(candidate, now)
                }
            }

            // Fallback path ONLY when the TV box has system animations disabled (animator_duration_scale == 0).
            if (!ValueAnimator.areAnimatorsEnabled() && activeSlots.isNotEmpty()) {
                var i = activeSlots.lastIndex
                while (i >= 0) {
                    val slot = activeSlots[i]
                    val b = slot.bullet
                    if (b == null || now >= b.endMs) {
                        recycleSlot(slot)
                    } else if (!slot.animatingOnRenderThread) {
                        slot.translationX = b.xAt(now, width) - padPx
                    }
                    i--
                }
            }

            choreographer.postFrameCallback(this)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            syncPlaybackState(discontinuity = true)
        }

        override fun onDetachedFromWindow() {
            stopLoop()
            recycleAllActive()
            super.onDetachedFromWindow()
        }
    }
}
