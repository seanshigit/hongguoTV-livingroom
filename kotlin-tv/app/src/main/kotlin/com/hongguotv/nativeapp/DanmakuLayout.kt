// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.util.Arrays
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

    private class PinnedSlot(val startMs: Long, val clearanceMs: Long)

    private val ITEM_ORDER = Comparator<DanmakuItem?> { a, b ->
        val c = a!!.timeMs.compareTo(b!!.timeMs)
        if (c != 0) c else a.id.compareTo(b.id)
    }

    private val PINNED_ORDER = Comparator<PinnedSlot> { a, b ->
        a.startMs.compareTo(b.startMs)
    }

    private val OUTPUT_ORDER = Comparator<ScheduledDanmaku> { a, b ->
        a.startMs.compareTo(b.startMs)
    }

    private fun mixHash(h: Int): Int = h xor (h ushr 16)

    private fun tableCapacity(expectedSize: Int): Int {
        val needed = expectedSize.toLong() * 2L
        var cap = 16L
        while (cap < needed && cap < (1L shl 30)) cap = cap shl 1
        return cap.toInt()
    }

    private fun isBlankFast(value: String): Boolean {
        if (value.isEmpty()) return true
        if (!value[0].isWhitespace()) return false
        return value.isBlank()
    }

    private fun fastTrim(value: String): String {
        val len = value.length
        if (len == 0) return value
        if (!value[0].isWhitespace() && !value[len - 1].isWhitespace()) return value
        return value.trim()
    }

    /**
     * Schedules [items] across [lanes]. Any previously scheduled items in [pinned] (already on screen
     * or entering within the next 800ms) retain their exact [ScheduledDanmaku.lane] and [ScheduledDanmaku.startMs]
     * so newly loaded 30s windows never cause visible mid-flight lane jumps, while historical bullets
     * before [pinned] still schedule normally across all lanes.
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

        val seenCap = tableCapacity(items.size)
        val seenMask = seenCap - 1
        val seenKeys = arrayOfNulls<String>(seenCap)
        val unique = arrayOfNulls<DanmakuItem>(items.size)
        var uniqueCount = 0
        for (i in items.indices) {
            val item = items[i]
            val dedupKey = if (!isBlankFast(item.id)) item.id else "${item.timeMs}:${item.text}"
            var slot = mixHash(dedupKey.hashCode()) and seenMask
            var duplicate = false
            while (true) {
                val existing = seenKeys[slot]
                if (existing == null) {
                    seenKeys[slot] = dedupKey
                    break
                }
                if (existing == dedupKey) {
                    duplicate = true
                    break
                }
                slot = (slot + 1) and seenMask
            }
            if (!duplicate) {
                unique[uniqueCount++] = item
            }
        }
        Arrays.sort(unique, 0, uniqueCount, ITEM_ORDER)

        val prepKeys = arrayOfNulls<String>(uniqueCount)
        val prepTexts = arrayOfNulls<String>(uniqueCount)
        val prepTimes = LongArray(uniqueCount)
        val prepCounts = IntArray(uniqueCount)
        var prepCount = 0

        val latestKeys = if (merge) arrayOfNulls<String>(tableCapacity(uniqueCount)) else null
        val latestIdx = if (merge) IntArray(latestKeys!!.size) else null
        val latestMask = if (latestKeys != null) latestKeys.size - 1 else 0

        for (i in 0 until uniqueCount) {
            val item = unique[i]!!
            val text = fastTrim(item.text)
            if (text.isEmpty()) continue
            if (latestKeys != null && latestIdx != null) {
                var slot = mixHash(text.hashCode()) and latestMask
                var matched = -1
                while (true) {
                    val existing = latestKeys[slot]
                    if (existing == null) break
                    if (existing == text) {
                        matched = slot
                        break
                    }
                    slot = (slot + 1) and latestMask
                }
                if (matched >= 0) {
                    val prevIdx = latestIdx[matched]
                    if (item.timeMs - prepTimes[prevIdx] <= 5000L) {
                        prepCounts[prevIdx]++
                        continue
                    }
                    latestIdx[matched] = prepCount
                } else {
                    latestKeys[slot] = text
                    latestIdx[slot] = prepCount
                }
            }
            prepKeys[prepCount] = if (!isBlankFast(item.id)) item.id else "${item.timeMs}:$text"
            prepTexts[prepCount] = text
            prepTimes[prepCount] = item.timeMs
            prepCounts[prepCount] = 1
            prepCount++
        }

        val pinnedKeys = if (pinned.isEmpty()) null else HashSet<String>(pinned.size * 2).apply {
            for (i in pinned.indices) add(pinned[i].key)
        }
        val lastStartOnLane = LongArray(lanes) { Long.MIN_VALUE }
        val clearanceMs = LongArray(lanes)
        val output = ArrayList<ScheduledDanmaku>(prepCount + pinned.size)
        var ordered = true
        var lastOutStart = Long.MIN_VALUE

        // Track pinned occupancy as per-lane sorted intervals instead of overwriting chronological lastStartOnLane,
        // so historical bullets (< pinned.startMs) still schedule cleanly while avoiding mid-flight collisions.
        var pinnedOnLane: Array<ArrayList<PinnedSlot>?>? = null
        if (pinned.isNotEmpty()) {
            val buckets = arrayOfNulls<ArrayList<PinnedSlot>>(lanes)
            for (i in pinned.indices) {
                val locked = pinned[i]
                if (locked.lane !in 0 until lanes) continue
                val clearance = ceil(travelMs * (locked.widthPx.toDouble() + gapPx) / (viewportWidthPx + locked.widthPx))
                    .toLong().coerceAtLeast(MIN_GAP_MS)
                val list = buckets[locked.lane] ?: ArrayList<PinnedSlot>(2).also { buckets[locked.lane] = it }
                list += PinnedSlot(locked.startMs, clearance)
                if (locked.startMs < lastOutStart) ordered = false
                lastOutStart = locked.startMs
                output += locked
            }
            for (l in 0 until lanes) {
                val list = buckets[l]
                if (list != null && list.size > 1) list.sortWith(PINNED_ORDER)
            }
            pinnedOnLane = buckets
        }

        var overflowCount = 0
        var nextStart = Long.MIN_VALUE
        val effectiveMaxDelay = maxDelayMs.coerceAtLeast(0L)
        val startGap = density.startGapMs
        for (i in 0 until prepCount) {
            val key = prepKeys[i]!!
            if (pinnedKeys != null && key in pinnedKeys) continue
            val entryTime = prepTimes[i]
            val earliestStart = maxOf(entryTime, nextStart)
            val latestStart = entryTime + effectiveMaxDelay
            if (earliestStart > latestStart) continue
            val count = prepCounts[i]
            val rawText = prepTexts[i]!!
            val display = if (count > 1) "$rawText ×$count" else rawText
            val widthPx = measureText(display)
            val clearance = ceil(travelMs * (widthPx.toDouble() + gapPx) / (viewportWidthPx + widthPx))
                .toLong().coerceAtLeast(MIN_GAP_MS)
            var bestLane = 0
            var bestStart = Long.MAX_VALUE
            for (lane in 0 until lanes) {
                val prevStart = lastStartOnLane[lane]
                var earliest = if (prevStart == Long.MIN_VALUE) earliestStart
                else maxOf(earliestStart, prevStart + maxOf(clearanceMs[lane], clearance))
                val lanePinned = pinnedOnLane?.get(lane)
                if (lanePinned != null) {
                    for (pIdx in lanePinned.indices) {
                        val p = lanePinned[pIdx]
                        val req = maxOf(p.clearanceMs, clearance)
                        if (earliest < p.startMs + req && earliest + req > p.startMs) {
                            earliest = p.startMs + req
                        }
                    }
                }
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
            val item = ScheduledDanmaku(key, display, bestStart, bestLane, bestStart + travelMs, count, widthPx)
            lastStartOnLane[bestLane] = bestStart
            clearanceMs[bestLane] = clearance
            if (bestStart < lastOutStart) ordered = false
            lastOutStart = bestStart
            output += item
            if (startGap > 0L) nextStart = bestStart + startGap
        }
        if (!ordered) output.sortWith(OUTPUT_ORDER)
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
