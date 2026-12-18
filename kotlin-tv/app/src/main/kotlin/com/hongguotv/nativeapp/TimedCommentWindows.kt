// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.json.JSONObject

internal data class CommentWindowRange(
    val startMs: Long,
    val nextMs: Long,
    val nextCursor: String = "",
)

/** 按服务端实际覆盖区间补齐缺口，提前 25 秒预取下一窗口，避免分段交界处断流。 */
internal object TimedCommentWindows {
    fun next(pages: List<JSONObject>, position: Long, duration: Long): Long? =
        nextFromRanges(
            pages.map { CommentWindowRange(it.getLong("startMS"), it.getLong("nextMS"), it.optString("nextCursor")) },
            position,
            duration,
        )

    fun nextFromRanges(ranges: Collection<CommentWindowRange>, position: Long, duration: Long): Long? {
        var cursor = ((position - 12000).coerceAtLeast(0) / 30000) * 30000
        val until = minOf(duration, position + 25000)
        while (cursor < until) {
            var coveredUntil = Long.MIN_VALUE
            for (r in ranges) {
                if (r.startMs <= cursor && r.nextMs > cursor && r.nextMs > coveredUntil) {
                    coveredUntil = r.nextMs
                }
            }
            if (coveredUntil == Long.MIN_VALUE) return cursor
            cursor = coveredUntil
        }
        return null
    }
}
