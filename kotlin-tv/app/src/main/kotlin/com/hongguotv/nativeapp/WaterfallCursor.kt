// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.Series

/**
 * Pure-Kotlin per-feed UI cursor and deduplication helper for pagination-free infinite waterfalls.
 * Keeps UI selection/scroll/request-generation separate from `:core`'s single `FeedCache`.
 */
class WaterfallCursor(
    var focusKey: String = "",
    var scrollPos: Int = 0,
    var loadingMore: Boolean = false,
    var requestSeq: Long = 0L,
) {
    fun nextRequest(): Long {
        requestSeq++
        loadingMore = false
        return requestSeq
    }

    fun isCurrent(seq: Long): Boolean = seq == requestSeq

    companion object {
        /** Triggers in-place waterfall append once focus enters the final [lookaheadRows] rows. */
        fun shouldLoadMore(
            focusedIndex: Int,
            itemCount: Int,
            columns: Int,
            hasMore: Boolean,
            loadingMore: Boolean,
            lookaheadRows: Int = 3,
        ): Boolean {
            if (!hasMore || loadingMore || itemCount <= 0 || columns <= 0 || focusedIndex < 0) return false
            val totalRows = (itemCount + columns - 1) / columns
            val focusedRow = focusedIndex / columns
            return focusedRow >= (totalRows - lookaheadRows).coerceAtLeast(0)
        }

        /** Appends only items whose [Series.id] is not yet in [existingIds], returning the newly added slice. */
        fun appendUnique(existingIds: MutableSet<String>, incoming: List<Series>): List<Series> {
            if (incoming.isEmpty()) return emptyList()
            val added = ArrayList<Series>(incoming.size)
            for (item in incoming) {
                if (existingIds.add(item.id)) added += item
            }
            return added
        }

        /** Merges [base] followed by unique items from [extra] while preserving order. */
        fun mergeUnique(base: List<Series>, extra: List<Series>): List<Series> {
            val seen = LinkedHashSet<String>(base.size + extra.size)
            val out = ArrayList<Series>(base.size + extra.size)
            for (item in base) if (seen.add(item.id)) out += item
            for (item in extra) if (seen.add(item.id)) out += item
            return out
        }
    }
}
