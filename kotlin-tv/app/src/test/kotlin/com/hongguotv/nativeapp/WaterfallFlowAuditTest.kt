// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.Series
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit & structural regression suite for zero-jank channel switching & infinite waterfalls:
 * - WaterfallCursor deduplication, near-bottom lookahead trigger, and 20-switch rapid anti-stale guard
 * - ArtworkLoader nearest-64px bucketing collapsing 238/256/258/272px onto one 256px bucket
 * - Structural enforcement: detached catalogShell (never View.GONE), 0 chips.removeAllViews(),
 *   0 pagination bars ("上一页"/"下一页"), TvGridLayoutManager 4-edge clamping, itemAnimator = null,
 *   setHasStableIds(true), RAM artwork retention (clearMemory = false), and RecyclerView 1.3.0 pin.
 */
class WaterfallFlowAuditTest {
    private fun appDir(): File {
        val candidates = listOf(File("."), File("app"), File("kotlin-tv/app"))
        return candidates.firstOrNull {
            File(it, "build.gradle.kts").isFile &&
                File(it, "src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt").isFile
        } ?: error("Could not locate kotlin-tv/app from ${File(".").absolutePath}")
    }

    private fun readSource(name: String): String =
        File(appDir(), "src/main/kotlin/com/hongguotv/nativeapp/$name").readText()

    @Test
    fun waterfallCursorDedupNearBottomAndRapid20SwitchAntiStaleStress() {
        val cursor = WaterfallCursor()
        val seen = LinkedHashSet<String>()
        val page1 = (1..24).map { Series("id-$it", "Drama $it") }
        val page2Overlap = (20..48).map { Series("id-$it", "Drama $it") }

        val added1 = WaterfallCursor.appendUnique(seen, page1)
        assertEquals(24, added1.size)
        val added2 = WaterfallCursor.appendUnique(seen, page2Overlap)
        assertEquals(24, added2.size)
        assertEquals("id-25", added2.first().id)
        assertEquals("id-48", added2.last().id)
        assertTrue("Duplicate batch must append 0 items", WaterfallCursor.appendUnique(seen, page2Overlap).isEmpty())

        val merged = WaterfallCursor.mergeUnique(page1.take(3), page1.take(6))
        assertEquals(6, merged.size)
        assertEquals(listOf("id-1", "id-2", "id-3", "id-4", "id-5", "id-6"), merged.map { it.id })

        // 48 items in 5-column grid => 10 rows (0..9). Lookahead = 3 triggers on rows 7..9 (indices >= 35).
        assertFalse(WaterfallCursor.shouldLoadMore(focusedIndex = 0, itemCount = 48, columns = 5, hasMore = true, loadingMore = false))
        assertFalse(WaterfallCursor.shouldLoadMore(focusedIndex = 34, itemCount = 48, columns = 5, hasMore = true, loadingMore = false))
        assertTrue(WaterfallCursor.shouldLoadMore(focusedIndex = 35, itemCount = 48, columns = 5, hasMore = true, loadingMore = false))
        assertTrue(WaterfallCursor.shouldLoadMore(focusedIndex = 47, itemCount = 48, columns = 5, hasMore = true, loadingMore = false))
        assertFalse(WaterfallCursor.shouldLoadMore(focusedIndex = 47, itemCount = 48, columns = 5, hasMore = false, loadingMore = false))
        assertFalse(WaterfallCursor.shouldLoadMore(focusedIndex = 47, itemCount = 48, columns = 5, hasMore = true, loadingMore = true))

        // Rapid 20-channel switch stress: only the final sequence token stays valid.
        val issued = (1..20).map { cursor.nextRequest() }
        for (i in 0 until 19) {
            assertFalse("Stale request #${i + 1} must be rejected", cursor.isCurrent(issued[i]))
        }
        assertTrue("Latest request #20 must remain current", cursor.isCurrent(issued.last()))
    }

