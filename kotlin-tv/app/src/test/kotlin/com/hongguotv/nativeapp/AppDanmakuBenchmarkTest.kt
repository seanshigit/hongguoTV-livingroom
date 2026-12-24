// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.reflect.Method
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDanmakuBenchmarkTest {
    companion object {
        private val threadBeanAndAllocMethod: Pair<Any, Method>? = runCatching {
            val factory = Class.forName("java.lang.management.ManagementFactory")
            val bean = factory.getMethod("getThreadMXBean").invoke(null) ?: return@runCatching null
            val sunIface = Class.forName("com.sun.management.ThreadMXBean")
            if (!sunIface.isInstance(bean)) return@runCatching null
            val supported = sunIface.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as? Boolean == true
            if (!supported) return@runCatching null
            val enabled = sunIface.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as? Boolean == true
            if (!enabled) {
                sunIface.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(bean, true)
            }
            val getAlloc = sunIface.getMethod("getCurrentThreadAllocatedBytes")
            bean to getAlloc
        }.getOrNull()
    }

    @Volatile
    private var blackhole: Long = 0L

    private fun threadAllocatedBytes(): Long {
        val (bean, method) = threadBeanAndAllocMethod ?: return -1L
        return (method.invoke(bean) as? Long) ?: -1L
    }

    private fun clearanceMs(widthPx: Float, travelMs: Int, viewportWidthPx: Int, gapPx: Int): Long =
        ceil(travelMs * (widthPx.toDouble() + gapPx) / (viewportWidthPx + widthPx))
            .toLong()
            .coerceAtLeast(DanmakuLayout.MIN_GAP_MS)

    private fun buildPinnedRetentionFixtures(pinnedLaneCount: Int): Pair<List<DanmakuItem>, List<ScheduledDanmaku>> {
        val travelMs = 8500
        val widthPx = 420f
        val items = ArrayList<DanmakuItem>(200)
        // 168 historical items (< 177_000ms): 14 bursts of 12 distinct bullets spaced 12s apart.
        for (burst in 0 until 14) {
            val base = 5_000L + burst * 12_000L
            for (j in 0 until 12) {
                val idx = burst * 12 + j
                items += DanmakuItem(
                    id = "hist-$idx",
                    text = "历史剧情高能弹幕第${idx}条",
                    timeMs = base + j * 40L,
                )
            }
        }
        // Pinned active bullets around t = 180_000ms across pinnedLaneCount of 8 lanes.
        val pinned = ArrayList<ScheduledDanmaku>(pinnedLaneCount)
        for (lane in 0 until pinnedLaneCount) {
            val id = "pin-$lane"
            val start = 179_800L + lane * 80L
            val text = "当前屏幕在飞弹幕第${lane}条"
            items += DanmakuItem(id = id, text = text, timeMs = start)
            pinned += ScheduledDanmaku(
                key = id,
                text = text,
                startMs = start,
                lane = lane,
                endMs = start + travelMs,
                count = 1,
                widthPx = widthPx,
            )
        }
        // Remaining items in [179_900..210_000ms] to reach 200 total and exercise collision avoidance near pinned.
        val remaining = 200 - items.size
        for (i in 0 until remaining) {
            val timeMs = if (i < 10) 179_900L + i * 70L else 183_000L + (i - 10) * 1_200L
            items += DanmakuItem(
                id = "tail-$i",
                text = "后续窗口新弹幕第${i}条",
                timeMs = timeMs,
            )
        }
        return items to pinned
    }

    private fun countPinnedOverlaps(
        output: List<ScheduledDanmaku>,
        pinned: List<ScheduledDanmaku>,
        travelMs: Int,
        viewportWidthPx: Int,
        gapPx: Int,
    ): Int {
        val pinnedKeys = pinned.mapTo(HashSet()) { it.key }
        var overlaps = 0
        for (item in output) {
            if (item.key in pinnedKeys) continue
            val itemClear = clearanceMs(item.widthPx, travelMs, viewportWidthPx, gapPx)
            for (locked in pinned) {
                if (item.lane != locked.lane) continue
                val req = maxOf(itemClear, clearanceMs(locked.widthPx, travelMs, viewportWidthPx, gapPx))
                if (abs(item.startMs - locked.startMs) < req) {
                    overlaps++
                }
            }
        }
        return overlaps
    }

    @Test
    fun benchmarkDanmakuPinnedRetention() {
        val lanes = 8
        val travelMs = 8500
        val viewportWidthPx = 1920
        val gapPx = 16
        val widthPx = 420f
        val totalHistorical = 168

        val (items6, pinned6) = buildPinnedRetentionFixtures(pinnedLaneCount = 6)
        assertEquals(200, items6.size)
        val out6 = DanmakuLayout.assign(
            items = items6,
            lanes = lanes,
            travelMs = travelMs,
            viewportWidthPx = viewportWidthPx,
            gapPx = gapPx,
            pinned = pinned6,
            measureText = { widthPx },
        )
        val retained6 = out6.count { it.startMs < 177_000L }
        val pct6 = retained6 * 100.0 / totalHistorical
        val overlaps6 = countPinnedOverlaps(out6, pinned6, travelMs, viewportWidthPx, gapPx)
        println(
            String.format(
                Locale.US,
                "BENCH|app|danmaku_pinned_retention|retained=%d|total=%d|retentionPct=%.1f|overlaps=%d",
                retained6,
                totalHistorical,
                pct6,
                overlaps6,
            ),
        )

        val (items8, pinned8) = buildPinnedRetentionFixtures(pinnedLaneCount = 8)
        assertEquals(200, items8.size)
        val out8 = DanmakuLayout.assign(
            items = items8,
            lanes = lanes,
            travelMs = travelMs,
            viewportWidthPx = viewportWidthPx,
            gapPx = gapPx,
            pinned = pinned8,
            measureText = { widthPx },
        )
        val retained8 = out8.count { it.startMs < 177_000L }
        val pct8 = retained8 * 100.0 / totalHistorical
        val overlaps8 = countPinnedOverlaps(out8, pinned8, travelMs, viewportWidthPx, gapPx)
        println(
            String.format(
                Locale.US,
                "BENCH|app|danmaku_pinned_all8_retention|retained=%d|total=%d|retentionPct=%.1f|overlaps=%d",
                retained8,
                totalHistorical,
                pct8,
                overlaps8,
            ),
        )
        assertEquals(totalHistorical, retained6)
        assertEquals(0, overlaps6)
        val out6ByKey = out6.associateBy { it.key }
        for (p in pinned6) {
            val actual = out6ByKey[p.key]
            assertNotNull(actual)
            assertEquals(p.lane, actual!!.lane)
            assertEquals(p.startMs, actual.startMs)
        }
        assertEquals(totalHistorical, retained8)
        assertEquals(0, overlaps8)
        val out8ByKey = out8.associateBy { it.key }
        for (p in pinned8) {
            val actual = out8ByKey[p.key]
            assertNotNull(actual)
            assertEquals(p.lane, actual!!.lane)
            assertEquals(p.startMs, actual.startMs)
        }
    }

    @Test
    fun benchmarkDanmakuAssign4000() {
        val lanes = 8
        val travelMs = 8500
        val viewportWidthPx = 1920
        val gapPx = 16
        val popular = arrayOf("哈哈哈哈", "前方高能", "太好看了", "反转太快了", "主角太帅了", "名场面来了")
        val items = ArrayList<DanmakuItem>(4000)
        for (i in 0 until 4000) {
            val jitter = if (i % 50 == 49) -200L else (i % 5) * 17L
            val timeMs = (i * 150L + jitter).coerceAtLeast(0L)
            val isDup = i > 0 && i % 7 == 0
            val text = if (isDup) popular[(i / 28) % popular.size] else "剧情讨论弹幕内容第${i}条真精彩"
            val id = if (i % 20 == 0) "" else "dm-$i"
            items += DanmakuItem(id = id, text = text, timeMs = timeMs)
        }
        val measure: (String) -> Float = { text -> 140f + text.length.coerceAtMost(24) * 18f }

        repeat(5) {
            val res = DanmakuLayout.assign(items, lanes, travelMs, viewportWidthPx, gapPx, merge = true, measureText = measure)
            blackhole += res.size
        }

        val runs = 25
        val allocBefore = threadAllocatedBytes()
        val startNs = System.nanoTime()
        var totalScheduled = 0L
        repeat(runs) {
            val res = DanmakuLayout.assign(items, lanes, travelMs, viewportWidthPx, gapPx, merge = true, measureText = measure)
            totalScheduled += res.size
        }
        val elapsedNs = System.nanoTime() - startNs
        val allocAfter = threadAllocatedBytes()
        blackhole += totalScheduled

        val avgWallMs = (elapsedNs / 1_000_000.0) / runs
        val avgAllocBytes = if (allocBefore >= 0L && allocAfter >= allocBefore) (allocAfter - allocBefore) / runs else -1L
        println(
            String.format(
                Locale.US,
                "BENCH|app|danmaku_assign_4000|wallMs=%.3f|allocBytes=%d|scheduled=%d",
                avgWallMs,
                avgAllocBytes,
                totalScheduled / runs,
            ),
        )
        assertTrue(totalScheduled > 0L)
    }

    @Test
    fun benchmarkArtworkRead120Kb() {
        val payload = ByteArray(120 * 1024) { (it * 31 + 7).toByte() }
        val maxBytes = 4 * 1024 * 1024
        val contentLength = payload.size.toLong()

        repeat(10) {
            val bytes = ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(payload), contentLength, maxBytes) { false }
            assertNotNull(bytes)
            blackhole += bytes!!.size
        }

        val runs = 100
        val allocBefore = threadAllocatedBytes()
        val startNs = System.nanoTime()
        var totalBytes = 0L
        repeat(runs) {
            val bytes = ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(payload), contentLength, maxBytes) { false }
            assertEquals(payload.size, bytes?.size)
            totalBytes += bytes!!.size
        }
        val elapsedNs = System.nanoTime() - startNs
        val allocAfter = threadAllocatedBytes()
        blackhole += totalBytes

        val avgWallMs = (elapsedNs / 1_000_000.0) / runs
        val avgAllocBytes = if (allocBefore >= 0L && allocAfter >= allocBefore) (allocAfter - allocBefore) / runs else -1L
        println(
            String.format(
                Locale.US,
                "BENCH|app|artwork_read_120kb|wallMs=%.3f|allocBytes=%d|source=ArtworkLoader.readBoundedArtwork",
                avgWallMs,
                avgAllocBytes,
            ),
        )
        assertEquals(payload.size.toLong() * runs, totalBytes)
    }

    @Test
    fun testReadBoundedArtworkEdgeCases() {
        val payload = ByteArray(120 * 1024) { (it * 17 + 3).toByte() }
        val maxBytes = 256 * 1024

        // Exact declared length
        val exact = ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(payload), payload.size.toLong(), maxBytes) { false }
        assertArrayEquals(payload, exact)

        // Short stream (EOF before declared contentLength)
        val shortData = payload.copyOf(300)
        val shortRead = ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(shortData), 1024L, maxBytes) { false }
        assertArrayEquals(shortData, shortRead)

        // Stream slightly longer than declared contentLength, still <= maxBytes
        val spillRead = ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(shortData), 100L, maxBytes) { false }
        assertArrayEquals(shortData, spillRead)

        // Unknown length (-1L)
        val unknown = ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(payload), -1L, maxBytes) { false }
        assertArrayEquals(payload, unknown)

        // > maxBytes rejections (declared, unknown, and dishonest small contentLength)
        assertNull(ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(payload), maxBytes + 1L, maxBytes) { false })
        val oversized = ByteArray(maxBytes + 1) { 1 }
        assertNull(ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(oversized), -1L, maxBytes) { false })
        assertNull(ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(oversized), maxBytes.toLong(), maxBytes) { false })

        // Immediate cancellation
        assertNull(ArtworkLoader.readBoundedArtwork(ByteArrayInputStream(payload), payload.size.toLong(), maxBytes) { true })

        // Mid-stream cancellation (known length & unknown length)
        for (len in listOf(4096L, -1L)) {
            var cancelled = false
            var reads = 0
            val chunked = object : InputStream() {
                private var remaining = 4096
                override fun read(): Int = if (remaining-- > 0) 42 else -1
                override fun read(b: ByteArray, off: Int, l: Int): Int {
                    if (remaining <= 0) return -1
                    val n = minOf(l, 512, remaining)
                    remaining -= n
                    if (++reads >= 2) cancelled = true
                    return n
                }
            }
            assertNull(ArtworkLoader.readBoundedArtwork(chunked, len, maxBytes) { cancelled })
        }
    }

    @Test
    fun testDanmakuLayoutMultiPinnedAndTrimParity() {
        val travelMs = 8500
        val viewportWidthPx = 1920
        val gapPx = 16
        val widthPx = 420f
        // Two pinned bullets on lane 0 (only 1 lane total to force dodging both).
        val p1 = ScheduledDanmaku("p1", "第一条", 180_000L, 0, 180_000L + travelMs, 1, widthPx)
        val p2 = ScheduledDanmaku("p2", "第二条", 182_000L, 0, 182_000L + travelMs, 1, widthPx)
        val items = listOf(
            DanmakuItem("h1", "  历史弹幕  ", 10_000L),
            DanmakuItem("h1", "重复ID忽略", 20_000L),
            DanmakuItem("blank", "   ", 15_000L),
            DanmakuItem("p1", "第一条", 180_000L),
            DanmakuItem("p2", "第二条", 182_000L),
            DanmakuItem("collide", "撞车测试", 180_800L),
        )
        val out = DanmakuLayout.assign(
            items = items,
            lanes = 1,
            travelMs = travelMs,
            viewportWidthPx = viewportWidthPx,
            gapPx = gapPx,
            merge = false,
            maxDelayMs = 4000L,
            pinned = listOf(p1, p2),
            measureText = { widthPx },
        )
        val byKey = out.associateBy { it.key }
        assertEquals("历史弹幕", byKey["h1"]?.text)
        assertEquals(10_000L, byKey["h1"]?.startMs)
        assertNull(byKey["blank"])
        assertEquals(0, countPinnedOverlaps(out, listOf(p1, p2), travelMs, viewportWidthPx, gapPx))
        val collided = byKey["collide"]
        assertNotNull(collided)
        assertTrue(collided!!.startMs >= 182_000L + clearanceMs(widthPx, travelMs, viewportWidthPx, gapPx))
    }
}
