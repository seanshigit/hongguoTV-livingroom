package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class DiscoveryChannelsTest {
    @Test fun hotTitlesAndOverlappingTagsRemainInEveryMatchingChannel() {
        val shared=Series("1","穿越修仙",tags="修仙 · 穿越")
        val urban=Series("2","重生",tags="都市 · 重生")
        val unknown=Series("3","未分类")
        val channels=DiscoveryShelves.channels(listOf(shared,urban,unknown,shared))
        assertEquals(listOf("1","2","3"),channels.first { it.key=="hot" }.items.map { it.id })
        assertEquals(listOf("1"),channels.first { it.key=="fantasy" }.items.map { it.id })
        assertEquals(listOf("1"),channels.first { it.key=="costume" }.items.map { it.id })
        assertEquals(listOf("2"),channels.first { it.key=="urban" }.items.map { it.id })
        assertFalse(channels.any { it.key=="romance" || it.key=="suspense" })
    }
    @Test fun allLoadedTitlesRemainAvailableWithoutShelfTruncation() {
        val items=(1..72).map { Series("$it","故事 $it",tags="爱情") }
        val channels=DiscoveryShelves.channels(items)
        assertEquals(72,channels.first { it.key=="hot" }.items.size)
        assertEquals(72,channels.first { it.key=="romance" }.items.size)
        assertTrue(DiscoveryShelves.channels(emptyList()).isEmpty())
    }

    @Test fun everyOfficialTopicMapsToValidCategorySlugAcrossAllThreeLibraries() {
        val topics = listOf(
            "fantasy" to "fantasy",
            "costume" to "costume",
            "urban" to "urban",
            "romance" to "romance",
            "suspense" to "suspense",
            "period" to "period",
            "family" to "family",
            "comedy" to "comedy",
            "scifi" to "sci-fi",
            "action" to "action",
            "horror" to "horror",
        )
        for ((topicKey, expectedSlug) in topics) {
            val mapped = DiscoveryShelves.categorySlugFor(topicKey)
            assertEquals("Topic $topicKey mapping mismatch", expectedSlug, mapped)
            for (lib in CategoryLibrary.entries) {
                val slugs = CatalogTaxonomy.defaultCategories(lib).map { it.slug }.toSet()
                assertTrue(
                    "Mapped slug '$mapped' for topic '$topicKey' missing from $lib default categories",
                    mapped in slugs,
                )
            }
        }
        assertNull(DiscoveryShelves.categorySlugFor("hot"))
        assertNull(DiscoveryShelves.categorySlugFor("explore"))
        assertNull(DiscoveryShelves.categorySlugFor(""))
        assertNull(DiscoveryShelves.categorySlugFor("nonexistent"))
    }

    @Test fun channelsMemoizationReturnsIdenticalResultFastAndDetectsMutation() {
        val mutable = (1..72).map { i ->
            Series("$i", "作品 $i", tags = if (i % 2 == 0) "玄幻 · 修仙" else "都市 · 逆袭")
        }.toMutableList()
        val first = DiscoveryShelves.channels(mutable)
        val second = DiscoveryShelves.channels(mutable)
        assertSame("Repeat call on identical list must hit memoized result", first, second)

        // Mutate a middle item in place: memoization MUST NOT return stale shelves.
        mutable[35] = Series("36", "作品 36", tags = "惊悚 · 恐怖")
        val afterMutation = DiscoveryShelves.channels(mutable)
        assertNotSame(first, afterMutation)
        assertEquals(listOf("36"), afterMutation.first { it.key == "horror" }.items.map { it.id })

        // Warmup + measure repeat memoized lookup speed (< 1 us target).
        val stable = mutable.toList()
        val expected = DiscoveryShelves.channels(stable)
        repeat(1_000) { assertSame(expected, DiscoveryShelves.channels(stable)) }
        val runs = 20_000
        val t0 = System.nanoTime()
        var sink = 0
        repeat(runs) {
            sink += DiscoveryShelves.channels(stable).size
        }
        val elapsedNanos = System.nanoTime() - t0
        val avgMicros = (elapsedNanos.toDouble() / runs) / 1_000.0
        println("BENCH|core|discovery_channels_memoized|avgUs=${String.format(java.util.Locale.US, "%.4f", avgMicros)}|runs=$runs|sink=$sink")
        assertTrue("Expected memoized channels() < 5 us/call on CI/JVM, got ${avgMicros}us", avgMicros < 5.0)
    }
}