    @Test
    fun artworkLoaderNearest64pxBucketCollapsesCrossGridSizes() {
        assertEquals(256, ArtworkLoader.bucketPx(238))
        assertEquals(256, ArtworkLoader.bucketPx(256))
        assertEquals(256, ArtworkLoader.bucketPx(258))
        assertEquals(256, ArtworkLoader.bucketPx(272))
        assertEquals(64, ArtworkLoader.bucketPx(1))
        assertEquals(64, ArtworkLoader.bucketPx(31))
        assertEquals(1024, ArtworkLoader.bucketPx(1024))
        assertEquals(1024, ArtworkLoader.bucketPx(2048))

        val artworkSrc = readSource("ArtworkLoader.kt")
        assertTrue(
            "ArtworkLoader must check RAM cache before clearing ImageView drawable on load()",
            artworkSrc.indexOf("getCachedAnySize(url)") in 0 until artworkSrc.indexOf("url != prevUrl || view.drawable != null -> view.setImageDrawable(null)"),
        )
        assertTrue(
            "ArtworkLoader must use O(1) lastKeyByUrl LruCache and adaptive 6/12..24 MiB RAM cache",
            artworkSrc.contains("private val lastKeyByUrl = LruCache<String, Key>(512)") &&
                artworkSrc.contains("coerceIn(12L * 1024 * 1024, 24L * 1024 * 1024)"),
        )
    }

