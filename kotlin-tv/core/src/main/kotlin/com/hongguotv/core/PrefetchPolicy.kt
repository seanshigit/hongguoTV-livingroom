// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

object PrefetchPolicy {
    /** Wall-clock time to the end matters: long episodes must not outlive the slot TTL. */
    fun nearEnd(position: Long, duration: Long, speed: Float): Boolean {
        if (duration <= 0 || position < 0 || position >= duration || !speed.isFinite() || speed <= 0) return false
        return (duration - position) / speed <= 30_000f
    }

    /**
     * Enables speculative next-episode warm-up once current playback has stabilized past initial startup
     * and either holds >= 10s of forward buffer, is buffered to the file tail, or is near the end.
     */
    fun readyForEarlyPrefetch(
        positionMs: Long,
        durationMs: Long,
        bufferedMs: Long,
        elapsedSinceReadyMs: Long,
        speed: Float,
    ): Boolean {
        if (elapsedSinceReadyMs < 2_500L || positionMs < 0L) return false
        val bufferHealthy = bufferedMs >= 0L && (
            bufferedMs - positionMs >= 10_000L ||
                (durationMs > 0L && bufferedMs >= durationMs - 1_500L)
            )
        return bufferHealthy || nearEnd(positionMs, durationMs, speed)
    }
}
