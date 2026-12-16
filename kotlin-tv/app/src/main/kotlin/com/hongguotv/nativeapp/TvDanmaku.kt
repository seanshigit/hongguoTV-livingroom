// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.Player
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RequestScope
import com.hongguotv.core.TimedComments
import java.util.concurrent.Executors
import okhttp3.OkHttpClient
import org.json.JSONObject

/** Anonymous, read-only TV danmaku overlay synced to ExoPlayer playback position. */
class TvDanmaku(
    private val activity: Activity,
    http: OkHttpClient,
    private val player: () -> Player?,
    private val identity: () -> Pair<String, String>?,
) {
    private companion object {
        const val DEFAULT_FONT_DP = 22
        const val DEFAULT_TRAVEL_MS = 7500
        const val DEFAULT_OPACITY = 85
        const val DEFAULT_STROKE_DP = 2
        const val MAX_LANES = 10
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "hongguotv-danmaku") }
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

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", true)
        set(value) {
            prefs.edit().putBoolean("enabled", value).apply()
            overlay?.invalidate()
        }

    fun toggleEnabled(): Boolean {
        val next = !enabled
        enabled = next
        return next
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
            overlay?.running = p?.isPlaying == true && enabled
            overlay?.invalidate()
            if (
                p != null &&
                next != null &&
                enabled &&
                !loading &&
                p.duration in 1..86400000 &&
                p.currentPosition < p.duration &&
                (failedAt == 0L || SystemClock.elapsedRealtime() - failedAt > 15000)
            ) {
                TimedCommentWindows.next(pages.values.toList(), p.currentPosition, p.duration)
                    ?.let { loadTimed(next, it, p.duration) }
            }
            main.postDelayed(this, 500)
        }
    }

    fun attach(root: FrameLayout) {
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = BulletView().also {
            it.isFocusable = false
            it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            root.addView(it, FrameLayout.LayoutParams(-1, -1))
        }
        updateOverlayRows()
    }

    fun foreground(value: Boolean) {
        active = value
        main.removeCallbacks(tick)
        if (value) {
            main.post(tick)
        } else {
            reset()
            overlay?.running = false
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
        overlay?.setRows(emptyList())
        key = null
    }

    fun destroy() {
        dialog?.dismiss()
        dialog = null
        foreground(false)
        worker.shutdownNow()
    }

    private fun updateOverlayRows() {
        val view = overlay ?: return
        view.setRows(pages.values.flatMap { page ->
            val rows = page.getJSONArray("items")
            (0 until rows.length()).map { rows.getJSONObject(it) }
        })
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
                main.post {
                    if (ticket != generation || !active) return@post
                    loading = false
                    pages[start] = page
                    while (pages.size > 96) {
                        pages.remove(pages.keys.maxBy { kotlin.math.abs(it - start) })
                    }
                    updateOverlayRows()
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
        val speedSteps = listOf(10000 to "较慢", 7500 to "标准", 5500 to "较快")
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
                overlay?.updateLayout()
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

    private inner class BulletView : View(activity) {
        var running = false
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }
        private val outline = Paint(fill).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            color = Color.BLACK
        }
        private var items: List<DanmakuItem> = emptyList()
        private var scheduled: List<ScheduledDanmaku> = emptyList()
        private var region = DanmakuRegion(0, 0)
        private var travelMs = DEFAULT_TRAVEL_MS
        private var firstBaseline = 0f
        private var lineHeightPx = 0

        fun setRows(values: List<JSONObject>) {
            items = values.mapNotNull {
                val text = it.optString("text").trim()
                val at = it.optLong("timeMS", -1)
                if (text.isEmpty() || at < 0) null
                else DanmakuItem(it.optString("id"), text, at)
            }
            updateLayout()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateLayout()
        }

        fun updateLayout() {
            val textSizePx = dp(prefs.getInt("font", DEFAULT_FONT_DP).coerceIn(14, 36))
            val strokePx = dp(DEFAULT_STROKE_DP)
            val alpha = prefs.getInt("alpha", DEFAULT_OPACITY).coerceIn(20, 100) * 255 / 100
            fill.textSize = textSizePx.toFloat()
            fill.alpha = alpha
            outline.textSize = fill.textSize
            outline.alpha = alpha
            outline.strokeWidth = strokePx.toFloat()

            val metrics = fill.fontMetricsInt
            val textHeightPx = (metrics.bottom - metrics.top + strokePx).coerceAtLeast(1)
            lineHeightPx = maxOf(textHeightPx, (textSizePx * 15 + 9) / 10)
            region = DanmakuArea.fromPreference(prefs.getString("area", null)).region(
                viewHeightPx = height,
                topInsetPx = minOf(dp(24), height / 16),
                bottomInsetPx = minOf(dp(44), height / 8),
                textHeightPx = textHeightPx,
            )
            firstBaseline = region.topPx - metrics.top + strokePx / 2f
            travelMs = prefs.getInt("travel", DEFAULT_TRAVEL_MS).coerceIn(3000, 15000)
            val lanes = region.laneCount(textHeightPx, lineHeightPx, MAX_LANES)
            scheduled = DanmakuLayout.assign(
                items = items,
                lanes = lanes,
                travelMs = travelMs,
                viewportWidthPx = width,
                gapPx = dp(10) + strokePx,
                merge = prefs.getBoolean("merge", true),
                allowOverlap = false,
                density = DanmakuDensity.fromPreference(prefs.getString("density", null)),
                measureText = fill::measureText,
            )
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val p = player() ?: return
            if (!active || scheduled.isEmpty() || !enabled) return
            val now = p.currentPosition
            val first = DanmakuLayout.firstStartingAfter(scheduled, now - travelMs)
            val end = DanmakuLayout.firstStartingAfter(scheduled, now)
            if (first < end) {
                val saveCount = canvas.save()
                canvas.clipRect(0, region.topPx, width, region.topPx + region.heightPx)
                for (index in first until end) {
                    val item = scheduled[index]
                    val x = item.xAt(now, width)
                    val y = firstBaseline + item.lane * lineHeightPx
                    canvas.drawText(item.text, x, y, outline)
                    canvas.drawText(item.text, x, y, fill)
                }
                canvas.restoreToCount(saveCount)
            }
            if (running && isAttachedToWindow) postInvalidateOnAnimation()
        }
    }
}
