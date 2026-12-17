// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import kotlin.math.ceil

internal data class DanmakuItem(val id: String, val text: String, val timeMs: Long)

internal data class ScheduledDanmaku(
    val key: String,
    val text: String,
    val startMs: Long,
    val lane: Int,
    val endMs: Long,
    val count: Int,
    val widthPx: Float,
) {
    fun xAt(timeMs: Double, viewportWidthPx: Int): Float =
        (viewportWidthPx - (viewportWidthPx + widthPx) * (timeMs - startMs) / (endMs - startMs)).toFloat()
}

internal data class DanmakuRegion(val topPx: Int, val heightPx: Int) {
    fun laneCount(textHeightPx: Int, lineHeightPx: Int, maxRows: Int): Int =
        if (heightPx < textHeightPx) 0 else minOf(maxRows, 1 + (heightPx - textHeightPx) / lineHeightPx)
}

internal enum class DanmakuArea(val preference: String, val label: String, private val fraction: Float) {
    TOP_QUARTER("top_quarter", "顶部 1/4", 0.25f),
    TOP_HALF("top", "顶部 1/2", 0.5f),
    TOP_THREE_QUARTERS("top_three_quarters", "顶部 3/4", 0.75f),
    FULL("full", "全屏", 1f);

    fun region(viewHeightPx: Int, topInsetPx: Int, bottomInsetPx: Int, textHeightPx: Int): DanmakuRegion {
        val top = topInsetPx
        val available = (viewHeightPx - top - bottomInsetPx).coerceAtLeast(0)
        val height = (available * fraction).toInt().coerceAtLeast(textHeightPx).coerceAtMost(available)
        return DanmakuRegion(top, height)
    }

    companion object {
        fun fromPreference(value: String?): DanmakuArea = entries.firstOrNull { it.preference == value } ?: TOP_HALF
    }
}

internal enum class DanmakuDensity(val preference: String, val label: String, val startGapMs: Long) {
    STANDARD("standard", "标准", 0),
    RELAXED("relaxed", "较疏", 500),
    SPARSE("sparse", "稀疏", 1000);

    companion object {
        fun fromPreference(value: String?): DanmakuDensity = entries.firstOrNull { it.preference == value } ?: STANDARD
    }
}

internal object DanmakuLayout {
    const val MIN_GAP_MS = 400L
    const val MAX_DELAY_MS = 3000L

    /**
     * Schedules [items] across [lanes]. Any previously scheduled items in [pinned] (already on screen
     * or entering within the next 800ms) retain their exact [ScheduledDanmaku.lane] and [ScheduledDanmaku.startMs]
     * so newly loaded 30s windows never cause visible mid-flight lane jumps.
     */
    fun assign(
        items: List<DanmakuItem>,
        lanes: Int,
        travelMs: Int,
        viewportWidthPx: Int,
        gapPx: Int,
        merge: Boolean = true,
        allowOverlap: Boolean = false,
        maxDelayMs: Long = MAX_DELAY_MS,
        density: DanmakuDensity = DanmakuDensity.STANDARD,
        pinned: List<ScheduledDanmaku> = emptyList(),
        measureText: (String) -> Float,
    ): List<ScheduledDanmaku> {
        if (items.isEmpty() || lanes <= 0 || travelMs <= 0 || viewportWidthPx <= 0) return emptyList()
        val unique = items.distinctBy { it.id.ifBlank { "${it.timeMs}:${it.text}" } }
            .sortedWith(compareBy<DanmakuItem> { it.timeMs }.thenBy { it.id })
        data class Prepared(val key: String, val text: String, val timeMs: Long, var count: Int)
        val prepared = ArrayList<Prepared>(unique.size)
        val latest = HashMap<String, Int>()
        for (item in unique) {
            val text = item.text.trim()
            if (text.isEmpty()) continue
            val itemKey = item.id.ifBlank { "${item.timeMs}:$text" }
            val index = if (merge) latest[text] else null
            val previous = index?.let { prepared[it] }
            if (previous != null && item.timeMs - previous.timeMs <= 5000L) {
                previous.count += 1
            } else {
                latest[text] = prepared.size
                prepared += Prepared(itemKey, text, item.timeMs, 1)
            }
        }

        val pinnedByKey = if (pinned.isEmpty()) emptyMap() else pinned.associateBy { it.key }
        val lastOnLane = arrayOfNulls<ScheduledDanmaku>(lanes)
        val clearanceMs = LongArray(lanes)
        val output = ArrayList<ScheduledDanmaku>(prepared.size)

        // Seed lane occupancy with pinned items first so new bullets respect in-flight bullets.
        for (locked in pinned) {
            if (locked.lane !in 0 until lanes) continue
            val clearance = ceil(travelMs * (locked.widthPx.toDouble() + gapPx) / (viewportWidthPx + locked.widthPx))
                .toLong().coerceAtLeast(MIN_GAP_MS)
            val prev = lastOnLane[locked.lane]
            if (prev == null || locked.startMs >= prev.startMs) {
                lastOnLane[locked.lane] = locked
                clearanceMs[locked.lane] = clearance
            }
            output += locked
        }

        var overflowCount = 0
        var nextStart = Long.MIN_VALUE
        for (entry in prepared) {
            if (entry.key in pinnedByKey) continue
            val earliestStart = maxOf(entry.timeMs, nextStart)
            val latestStart = entry.timeMs + maxDelayMs.coerceAtLeast(0)
            if (earliestStart > latestStart) continue
            val display = if (entry.count > 1) "${entry.text} ×${entry.count}" else entry.text
            val widthPx = measureText(display)
            val clearance = ceil(travelMs * (widthPx.toDouble() + gapPx) / (viewportWidthPx + widthPx))
                .toLong().coerceAtLeast(MIN_GAP_MS)
            var bestLane = 0
            var bestStart = Long.MAX_VALUE
            for (lane in 0 until lanes) {
                val previous = lastOnLane[lane]
                val earliest = if (previous == null) earliestStart
                else maxOf(earliestStart, previous.startMs + maxOf(clearanceMs[lane], clearance))
                if (earliest < bestStart) {
                    bestStart = earliest
                    bestLane = lane
                }
            }
            if (bestStart > latestStart) {
                if (!allowOverlap) continue
                bestLane = overflowCount++ % lanes
                bestStart = latestStart
            }
            val item = ScheduledDanmaku(entry.key, display, bestStart, bestLane, bestStart + travelMs, entry.count, widthPx)
            lastOnLane[bestLane] = item
            clearanceMs[bestLane] = clearance
            output += item
            if (density.startGapMs > 0) nextStart = bestStart + density.startGapMs
        }
        output.sortBy { it.startMs }
        return output
    }

    fun firstStartingAfter(items: List<ScheduledDanmaku>, timeMs: Long): Int {
        var low = 0
        var high = items.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (items[mid].startMs <= timeMs) low = mid + 1 else high = mid
        }
        return low
    }
}
