// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM structural & state-machine audit for zero-pause episode/season switching:
 * - Media3 1.11.2 2-stage live playlist promotion (no premature preloadManager.remove before createPeriod)
 * - FIFO playbackLooper barrier for retiring removed playlist RemoteVideos (zero async loader IOException)
 * - Playlist policy trimming (removeMediaItems + park warmed RemoteVideo, never pauseAtEndOfMediaItems)
 * - Cross-season atomic detail promotion with immediate 0 until cur prune & bidirectional [cur-1, cur, cur+1] window
 * - REASON_AUTO / REASON_SEEK transition guard (ignoring REASON_PLAYLIST_CHANGED) & captured outgoing progress save
 * - TvDanmaku identity-reset ordering before pushPlayerSample on gapless transitions
 */
class GaplessSwitchingAuditTest {
    private fun appMainDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
            File("kotlin-tv/app/src/main"),
        )
        return candidates.firstOrNull { File(it, "kotlin/com/hongguotv/nativeapp/MainActivity.kt").isFile }
            ?: error("Could not locate app/src/main from ${File(".").absolutePath}")
    }

    private fun readSource(name: String): String =
        File(appMainDir(), "kotlin/com/hongguotv/nativeapp/$name").readText()

    private fun extractBraceBlock(source: String, startIndex: Int): String {
        val open = source.indexOf('{', startIndex)
        if (open < 0) return ""
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
            i++
        }
        return source.substring(open)
    }

    private fun extractFunctionBody(source: String, signaturePrefix: String): String {
        val idx = source.indexOf(signaturePrefix)
        assertTrue("Expected declaration '$signaturePrefix' in source", idx >= 0)
        val openParen = source.indexOf('(', idx)
        if (openParen < 0) return extractBraceBlock(source, idx)
        var depth = 0
        var i = openParen
        while (i < source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return extractBraceBlock(source, i + 1)
                }
            }
            i++
        }
        return extractBraceBlock(source, idx)
    }

    private fun extractExpressionOrBlock(source: String, signaturePrefix: String): String {
        val idx = source.indexOf(signaturePrefix)
        assertTrue("Expected declaration '$signaturePrefix' in source", idx >= 0)
        val openParen = source.indexOf('(', idx)
        if (openParen < 0) return extractBraceBlock(source, idx)
        var depth = 0
        var i = openParen
        while (i < source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        val after = source.substring(i + 1)
                        val eqIdx = after.indexOf('=')
                        val braceIdx = after.indexOf('{')
                        return if (eqIdx >= 0 && (braceIdx < 0 || eqIdx < braceIdx)) {
                            val nextFun = after.indexOf("\n    private fun ", eqIdx)
                            if (nextFun > 0) after.substring(eqIdx, nextFun) else after.substring(eqIdx)
                        } else {
                            extractBraceBlock(source, i + 1)
                        }
                    }
                }
            }
            i++
        }
        return extractBraceBlock(source, idx)
    }

    @Test
    fun mainActivityConfiguresZeroPauseLoadControlDeferredBufferingAndEarlyPrefetch() {
        val src = readSource("MainActivity.kt")
        val attachBody = extractFunctionBody(src, "private fun attachPreparedVideo(")
        val playBody = extractFunctionBody(src, "private fun playEpisode(")
        val detailWarmBody = extractFunctionBody(src, "private fun prewarmDetailEpisode(")
        val prefetchBody = extractFunctionBody(src, "private fun maybePrefetch(")

        assertTrue(
            "DefaultLoadControl must configure 250ms start / 1000ms rebuffer and 10s retained back-buffer",
            attachBody.contains("setBufferDurationsMs(15_000,45_000,250,1_000)") &&
                attachBody.contains("setBackBuffer(10_000,true)") &&
                attachBody.contains("setTargetBufferBytes(16*1024*1024)"),
        )
        assertTrue(
            "PlayerView must use SHOW_BUFFERING_NEVER and keep setKeepContentOnPlayerReset(true)",
            playBody.contains("setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)") &&
                playBody.contains("setKeepContentOnPlayerReset(true)"),
        )
        assertTrue(
            "Deferred buffering spinner must wait 250ms before showing",
            src.contains("main.postDelayed(showBufferingRunnable,250L)"),
        )
        assertTrue(
            "playEpisode must preserve RAM artwork cache (clearMemory=false) across switches and only trim on lowRam",
            playBody.contains("if(!reuse)") &&
                playBody.contains("artwork.cancelPage(clearMemory=false)") &&
                playBody.contains("if(artwork.isLowRam) artwork.trimMemory("),
        )
        assertTrue(
            "prewarmDetailEpisode must construct RemoteVideo with repository.http and call warm(prefetchHttp)",
            detailWarmBody.contains("repository.http") && detailWarmBody.contains("it.warm(prefetchHttp)"),
        )
        assertTrue(
            "maybePrefetch must trigger via PrefetchPolicy.readyForEarlyPrefetch and decouple from library.autoNext",
            prefetchBody.contains("PrefetchPolicy.readyForEarlyPrefetch(") &&
                !prefetchBody.contains("!library.autoNext"),
        )
        assertTrue(
            "maybePrefetch must prewarm nextSeasonDetail starting at lastIndex - 1 and warm with prefetchHttp",
            prefetchBody.contains("episodeIndex>=data.episodes.lastIndex-1") &&
                prefetchBody.contains("repository.http") &&
                prefetchBody.contains("it.warm(prefetchHttp)"),
        )
    }

    @Test
    fun preloadMediaSourceIsNeverRemovedBeforeExoPlayerActivation() {
        val src = readSource("MainActivity.kt")
        val attachBody = extractFunctionBody(src, "private fun attachPreparedVideo(")

        val onCompletedIdx = attachBody.indexOf("override fun onCompleted(mediaItem: MediaItem)")
        assertTrue("PreloadManagerListener.onCompleted must exist", onCompletedIdx >= 0)
        val onCompletedBody = extractFunctionBody(attachBody, "override fun onCompleted(mediaItem: MediaItem)")

        assertTrue(
            "Stage-2 onCompleted must promote PreloadMediaSource via addMediaSource(source)",
            onCompletedBody.contains("addMediaSource(source)") &&
                onCompletedBody.contains("entry.preloadItem=mediaItem"),
        )
        assertFalse(
            "CRITICAL: Stage-2 onCompleted must NEVER call preloadManager?.remove(...) before ExoPlayer claims the period",
            onCompletedBody.contains("preloadManager?.remove("),
        )

        val onTransitionBody = extractFunctionBody(attachBody, "override fun onMediaItemTransition(")
        val onStateBody = extractFunctionBody(attachBody, "override fun onPlaybackStateChanged(")
        assertTrue(
            "onMediaItemTransition must remove next.preloadItem after ExoPlayer activates it",
            onTransitionBody.contains("next.preloadItem?.let") && onTransitionBody.contains("preloadManager?.remove(item)"),
        )
        assertTrue(
            "STATE_READY must remove activeEntry?.preloadItem if still present",
            onStateBody.contains("activeEntry?.preloadItem?.let") && onStateBody.contains("preloadManager?.remove(item)"),
        )

        val cancelPrefetchBody = extractFunctionBody(src, "private fun cancelPrefetch(keepMediaSource: Boolean,sync: Boolean)")
        assertTrue(
            "cancelPrefetch must guard preloadManager?.reset() against activeEntry?.preloadItem != null so active PreloadMediaSource is never destroyed",
            cancelPrefetchBody.contains("val activeItem=activeEntry?.preloadItem") &&
                cancelPrefetchBody.contains("if(activeItem==null)") &&
                cancelPrefetchBody.contains("preloadManager?.reset()") &&
                cancelPrefetchBody.contains("prefetchMediaItem?.takeIf { it!=activeItem }?.let { preloadManager?.remove(it) }"),
        )
        assertTrue(
            "cancelPrefetch must keep a 1-arg overload so PreloadAcceptance reflection cancelPrefetch(Boolean) succeeds",
            src.contains("private fun cancelPrefetch(keepMediaSource: Boolean=false)=cancelPrefetch(keepMediaSource,sync=false)"),
        )
    }

    @Test
    fun onMediaItemTransitionGuardsReasonSavesCapturedPositionAndPrunesCrossSeason() {
        val src = readSource("MainActivity.kt")
        val attachBody = extractFunctionBody(src, "private fun attachPreparedVideo(")
        val discBody = extractFunctionBody(attachBody, "override fun onPositionDiscontinuity(")
        val transBody = extractFunctionBody(attachBody, "override fun onMediaItemTransition(")

        assertTrue(
            "onPositionDiscontinuity must capture outgoing position before transition",
            discBody.contains("oldPosition.mediaItemIndex!=newPosition.mediaItemIndex") &&
                discBody.contains("capturedOutgoingPosMs=oldPosition.positionMs.coerceAtLeast(0L)"),
        )
        assertTrue(
            "onMediaItemTransition must ONLY handle REASON_AUTO and REASON_SEEK (ignoring REASON_PLAYLIST_CHANGED)",
            transBody.contains("Player.MEDIA_ITEM_TRANSITION_REASON_AUTO") &&
                transBody.contains("Player.MEDIA_ITEM_TRANSITION_REASON_SEEK") &&
                !transBody.contains("MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED"),
        )
        val saveIdx = transBody.indexOf("library.save(WatchProgress(")
        val promoteActiveIdx = transBody.indexOf("activeEntry=next")
        assertTrue(
            "Outgoing episode progress must be saved BEFORE promoting activeEntry=next",
            saveIdx in 0 until promoteActiveIdx,
        )
        assertFalse(
            "onMediaItemTransition must NEVER read currentPosition (already belongs to newItem)",
            transBody.contains("currentPosition"),
        )
        assertTrue(
            "Cross-season promotion must immediately prune 0 until cur so playlist never straddles two Detail objects",
            transBody.contains("if(crossedSeason)") &&
                transBody.contains("trimPlaylistRange(created,0,cur,parkNext=false)"),
        )
        assertTrue(
            "Same-season transition must prune BOTH ends to [cur - 1, cur, cur + 1]",
            transBody.contains("trimPlaylistRange(created,0,cur-1,parkNext=false)") &&
                transBody.contains("trimPlaylistRange(created,curAfter+2,created.mediaItemCount,parkNext=false)"),
        )
        assertTrue(
            "onMediaItemTransition must cancel stale pending prefetch (e.g. Ep N+2 on backward seek to Ep N-1) before sync/prefetch",
            transBody.indexOf("cancelStalePendingPrefetch(created)") in 0 until transBody.indexOf("syncQueuedNextWithPolicy()"),
        )
        val staleCancelBody = extractFunctionBody(src, "private fun cancelStalePendingPrefetch(")
        assertTrue(
            "cancelStalePendingPrefetch must preserve activeEntry?.preloadItem while clearing stale prefetchMediaItem and preparedNext",
            staleCancelBody.contains("val activeItem=activeEntry?.preloadItem") &&
                staleCancelBody.contains("prefetchMediaItem?.takeIf { it!=activeItem }?.let { preloadManager?.remove(it) }") &&
                staleCancelBody.contains("preparedNext.clear()") &&
                staleCancelBody.contains("alreadyQueued"),
        )
        assertFalse(
            "Gapless transition must NOT call invalidatePage(), artwork.cancelPage(), or showHud()",
            transBody.contains("invalidatePage(") || transBody.contains("artwork.cancelPage(") || transBody.contains("showHud("),
        )
    }

    @Test
    fun policySyncTrimsWithRemoveMediaItemsAndSkipEpisodeUsesPlaylistFastPath() {
        val src = readSource("MainActivity.kt")
        val policyPred = extractExpressionOrBlock(src, "private fun canAutoAdvanceNext(")
        val syncBody = extractFunctionBody(src, "private fun syncQueuedNextWithPolicy(")
        val trimBody = extractFunctionBody(src, "private fun trimPlaylistRange(")
        val skipBody = extractFunctionBody(src, "private fun skipEpisode(")
        val panelBody = extractFunctionBody(src, "private fun showPanel(")
        val sleepPickerBody = extractFunctionBody(src, "private fun showSleepPicker(")
        val onResumeBody = extractFunctionBody(src, "override fun onResume(")

        assertFalse(
            "Must NOT use pauseAtEndOfMediaItems (breaks STATE_ENDED / sleepStopped semantics)",
            src.contains("pauseAtEndOfMediaItems"),
        )
        assertTrue(
            "canAutoAdvanceNext must check library.autoNext and !sleepTimer.stopsAfterCurrentEpisode()",
            policyPred.contains("library.autoNext") && policyPred.contains("!sleepTimer.stopsAfterCurrentEpisode()"),
        )
        assertTrue(
            "syncQueuedNextWithPolicy must trim cur+1 with parkNext=true when disabled and build fresh videoSource when re-enabled",
            syncBody.contains("trimPlaylistRange(p,cur+1,p.mediaItemCount,parkNext=true)") &&
                syncBody.contains("p.addMediaSource(videoSource(claimed,freshItem))"),
        )
        assertTrue(
            "trimPlaylistRange must call p.removeMediaItems before preloadManager?.remove and park still-open RemoteVideo",
            trimBody.indexOf("p.removeMediaItems(") in 0 until trimBody.indexOf("preloadManager?.remove(") &&
                trimBody.contains("preparedNext.complete("),
        )
        assertTrue(
            "syncQueuedNextWithPolicy must be called on sleep picker, resume, and autoNext toggle",
            sleepPickerBody.contains("syncQueuedNextWithPolicy()") &&
                onResumeBody.contains("syncQueuedNextWithPolicy()") &&
                src.contains("library.autoNext=!library.autoNext"),
        )
        assertTrue(
            "skipEpisode must validate QueuedEntry at cur+direction before seekToNextMediaItem/seekToPreviousMediaItem",
            skipBody.contains("p.seekToNextMediaItem()") &&
                skipBody.contains("p.seekToPreviousMediaItem()") &&
                skipBody.contains("entry.seriesId==data.series.id"),
        )
        assertTrue(
            "showPanel 上一集 and 下一集 buttons must route through skipEpisode",
            panelBody.contains("addButton(transport,\"上一集\") { skipEpisode(-1) }") &&
                panelBody.contains("addButton(transport,\"下一集\") { skipEpisode(1) }"),
        )
    }

    @Test
    fun retirementUsesPlaybackLooperBarrierAndReleaseDrainsAllOwnedVideos() {
        val src = readSource("MainActivity.kt")
        val retireBody = extractFunctionBody(src, "private fun retirePlaylistVideo(")
        val releaseBody = extractFunctionBody(src, "private fun releasePlayer(")
        val trimMemBody = extractFunctionBody(src, "override fun onTrimMemory(")

        assertTrue(
            "retirePlaylistVideo must register in pendingCloseVideos and send FIFO message on p.playbackLooper",
            retireBody.contains("pendingCloseVideos.add(remote)") &&
                retireBody.contains(".setLooper(p.playbackLooper).send()"),
        )
        val playerRelIdx = releaseBody.indexOf("releasedPlayer?.release()")
        val preloadRelIdx = releaseBody.indexOf("preloadManager?.release()")
        val drainOwnedIdx = releaseBody.indexOf("toClose.addAll(ownedVideos)")
        val drainPendingIdx = releaseBody.indexOf("toClose.addAll(pendingCloseVideos)")
        assertTrue(
            "releasePlayer must release ExoPlayer FIRST, then PreloadManager, then drain ownedVideos + pendingCloseVideos",
            playerRelIdx in 0 until preloadRelIdx &&
                preloadRelIdx < drainOwnedIdx &&
                drainOwnedIdx < drainPendingIdx,
        )
        val trimFutureIdx = trimMemBody.indexOf("trimPlaylistRange(p,cur+1,p.mediaItemCount,parkNext=false)")
        val trimPastIdx = trimMemBody.indexOf("trimPlaylistRange(p,0,cur,parkNext=false)")
        val cancelIdx = trimMemBody.indexOf("cancelPrefetch()")
        assertTrue(
            "onTrimMemory must trim non-current playlist items BEFORE cancelPrefetch() -> preloadManager.reset()",
            trimFutureIdx in 0 until cancelIdx && trimPastIdx in 0 until cancelIdx,
        )
    }

    @Test
    fun tvDanmakuResetsOldEpisodeBeforePushingSampleOnIdentityChange() {
        val danmakuSrc = readSource("TvDanmaku.kt")
        val body = extractFunctionBody(danmakuSrc, "fun notifyPlayerStateChanged(")
        val idIdx = body.indexOf("val next = identity()")
        val cmpIdx = body.indexOf("if (next != key)")
        val resetIdx = body.indexOf("reset()")
        val assignIdx = body.indexOf("key = next")
        val pushIdx = body.indexOf("pushPlayerSample(")

        assertTrue(
            "notifyPlayerStateChanged must check identity() != key -> reset(); key = next BEFORE pushPlayerSample()",
            idIdx in 0 until cmpIdx &&
                cmpIdx < resetIdx &&
                resetIdx < assignIdx &&
                assignIdx < pushIdx,
        )
    }
}
