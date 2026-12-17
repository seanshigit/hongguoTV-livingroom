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
import android.os.SystemClock
import android.util.LruCache
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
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
 * Silky-smooth Android TV danmaku overlay:
 * 1. Hardware VSync Choreographer sub-millisecond clock + gentle PLL drift correction against ExoPlayer.
 * 2. Pre-rendered Bitmap sprite LRU cache so per-frame onDraw only blits GPU textures (no per-frame CJK stroke rasterization).
 * 3. Background JSON parsing, cached text measurements, and pinned in-flight lanes so new 30s windows never drop frames or jump lanes.
 */
class TvDanmaku(
    private val activity: Activity,
    http: OkHttpClient,
    private val player: () -> Player?,
    private val identity: () -> Pair<String, String>?,
) {
    private companion object {
        const val DEFAULT_FONT_DP = 22
        const val DEFAULT_TRAVEL_MS = 7800
        const val DEFAULT_OPACITY = 85
        const val DEFAULT_STROKE_DP = 2
        const val MAX_LANES = 10
        const val SNAP_DRIFT_MS = 180.0
        const val PLL_GAIN = 0.06
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-danmaku").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val timed = TimedComments(http, PlaybackDeviceSession.shared)
    private val prefs = activity.getSharedPreferences("danmaku-v1", 0)
    private var active = false
    private var key: Pair<String, String>? = null
    private var scope: RequestScope? = null
    private var generation = 0
    private var overlay: BulletView? = null
    private var loading = false
    private var failedAt = 0L
    private var dialog: AlertDialog? = null
    private val pages = linkedMapOf<Long, JSONObject>()
    private val pageItems = linkedMapOf<Long, List<DanmakuItem>>()

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", true)
        set(value) {
            prefs.edit().putBoolean("enabled", value).apply()
            overlay?.syncPlaybackState(forceSnap = true)
        }

    fun toggleEnabled(): Boolean {
        val next = !enabled
        enabled = next
        return next
    }

    /** Instant notification from MainActivity Player.Listener (0ms play/pause/speed/seek response). */
    fun notifyPlayerStateChanged(discontinuity: Boolean = false) {
        if (!active) return
        overlay?.syncPlaybackState(forceSnap = discontinuity)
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
            overlay?.onPeriodicPlayerSample(p)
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
        overlay?.let {
            it.stopLoop()
            (it.parent as? ViewGroup)?.removeView(it)
        }
        overlay = BulletView().also {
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
            overlay?.syncPlaybackState(forceSnap = true)
            main.post(tick)
        } else {
            reset()
            overlay?.stopLoop()
            overlay?.invalidate()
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
        overlay?.clearAll()
        key = null
    }

    fun destroy() {
        dialog?.dismiss()
        dialog = null
        foreground(false)
        overlay?.clearAll()
        worker.shutdownNow()
    }

    private fun updateOverlayRows(incremental: Boolean) {
        val view = overlay ?: return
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
                // Parse DanmakuItems off the main thread to avoid UI jank during playback.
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
        val speedSteps = listOf(10500 to "较慢", DEFAULT_TRAVEL_MS to "标准", 5800 to "较快")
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
                overlay?.invalidateStyleAndLayout()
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

    private inner class BulletView : View(activity), Choreographer.FrameCallback {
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
        private val spritePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

        // Pre-rendered text sprite cache (~6 MB cap on TV, avoids per-frame CJK stroke rasterization).
        private val spriteCache = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
        }
        private val widthCache = HashMap<String, Float>(256)
        private var cachedStyleSignature = ""

        private var items: List<DanmakuItem> = emptyList()
        private var scheduled: List<ScheduledDanmaku> = emptyList()
        private var region = DanmakuRegion(0, 0)
        private var travelMs = DEFAULT_TRAVEL_MS
        private var strokePx = dp(DEFAULT_STROKE_DP)
        private var padPx = 4
        private var textTopOffset = 0f
        private var spriteHeightPx = 1
        private var lineHeightPx = 1

        fun clearAll() {
            items = emptyList()
            scheduled = emptyList()
            clockInitialized = false
            renderClockMs = 0.0
            targetDriftMs = 0.0
            stopLoop()
            invalidate()
        }

        fun invalidateStyleAndLayout() {
            spriteCache.evictAll()
            widthCache.clear()
            updateLayout(incremental = false)
            syncPlaybackState(forceSnap = false)
        }

        fun setItems(values: List<DanmakuItem>, incremental: Boolean) {
            items = values
            updateLayout(incremental = incremental)
            syncPlaybackState(forceSnap = !clockInitialized)
        }

        fun syncPlaybackState(forceSnap: Boolean) {
            val p = player()
            val shouldRun = active && enabled && p != null && p.isPlaying && p.playbackState == Player.STATE_READY
            playbackSpeed = (p?.playbackParameters?.speed ?: 1f).toDouble().coerceIn(0.25, 4.0)
            if (p != null) {
                val pos = p.currentPosition.coerceAtLeast(0L).toDouble()
                if (!clockInitialized || forceSnap || abs(pos - renderClockMs) > SNAP_DRIFT_MS) {
                    renderClockMs = pos
                    targetDriftMs = 0.0
                    clockInitialized = true
                } else {
                    targetDriftMs = pos - renderClockMs
                }
            }
            playing = shouldRun
            if (shouldRun && scheduled.isNotEmpty() && isAttachedToWindow) {
                startLoop()
            } else {
                stopLoop()
                invalidate()
            }
        }

        fun onPeriodicPlayerSample(p: Player?) {
            if (p == null) {
                if (playing) {
                    playing = false
                    stopLoop()
                    invalidate()
                }
                return
            }
            val shouldRun = active && enabled && p.isPlaying && p.playbackState == Player.STATE_READY
            playbackSpeed = p.playbackParameters.speed.toDouble().coerceIn(0.25, 4.0)
            val pos = p.currentPosition.coerceAtLeast(0L).toDouble()
            if (!clockInitialized || abs(pos - renderClockMs) > SNAP_DRIFT_MS) {
                renderClockMs = pos
                targetDriftMs = 0.0
                clockInitialized = true
                if (!shouldRun) invalidate()
            } else {
                targetDriftMs = pos - renderClockMs
            }
            if (shouldRun != playing) {
                playing = shouldRun
                if (shouldRun && scheduled.isNotEmpty() && isAttachedToWindow) startLoop()
                else {
                    stopLoop()
                    invalidate()
                }
            } else if (shouldRun && !loopPosted && scheduled.isNotEmpty() && isAttachedToWindow) {
                startLoop()
            }
        }

        private fun startLoop() {
            if (loopPosted) return
            loopPosted = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(this)
        }

        fun stopLoop() {
            if (!loopPosted) return
            loopPosted = false
            lastFrameNanos = 0L
            choreographer.removeFrameCallback(this)
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!loopPosted) return
            if (!active || !enabled || !playing || !isAttachedToWindow || scheduled.isEmpty()) {
                loopPosted = false
                lastFrameNanos = 0L
                invalidate()
                return
            }
            if (lastFrameNanos != 0L) {
                val dtMs = ((frameTimeNanos - lastFrameNanos).coerceIn(0L, 80_000_000L) / 1_000_000.0) * playbackSpeed
                val correction = targetDriftMs * PLL_GAIN
                renderClockMs += dtMs + correction
                targetDriftMs -= correction
            }
            lastFrameNanos = frameTimeNanos
            invalidate()
            choreographer.postFrameCallback(this)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            syncPlaybackState(forceSnap = true)
        }

        override fun onDetachedFromWindow() {
            stopLoop()
            super.onDetachedFromWindow()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateLayout(incremental = false)
        }

        private fun measureCached(text: String): Float =
            widthCache.getOrPut(text) { fill.measureText(text) }

        private fun spriteFor(text: String, widthPx: Float): Bitmap? {
            if (widthPx <= 0f || spriteHeightPx <= 0) return null
            spriteCache.get(text)?.let { return it }
            val bmpW = (ceil(widthPx.toDouble()).toInt() + padPx * 2).coerceIn(1, 4096)
            val bmpH = spriteHeightPx.coerceIn(1, 512)
            return runCatching {
                val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                val x = padPx.toFloat()
                val baseline = textTopOffset
                c.drawText(text, x, baseline, outline)
                c.drawText(text, x, baseline, fill)
                spriteCache.put(text, bmp)
                bmp
            }.getOrNull()
        }

        private fun updateLayout(incremental: Boolean) {
            val fontDp = prefs.getInt("font", DEFAULT_FONT_DP).coerceIn(14, 36)
            val textSizePx = dp(fontDp)
            strokePx = dp(DEFAULT_STROKE_DP).coerceAtLeast(1)
            padPx = strokePx + 2
            val alphaPercent = prefs.getInt("alpha", DEFAULT_OPACITY).coerceIn(20, 100)
            val styleSig = "$textSizePx:$strokePx"
            if (styleSig != cachedStyleSignature) {
                cachedStyleSignature = styleSig
                spriteCache.evictAll()
                widthCache.clear()
            }
            fill.textSize = textSizePx.toFloat()
            fill.alpha = 255
            outline.textSize = fill.textSize
            outline.alpha = 240
            outline.strokeWidth = (strokePx * 1.35f)
            spritePaint.alpha = alphaPercent * 255 / 100

            val metrics = fill.fontMetricsInt
            val textHeightPx = (metrics.bottom - metrics.top + strokePx * 2).coerceAtLeast(1)
            spriteHeightPx = textHeightPx + padPx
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
            val nowMs = renderClockMs.toLong()
            // Freeze bullets currently on screen or entering within 800ms so they never jump lanes.
            val pinned = if (incremental && newTravel == travelMs && scheduled.isNotEmpty()) {
                val from = DanmakuLayout.firstStartingAfter(scheduled, nowMs - newTravel)
                val until = DanmakuLayout.firstStartingAfter(scheduled, nowMs + 800L)
                if (from < until) scheduled.subList(from, until).toList() else emptyList()
            } else emptyList()
            travelMs = newTravel
            scheduled = DanmakuLayout.assign(
                items = items,
                lanes = lanes,
                travelMs = travelMs,
                viewportWidthPx = width,
                gapPx = dp(12) + strokePx,
                merge = prefs.getBoolean("merge", true),
                allowOverlap = false,
                density = DanmakuDensity.fromPreference(prefs.getString("density", null)),
                pinned = pinned,
                measureText = ::measureCached,
            )
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!active || scheduled.isEmpty() || !enabled) return
            if (!clockInitialized) {
                val p = player() ?: return
                renderClockMs = p.currentPosition.coerceAtLeast(0L).toDouble()
                clockInitialized = true
            }
            val now = renderClockMs
            val nowLong = now.toLong()
            val first = DanmakuLayout.firstStartingAfter(scheduled, nowLong - travelMs - 50L)
            val end = DanmakuLayout.firstStartingAfter(scheduled, nowLong + 50L)
            if (first < end) {
                val saveCount = canvas.save()
                canvas.clipRect(0, region.topPx, width, region.topPx + region.heightPx)
                for (index in first until end) {
                    val item = scheduled[index]
                    if (now < item.startMs || now >= item.endMs) continue
                    val x = item.xAt(now, width)
                    val top = (region.topPx + item.lane * lineHeightPx).toFloat()
                    val sprite = spriteFor(item.text, item.widthPx)
                    if (sprite != null) {
                        canvas.drawBitmap(sprite, x - padPx, top - padPx * 0.5f, spritePaint)
                    } else {
                        val baseline = top + textTopOffset - padPx * 0.5f
                        canvas.drawText(item.text, x, baseline, outline)
                        canvas.drawText(item.text, x, baseline, fill)
                    }
                }
                canvas.restoreToCount(saveCount)
            }
            // Pre-warm at most 1 upcoming sprite per frame (within next 1.2s) so entry frame has zero allocation spike!
            val lookaheadEnd = DanmakuLayout.firstStartingAfter(scheduled, nowLong + 1200L)
            for (index in end until minOf(lookaheadEnd, end + 6)) {
                val upcoming = scheduled[index]
                if (spriteCache.get(upcoming.text) == null) {
                    spriteFor(upcoming.text, upcoming.widthPx)
                    break
                }
            }
        }
    }
}
