// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct JUnit regression tests reproducing the counterexample traces uncovered by
 * Leslie Lamport's TLA+ / TLC2 model checker across the implicit state machines.
 */
class StateMachineRegressionTest {

    @Test
    fun `TLC CloudAccountSync - remove followed by setWatched survives encode decode reboot`() {
        val state = CloudHistoryState("123456")
        val item = BackupProgress(Series("9001", "测试短剧"), "900101", 0, 15_000, 60_000, false, 100L)
        state.mergeRemote(listOf(item))

        // Counterexample trace: RemoveHistory("9001") -> SetWatched("9001", true) -> SimulateRebootDecode
        state.remove("9001")
        state.setWatched("9001", true)

        val encoded = state.encode()
        val restored = CloudHistoryState.decode("123456", encoded)
        assertEquals(setOf("9001"), restored.watched())
    }

    @Test
    fun `TLC SearchPaginationSession - mid-flight cancellation is transactional and never skips upstream page`() {
        val cancelOnSupplement = RequestScope()
        var sourceCalls = 0
        var shouldCancelSupplement = true

        val catalog = SearchCatalog(
            load = { _, page, _ ->
                sourceCalls++
                CatalogPage((1..24).map { Series("${page}_$it", "战神第${it}部") }, hasMore = true)
            },
            supplement = { _, _, _ ->
                if (shouldCancelSupplement) {
                    cancelOnSupplement.cancel()
                    RequestScope.ensureActive()
                }
                CatalogPage(emptyList(), hasMore = false)
            },
        )

        // Step 1: Page 1 cancelled mid-flight after load(page=1) already returned 24 items
        assertThrows(IOException::class.java) {
            cancelOnSupplement.run { catalog.page("战神", 1, ContentType.SHORT) }
        }
        assertEquals(1, sourceCalls)

        // Step 2: Retry Page 1 cleanly in a fresh scope — must NOT have skipped page 1 or poisoned seen set!
        shouldCancelSupplement = false
        val firstPage = RequestScope().run { catalog.page("战神", 1, ContentType.SHORT) }
        assertEquals(24, firstPage.items.size)
        assertTrue(firstPage.items.first().id.startsWith("1_"))

        // Step 3: Out-of-order page gap (> pages.size + 1) throws SearchSessionExpiredException, never IllegalArgumentException
        assertThrows(SearchSessionExpiredException::class.java) {
            catalog.page("战神", 3, ContentType.SHORT)
        }
    }

    @Test
    fun `TLC PersistenceWriteQueue - post-close submit is safe and fresh submit recovers after exhausted retries`() {
        val attempts = AtomicInteger(0)
        val recoveredLatch = CountDownLatch(1)
        val committed = mutableListOf<Map<String, Int>>()

        val queue = LatestWriteQueue<String, Int>(
            name = "tlc-write-queue-test",
            delayMillis = 20,
            write = { batch ->
                val n = attempts.incrementAndGet()
                // Fail first 4 attempts (exhausting initial 1 + 3 retry budget), then succeed
                if (n <= 4) {
                    false
                } else {
                    committed += batch
                    recoveredLatch.countDown()
                    true
                }
            },
        )

        queue.submit(mapOf("progress" to 10))
        // Wait briefly for retries to exhaust (20ms + retries); shorten check via flush + fresh submit
        queue.flush()
        Thread.sleep(60)
        // Force 3 failed flushes so retries > 2
        repeat(3) {
            queue.flush()
            Thread.sleep(40)
        }

        // Fresh user mutation resets retry budget and drains cleanly
        queue.submit(mapOf("progress" to 99))
        queue.flush()
        assertTrue(recoveredLatch.await(5, TimeUnit.SECONDS))
        assertEquals(99, committed.last()["progress"])

        queue.close()
        assertTrue(queue.awaitClosed(5, TimeUnit.SECONDS))

        // Post-close submit must be total (no IllegalStateException crash)
        queue.submit(mapOf("progress" to 100))
    }

    @Test
    fun `TLC FavoriteCollectionMonitor - multi-season tracked total never collapses to single season`() {
        val s1 = Series("101", "修仙传第一季")
        val s2 = Series("102", "修仙传第二季")
        val s3 = Series("103", "修仙传第三季")
        val collection = SeasonCollection(
            stem = "修仙传",
            title = "修仙传",
            seasons = listOf(
                RelatedWork(s1, "第一季", upcoming = false, seasonIndex = 1, episodeCount = 20),
                RelatedWork(s2, "第二季", upcoming = false, seasonIndex = 2, episodeCount = 30),
                RelatedWork(s3, "第三季", upcoming = false, seasonIndex = 3, episodeCount = 25),
            ),
        )

        // Collection known -> 20 + 30 + 25 = 75 episodes
        assertEquals(75, trackedCollectionEpisodes("101", singleSeasonCount = 20, collection = collection))

        // Transient related() failure (collection == null) with existingTrackedTotal = 75 -> preserves 75!
        val afterTransientTimeout = trackedCollectionEpisodes(
            seriesId = "101",
            singleSeasonCount = 20,
            collection = null,
            existingTrackedTotal = 75,
        )
        assertEquals(75, afterTransientTimeout)

        val baseline = FavoriteUpdate.first(75, now = 100L)
        val afterOpenDetail = baseline.observe(afterTransientTimeout, now = 200L, acknowledge = true)
        assertEquals(75, afterOpenDetail.total)
        assertEquals(0, afterOpenDetail.added)
        assertFalse(afterOpenDetail.total < 75)
    }
}
