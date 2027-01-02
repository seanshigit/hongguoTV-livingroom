// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import com.hongguotv.core.Series
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Real Robolectric 1920x1080 (xhdpi 960x540 dp) runtime verification of the C+A high-density TV refactor:
 * - Proves 3x4 = 12 complete visible bricks at 1.0x (up from 5) and 3x3 = 9 complete bricks at 1.4x
 * - Proves 28dp bottom Whisper Strip (down from 90dp spotlight chrome)
 * - Proves 0-relayout overlay drawer open/close on Col 0 Left / Drawer Right with focus restoration
 * - Proves top-bar Left damping prevents accidental drawer opening while scrubbing filters
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class SpineBrickLayoutTest {

    private fun sampleShelves(): List<HomeScreen.Shelf> {
        val entries = (1..24).map { i ->
            HomeScreen.Entry(
                series = Series(
                    id = "s-$i",
                    title = if (i % 3 == 0) "屠户后妈嫁到，坏人退退退！" else "剧集标题测试第${i}部",
                    cover = "",
                    description = "",
                    badge = if (i % 4 == 0) "全80集" else "更新至${40 + i}集",
                    tags = "都市爱情 · 闪婚 · 逆袭",
                ),
                label = when (i) {
                    1 -> "看到第18集"
                    3 -> "新增3集"
                    else -> "全80集"
                },
                resume = i == 1 || i == 3,
                progress = if (i == 1) 22 else if (i == 3) 48 else null,
            )
        }
        return listOf(
            HomeScreen.Shelf("hot", "热门发现", entries),
            HomeScreen.Shelf("urban", "都市爱情", entries.take(16)),
        )
    }

    private fun layoutAt1080p(view: View) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        view.measure(wSpec, hSpec)
        view.layout(0, 0, 1920, 1080)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        view.measure(wSpec, hSpec)
        view.layout(0, 0, 1920, 1080)
    }

    @Test
    fun home1080pRenders12CompleteBricksAndZeroRelayoutSpineDrawer() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val tabs = listOf("首页", "分类", "排行榜", "收藏", "最近观看", "搜索", "设置")
        lateinit var shell: TvSpineShell
        var toggled = 0
        shell = TvSpineShell(
            context = activity,
            tabLabels = tabs,
            onSelectTab = {},
            onToggleContentType = { toggled++ },
        )
        val preview = SeriesPreview(activity, compact = true, metadata = false, whisper = true)
        val home = HomeScreen(
            context = activity,
            top = shell.navButtons[0],
            preview = preview,
            loadCover = { _, _, _, _, _ -> },
            selected = { s, st -> preview.show(s, st) },
            open = { _, _ -> },
            actions = { _, _ -> },
            remember = {},
            connectTop = {},
            onOpenSpine = { from ->
                shell.openDrawer(0, from)
                shell.navButtons[0]
            },
            onToggleContentType = { toggled++ },
        )
        shell.contentHost.addView(home, FrameLayout.LayoutParams(-1, -1))
        activity.setContentView(shell)
        home.render(sampleShelves(), focus = "", requestFocus = true, more = null)
        layoutAt1080p(shell)

        // 1. Verify whisper strip is slim (<= 32dp -> <= 64px at xhdpi)
        assertTrue("Whisper strip must be <= 64px (32dp), got ${preview.height}", preview.height in 48..64)

        // 2. Verify 3x4 = 12 complete horizontal bricks fit inside the waterfall viewport at 1920x1080
        val waterfall = (0 until home.childCount).map { home.getChildAt(it) }.filterIsInstance<PosterWaterfallView>().first()
        val rv = waterfall.recyclerView
        var completeVisibleBricks = 0
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            if (child.top >= 0 && child.bottom <= rv.height) completeVisibleBricks++
        }
        assertEquals("Home 1.0x must render 3 columns", 3, waterfall.columnCount())
        assertTrue("Home 1.0x must display >= 12 complete bricks (got $completeVisibleBricks, rvH=${rv.height}, brickH=${waterfall.brickHeightPx})", completeVisibleBricks >= 12)
        assertTrue("Cover height must stay >= 80dp (160px), got ${waterfall.posterHeightPx}", waterfall.posterHeightPx >= 160)

        // 3. Verify opening spine drawer overlays with 0px shift on contentHost
        val hostLeftBefore = shell.contentHost.left
        val hostWidthBefore = shell.contentHost.width
        assertFalse(shell.isDrawerOpen())
        val firstBrick = rv.getChildAt(0)!!
        assertTrue(firstBrick.requestFocus())
        val opened = shell.openDrawer(0, firstBrick)
        assertTrue("Drawer must open cleanly", opened && shell.isDrawerOpen())
        layoutAt1080p(shell)
        assertEquals("contentHost left must not shift on drawer open", hostLeftBefore, shell.contentHost.left)
        assertEquals("contentHost width must not shift on drawer open", hostWidthBefore, shell.contentHost.width)

        // 4. Verify DPAD_RIGHT on drawer item closes drawer and restores focus to originating brick
        val nav0 = shell.navButtons[0]
        assertTrue(nav0.hasFocus())
        nav0.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse("DPAD_RIGHT must dismiss drawer", shell.isDrawerOpen())
        assertTrue("Focus must return to originating brick", firstBrick.hasFocus())

        // 5. Verify top-bar leftmost mode button absorbs DPAD_LEFT (anti-accidental drawer open)
        val modeBtn = home.findViewWithTag<View>("home:mode")
        assertTrue(modeBtn.requestFocus())
        modeBtn.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        assertFalse("DPAD_LEFT on top bar must NOT accidentally open spine drawer", shell.isDrawerOpen())
    }

    @Test
    fun home14xFontScaleGracefullyDegradesTo9CompleteBricks() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val cfg = Configuration(activity.resources.configuration).apply { fontScale = 1.4f }
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(cfg, activity.resources.displayMetrics)

        val preview = SeriesPreview(activity, compact = true, metadata = false, whisper = true)
        val shell = TvSpineShell(activity, listOf("首页", "分类", "排行榜", "收藏", "最近观看", "搜索", "设置"), {}, {})
        val home = HomeScreen(
            context = activity,
            top = shell.navButtons[0],
            preview = preview,
            loadCover = { _, _, _, _, _ -> },
            selected = { s, st -> preview.show(s, st) },
            open = { _, _ -> },
            actions = { _, _ -> },
            remember = {},
            connectTop = {},
        )
        shell.contentHost.addView(home, FrameLayout.LayoutParams(-1, -1))
        activity.setContentView(shell)
        home.render(sampleShelves(), focus = "", requestFocus = true, more = null)
        layoutAt1080p(shell)

        val waterfall = (0 until home.childCount).map { home.getChildAt(it) }.filterIsInstance<PosterWaterfallView>().first()
        val rv = waterfall.recyclerView
        var completeVisibleBricks = 0
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            if (child.top >= 0 && child.bottom <= rv.height) completeVisibleBricks++
        }
        assertTrue("Home 1.4x must display >= 9 complete bricks (got $completeVisibleBricks, rvH=${rv.height}, brickH=${waterfall.brickHeightPx})", completeVisibleBricks >= 9)
        assertTrue("1.4x cover height must stay >= 80dp (160px), got ${waterfall.posterHeightPx}", waterfall.posterHeightPx >= 160)
    }
}