    @Test
    fun posterWaterfallAndHomeScreenEliminateViewInflationAndDpadEscapes() {
        val gradle = File(appDir(), "build.gradle.kts").readText()
        val waterfallSrc = readSource("PosterWaterfallView.kt")
        val homeSrc = readSource("HomeScreen.kt")
        val mainSrc = readSource("MainActivity.kt")

        assertTrue(
            "app/build.gradle.kts must pin androidx.recyclerview:recyclerview:1.3.0 (cached offline via media3-ui)",
            gradle.contains("""implementation("androidx.recyclerview:recyclerview:1.3.0")"""),
        )
        assertTrue(
            "PosterWaterfallView must disable item animations, enable stable IDs & fixed size, and clamp all 4 TV D-pad edges",
            waterfallSrc.contains("itemAnimator = null") &&
                waterfallSrc.contains("setHasFixedSize(true)") &&
                waterfallSrc.contains("setHasStableIds(true)") &&
                waterfallSrc.contains("override fun calculateExtraLayoutSpace(") &&
                waterfallSrc.contains("override fun onInterceptFocusSearch(") &&
                waterfallSrc.contains("View.FOCUS_LEFT") &&
                waterfallSrc.contains("View.FOCUS_RIGHT") &&
                waterfallSrc.contains("View.FOCUS_UP") &&
                waterfallSrc.contains("View.FOCUS_DOWN") &&
                waterfallSrc.contains("notifyItemRangeInserted("),
        )
        assertFalse(
            "SeriesPreview must pre-allocate fixed chips and NEVER call chips.removeAllViews()",
            homeSrc.contains("chips.removeAllViews()"),
        )
        assertFalse(
            "HomeScreen must use PosterWaterfallView with zero contents.removeAllViews() or ViewPropertyAnimator churn",
            homeSrc.contains("contents.removeAllViews()") || homeSrc.contains("view.animate()"),
        )
        assertTrue(
            "SeriesPreview must debounce cold hero thumb loads by 80ms with 0ms RAM-cache bypass",
            homeSrc.contains("getCachedThumb?.invoke(url)") && homeSrc.contains("postDelayed(thumbLoadRunnable, 80L)"),
        )
        assertTrue(
            "HomeScreen must skip rail rebuild when rail signature is unchanged",
            homeSrc.contains("if (nextRailSig != lastRailSig)"),
        )
        assertFalse(
            "MainActivity must have ZERO pagination bars (上一页 / 下一页)",
            mainSrc.contains("\"上一页\"") || mainSrc.contains("\"下一页\""),
        )
        assertFalse(
            "CRITICAL: catalogShell must be detached via removeView, NEVER hidden via catalogShell?.visibility = View.GONE",
            Regex("""catalogShell\??\.visibility\s*=\s*(?:View\.)?GONE""").containsMatchIn(mainSrc),
        )
        assertTrue(
            "MainActivity must detach catalogShell via removeView, delete redundant page caches, use Core FeedCache + detailWithSeasons + prewarmCatalogFeeds, and close repository in onDestroy",
            mainSrc.contains("removeView(shell)") &&
                !mainSrc.contains("categoryPageCache") &&
                !mainSrc.contains("rankPageCache") &&
                mainSrc.contains("repository.peekFeed(") &&
                mainSrc.contains("repository.loadWaterfallInitial(") &&
                mainSrc.contains("repository.loadWaterfallMore(") &&
                mainSrc.contains("repository.prewarmCatalogFeeds(") &&
                mainSrc.contains("repository.detailWithSeasons(") &&
                mainSrc.contains("repository.close()"),
        )
        assertTrue(
            "MainActivity onStop must retain RAM artwork cache (clearMemory = false)",
            mainSrc.contains("artwork.cancelPage(clearMemory=false)"),
        )
        assertTrue(
            "MainActivity must guard cold category/ranking feeds via renderedCategoryKey/renderedRankingKey, cancelMoreWork(), and homeHydrateScope === scope",
            mainSrc.contains("renderedCategoryKey") &&
                mainSrc.contains("renderedRankingKey") &&
                mainSrc.contains("private fun cancelMoreWork(") &&
                mainSrc.contains("activeMoreCursor?.loadingMore=false") &&
                mainSrc.contains("homeHydrateScope!==scope") &&
                mainSrc.contains("returningToCatalog=screen!=\"catalog\" || restoring || wasRestoreStopped"),
        )
        assertTrue(
            "SeriesPreview must rebind cleared hero thumb (iv.drawable == null) and HomeScreen.render must clear stale positions",
            homeSrc.contains("url.isNotBlank() && iv.drawable == null") &&
                homeSrc.contains("positions.clear()"),
        )
        assertTrue(
            "PosterWaterfallView must defer post-notifyDataSetChanged focus onto recyclerView.post",
            waterfallSrc.contains("pendingLayoutAfterSubmit") &&
                waterfallSrc.contains("deferForLayout = true") &&
                waterfallSrc.contains("!recyclerView.isLayoutRequested"),
        )
        assertTrue(
            "PosterWaterfallView.CardHolder must NOT be an inner class (prevents cross-tab sharedCardPool closure poisoning) and must unbind/clear in onViewRecycled",
            !waterfallSrc.contains("private inner class CardHolder") &&
                waterfallSrc.contains("private class CardHolder(") &&
                waterfallSrc.contains("var boundOwner: PosterWaterfallView? = null") &&
                waterfallSrc.contains("override fun onViewRecycled(holder: CardHolder)"),
        )
        assertTrue(
            "SeriesPreview must unbind/clear ArtworkLoader on cache hit, blank URL, and 80ms cold-debounce miss to prevent wrong hero poster on card switch",
            homeSrc.contains("onClearCover?.invoke(iv, false)") &&
                homeSrc.contains("onClearCover?.invoke(iv, true)") &&
                homeSrc.contains("url == lastThumbUrl && isAttachedToWindow"),
        )
        val artworkSrc = readSource("ArtworkLoader.kt")
        assertTrue(
            "ArtworkLoader must expose unbind/clear, detachJob on window detach, and repaint cleared views",
            artworkSrc.contains("fun unbind(view: ImageView)") &&
                artworkSrc.contains("fun clear(view: ImageView)") &&
                artworkSrc.contains("override fun onViewDetachedFromWindow(v: View) { detachJob(binding) }") &&
                artworkSrc.contains("(binding.applied == key && view.drawable != null)"),
        )
        assertTrue(
            "PosterWaterfallView must recover cleared mCachedViews covers in onViewAttachedToWindow (BUG-A1) and SeriesPreview in onAttachedToWindow (BUG-A2)",
            waterfallSrc.contains("override fun onViewAttachedToWindow(holder: CardHolder)") &&
                waterfallSrc.contains("holder.boundOwner === this@PosterWaterfallView && holder.image.drawable == null") &&
                homeSrc.contains("override fun onAttachedToWindow()"),
        )
        assertTrue(
            "MainActivity must preserve Search waterfall on tab switch (BUG-B1), refresh summary/state on SearchSessionExpiredException (BUG-B2), guard homeFromCache on hot append (BUG-B3), cancel hydration before cache hit, defer catalog refresh behind open TvTools modal (BUG-REG-2), and preview focused collection item",
            mainSrc.contains("NavTab.SEARCH -> query.isNotBlank() && catalog.isEmpty()") &&
                mainSrc.contains("searchSummaryText()+\" · 会话已过期，请重新搜索\"") &&
                mainSrc.contains("if(homeFromCache) return") &&
                mainSrc.indexOf("homeHydrateScope?.cancelAsync(io)") in 0 until mainSrc.indexOf("val slug=DiscoveryShelves.categorySlugFor(shelfKey)") &&
                mainSrc.contains("pendingCatalogRefreshAfterModal=true") &&
                mainSrc.contains("val previewItem=wf.getItemByKey(catalogFocus)?.series ?: catalog.firstOrNull { it.id==catalogFocus }"),
        )
        assertTrue(
            "ArtworkLoader must offload cancelPage call cancellation off UI thread and call prepareToDraw() on worker thread; HomeScreen must skip unchanged active-channel submits",
            artworkSrc.contains("hongguotv-artwork-cancel") &&
                artworkSrc.contains("prepareToDraw()") &&
                homeSrc.contains("lastActiveChannelSig"),
        )
        val danmakuSrc = readSource("TvDanmaku.kt")
        val accountSrc = readSource("OfficialAccountManager.kt")
        val libSrc = readSource("Library.kt")
        val styleSrc = readSource("TvStyle.kt")
        val toolsSrc = readSource("TvTools.kt")
        val manifestSrc = File(appDir(), "src/main/AndroidManifest.xml").readText()
        assertTrue(
            "Zero-relayout TV focus: FixedSizeImageView, Canvas ChipRowView, no clipToOutline on grid/thumb, no focus setTypeface toggles, and no-op applyFocusElevation",
            homeSrc.contains("internal class FixedSizeImageView(") &&
                homeSrc.contains("internal class ChipRowView(") &&
                homeSrc.contains("val fixedHeightPx: Int") &&
                !homeSrc.contains("clipToOutline = true") &&
                !homeSrc.contains("TvStyle.applyFocusElevation(this, f); paintChannels()") &&
                !homeSrc.contains("v.setTypeface(null,") &&
                waterfallSrc.contains("FixedSizeImageView(ctx, fixedBounds = true)") &&
                !waterfallSrc.contains("clipToOutline = true") &&
                waterfallSrc.contains("if (holder.image.drawable == null)") &&
                waterfallSrc.contains("setItemViewCacheSize(4)") &&
                !toolsSrc.contains("btn.setTypeface(null,") &&
                !styleSrc.contains("view.elevation = if (focused)"),
        )
        assertTrue(
            "Lock-free selectionStatus, O(1) Library.favorite, RGB_565 opaque covers, largeHeap, background thread priorities, and DanmakuSurfaceView GONE + lazy renderThread + Choreographer idle sleep",
            accountSrc.contains("@Volatile private var favoriteFoldersSnapshot") &&
                accountSrc.contains("@Volatile var deferPeriodicSync") &&
                libSrc.contains("private var accountFavoriteIds: HashSet<String>? = null") &&
                !mainSrc.contains("if(account.status().signedIn) account.favoriteFolder") &&
                artworkSrc.contains("""bounds.outMimeType != "image/png""") &&
                artworkSrc.contains("Bitmap.Config.RGB_565") &&
                manifestSrc.contains("""android:largeHeap="true"""") &&
                styleSrc.contains("Process.THREAD_PRIORITY_BACKGROUND") &&
                danmakuSrc.contains("visibility = if (enabled) View.VISIBLE else View.GONE") &&
                danmakuSrc.contains("ensureRenderHandler()") &&
                danmakuSrc.contains("scheduleWakeForNextBullet()") &&
                danmakuSrc.contains("private var sleepWallMs = 0L") &&
                danmakuSrc.contains("scheduled[nextSpawnIndex].endMs <= pos + 80L") &&
                !danmakuSrc.contains("DanmakuLayout.firstStartingAfter(scheduled, pos.toLong() - 40L)") &&
                waterfallSrc.contains("submitGen == gen"),
        )
    }
}
