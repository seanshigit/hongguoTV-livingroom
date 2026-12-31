// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.MediaItem
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.StreamInfo
import okhttp3.OkHttpClient
import java.io.File
import org.junit.Assert.assertEquals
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
        val gaplessSrc = readSource("GaplessPlayback.kt")
        val attachBody = extractFunctionBody(src, "private fun attachPreparedVideo(")
        val playBody = extractFunctionBody(src, "private fun playEpisode(")
        val detailWarmBody = extractFunctionBody(src, "private fun prewarmDetailEpisode(")
        val prefetchBody = extractFunctionBody(src, "private fun maybePrefetch(")
        val hideOverlayBody = extractFunctionBody(src, "private fun hidePlaybackOverlay(")
        val prewarmBody = extractFunctionBody(src, "private fun triggerProfilePrewarm(")

        assertTrue(
            "attachPreparedVideo must delegate to GaplessPlayback LoadControl and RenderersFactory",
            attachBody.contains("GaplessPlayback.createLoadControl(artwork.isConstrainedRam)") &&
                attachBody.contains("GaplessPlayback.createRenderersFactory("),
        )
        assertTrue(
            "GaplessPlayback must configure 3s non-keyframe back-buffer, 16/24 MiB caps, prioritizeTimeOverSizeThresholds=true, Format.maxInputSize clearing, and adaptive 1080p floor gated by isVideoSizeAndRateSupported",
            gaplessSrc.contains("const val BACK_BUFFER_DURATION_MS: Int = 3_000") &&
                gaplessSrc.contains(".setBackBuffer(BACK_BUFFER_DURATION_MS, false)") &&
                gaplessSrc.contains("const val CONSTRAINED_TARGET_BUFFER_BYTES: Int = 16 * 1024 * 1024") &&
                gaplessSrc.contains("const val NORMAL_TARGET_BUFFER_BYTES: Int = 24 * 1024 * 1024") &&
                gaplessSrc.contains(".setPrioritizeTimeOverSizeThresholds(true)") &&
                gaplessSrc.contains(".setMaxInputSize(Format.NO_VALUE)") &&
                gaplessSrc.contains("codecInfo.isVideoSizeAndRateSupported(targetW, targetH, fps)"),
        )
        assertTrue(
            "PlayerView must use SHOW_BUFFERING_NEVER and keep setKeepContentOnPlayerReset(true), and playbackTitle/hud must avoid frame-0 relayout",
            playBody.contains("setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)") &&
                playBody.contains("setKeepContentOnPlayerReset(true)") &&
                playBody.contains("dock.addView(playbackTitle,lp(-1,-2))") &&
                hideOverlayBody.contains("hud.visibility=View.GONE") &&
                !hideOverlayBody.contains("View.INVISIBLE"),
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
            "maybePrefetch and triggerProfilePrewarm must gate on !networkCellular() (never TV !networkMetered()) with 5s retry backoff and decouple from library.autoNext",
            prefetchBody.contains("PrefetchPolicy.readyForEarlyPrefetch(") &&
                !prefetchBody.contains("!library.autoNext") &&
                prefetchBody.contains("now-prefetchAttemptAt>=5_000") &&
                prefetchBody.contains("!networkCellular() && networkAvailable()") &&
                !prefetchBody.contains("!networkMetered()") &&
                prewarmBody.contains("networkCellular()") &&
                !prewarmBody.contains("networkMetered()"),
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
        val flushDeferredBody = extractFunctionBody(src, "private fun flushDeferredTransitionCleanup(")
        assertTrue(
            "onMediaItemTransition must defer REASON_AUTO next.preloadItem removal into pendingPreloadRemoves and keep REASON_SEEK FIFO barrier",
            onTransitionBody.contains("next.preloadItem?.let") &&
                onTransitionBody.contains("pendingPreloadRemoves+=item") &&
                onTransitionBody.contains(".setLooper(created.playbackLooper).send()") &&
                flushDeferredBody.contains("preloadManager?.remove(item)"),
        )
        assertTrue(
            "STATE_READY must remove activeEntry?.preloadItem if still present, trigger maybePrefetch + scheduleEarlyPrefetch, and PreloadManager must target 2000ms",
            onStateBody.contains("activeEntry?.preloadItem?.let") &&
                onStateBody.contains("preloadManager?.remove(item)") &&
                onStateBody.contains("maybePrefetch()") &&
                onStateBody.contains("scheduleEarlyPrefetch()") &&
                attachBody.contains("specifiedRangeLoaded(2000)"),
        )

        val cancelPrefetchBody = extractFunctionBody(src, "private fun cancelPrefetch(keepMediaSource: Boolean,sync: Boolean)")
        assertTrue(
            "cancelPrefetch must guard preloadManager?.reset() against activeEntry?.preloadItem != null and non-empty pendingPreloadRemoves so active PreloadMediaSource is never destroyed",
            cancelPrefetchBody.contains("val activeItem=activeEntry?.preloadItem") &&
                cancelPrefetchBody.contains("if(activeItem==null && pendingPreloadRemoves.isEmpty())") &&
                cancelPrefetchBody.contains("preloadManager?.reset()") &&
                cancelPrefetchBody.contains("prefetchMediaItem?.takeIf { it !in protectedItems }?.let { preloadManager?.remove(it) }"),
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
        val saveIdx = transBody.indexOf("pendingTransitionSave=WatchProgress(")
        val promoteActiveIdx = transBody.indexOf("activeEntry=next")
        assertTrue(
            "Outgoing episode progress must be captured into pendingTransitionSave BEFORE promoting activeEntry=next (deferred off frame 0)",
            saveIdx in 0 until promoteActiveIdx &&
                !transBody.contains("library.save("),
        )
        assertFalse(
            "onMediaItemTransition must NEVER read currentPosition (already belongs to newItem)",
            transBody.contains("currentPosition"),
        )
        val flushBody = extractFunctionBody(src, "private fun flushDeferredTransitionCleanup(")
        val cancelDeferredBody = extractFunctionBody(src, "private fun cancelDeferredTransitionCleanup(")
        val saveProgBody = extractFunctionBody(src, "private fun saveProgress(")
        val schedBody = extractFunctionBody(src, "private fun scheduleDeferredTransitionCleanup(")
        assertTrue(
            "pendingTransitionSave must be flushed in flushDeferredTransitionCleanup, cancelDeferredTransitionCleanup, and saveProgress so zero progress can ever be lost",
            flushBody.contains("flushPendingTransitionSave()") &&
                cancelDeferredBody.contains("flushPendingTransitionSave()") &&
                saveProgBody.contains("flushPendingTransitionSave()"),
        )
        assertTrue(
            "onMediaItemTransition must defer playlist pruning, MediaSession IPC, and cross-season collection load by 450ms off frame 0 while resetting dropped-frame watchdog",
            transBody.contains("pendingCrossSeasonPrune=true") &&
                transBody.contains("droppedWindowStartMs=0L; droppedFramesInWindow=0; consecutiveDropWindows=0") &&
                transBody.contains("scheduleDeferredTransitionCleanup(instanceGen)") &&
                transBody.contains("scheduleEarlyPrefetch()") &&
                !transBody.contains("trimPlaylistRange(") &&
                !transBody.contains("syncMediaSession()") &&
                schedBody.contains("main.postDelayed(deferredTransitionCleanupRunnable,450L)"),
        )
        assertTrue(
            "flushDeferredTransitionCleanup must prune leading previous-season items when pendingCrossSeasonPrune, enforce [cur-1, cur, cur+1], syncMediaSession, and observeFavorite/loadSeasonCollection",
            flushBody.contains("if(crossSeasonPrune)") &&
                flushBody.contains("trimPlaylistRange(created,0,pruneEnd,parkNext=false)") &&
                flushBody.contains("trimPlaylistRange(created,0,curAfterSeason-1,parkNext=false)") &&
                flushBody.contains("trimPlaylistRange(created,curAfter+2,created.mediaItemCount,parkNext=false)") &&
                flushBody.contains("syncMediaSession()") &&
                flushBody.contains("loadSeasonCollection(crossSeasonDetail.series,crossSeasonDetail.episodes.size)"),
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
            "skipEpisode must validate QueuedEntry at cur+direction before seekToNextMediaItem/seekToPreviousMediaItem and fast-promote preparedNext on +1",
            skipBody.contains("p.seekToNextMediaItem()") &&
                skipBody.contains("p.seekToPreviousMediaItem()") &&
                skipBody.contains("entry.seriesId==data.series.id") &&
                skipBody.contains("val claimed=preparedNext.take(key)") &&
                skipBody.contains("flushDeferredTransitionCleanup()"),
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

    @Test
    fun queuedEntryAndMediaItemHaveNoHashCodeEqualsOrToStringCycle() {
        val src = readSource("MainActivity.kt")
        assertFalse(
            "QueuedEntry must NOT be a data class (prevents MediaItem.hashCode <-> QueuedEntry.hashCode StackOverflowError, Issue #13)",
            src.contains("data class QueuedEntry"),
        )
        val remote = RemoteVideo(OkHttpClient(), StreamInfo("https://example.invalid/ep1.mp4", null, "1080P"))
        val entry = MainActivity.QueuedEntry(
            seriesId = "s-1",
            episodeId = "ep-1",
            episodeIndex = 0,
            quality = 1080,
            remote = remote,
            preloadKey = "s-1:ep-1:1080",
            preloadTicket = 42L,
        )
        val entrySame = MainActivity.QueuedEntry(
            seriesId = "s-1",
            episodeId = "ep-1",
            episodeIndex = 0,
            quality = 1080,
            remote = remote,
            preloadKey = "s-1:ep-1:1080",
            preloadTicket = 42L,
        )
        val item1 = MediaItem.Builder().setMediaId("ep-1").build()
        val item2 = MediaItem.Builder().setMediaId("ep-2").build()
        assertTrue(item1.hashCode() != item2.hashCode())

        val baseHash = entry.hashCode()
        val baseStr = entry.toString()
        val map = HashMap<MainActivity.QueuedEntry, String>()
        map[entry] = "preloaded"

        // Mutating preloadItem across distinct MediaItems must NEVER alter hashCode/equals/toString or break HashMap lookup.
        entry.preloadItem = item1
        entrySame.preloadItem = item2
        assertEquals(baseHash, entry.hashCode())
        assertEquals(baseStr, entry.toString())
        assertEquals(entry, entrySame)
        assertEquals("preloaded", map[entry])

        entry.preloadItem = item2
        assertEquals(baseHash, entry.hashCode())
        assertEquals(baseStr, entry.toString())
        assertEquals("preloaded", map[entry])

        entry.preloadItem = null
        assertEquals(baseHash, entry.hashCode())
        assertEquals("preloaded", map[entry])
        remote.close()
    }

    @Test
    fun v2PlayerLifecycleErrorPromotionConfigGuardMediaIsolationAndBarrierPark() {
        val src = readSource("MainActivity.kt")
        val attachBody = extractFunctionBody(src, "private fun attachPreparedVideo(")
        val onErrorBody = extractFunctionBody(attachBody, "override fun onPlayerError(")
        val onTransBody = extractFunctionBody(attachBody, "override fun onMediaItemTransition(")
        val trimBody = extractFunctionBody(src, "private fun trimPlaylistRange(")
        val configBody = extractFunctionBody(src, "override fun onConfigurationChanged(")
        val onResumeBody = extractFunctionBody(src, "override fun onResume(")
        val seekToBody = extractFunctionBody(src, "private fun seekTo(")
        val skipBody = extractFunctionBody(src, "private fun skipEpisode(")
        val seekBody = extractFunctionBody(src, "private fun seek(")
        val epPanelBody = extractFunctionBody(src, "private fun showEpisodePanel(")

        assertTrue(
            "onPlayerError must save outgoing progress, reset playbackReady/startPosition, and promote mismatched failedEntry before playerFailure (BUG-D1 V3)",
            onErrorBody.contains("val failedEntry=created.currentMediaItem?.localConfiguration?.tag as? QueuedEntry") &&
                onErrorBody.contains("if(failedEntry!=null && failedEntry!==activeEntry)") &&
                onErrorBody.contains("playbackReady=false") &&
                onErrorBody.contains("startPosition=0L") &&
                onErrorBody.contains("if(activeEntry!=null) playerFailure(error)"),
        )
        assertTrue(
            "onConfigurationChanged must defer restore when !foreground instead of allocating player while stopped (BUG-D2)",
            configBody.contains("if(!foreground) { restoreStoppedPage=true; return }"),
        )
        assertTrue(
            "seekTo, skipEpisode, and seek must guard episodePanel!=null (BUG-D3)",
            seekToBody.contains("episodePanel!=null") &&
                skipBody.contains("episodePanel!=null") &&
                seekBody.contains("episodePanel!=null"),
        )
        assertTrue(
            "trimPlaylistRange(parkNext=true) must set prefetchedFor=key synchronously and defer preparedNext.complete behind playbackLooper FIFO barrier with pendingCloseVideos tracking (BUG-D4 V3)",
            trimBody.indexOf("prefetchedFor=key") in 0 until trimBody.indexOf("p.createMessage") &&
                trimBody.contains("pendingCloseVideos.add(entry.remote)") &&
                trimBody.contains(".setLooper(p.playbackLooper).send()") &&
                trimBody.contains("preparedNext.complete(ticket,key,entry.remote)"),
        )
        val reconcileBody = extractFunctionBody(src, "private fun reconcileForegroundAfterReady(")
        assertTrue(
            "onResume and reconcileForegroundAfterReady must share restoreStoppedScreen() for all screens (incl. catalog) and snapshot wasRestoring (BUG-D6 V3)",
            src.contains("private fun restoreStoppedScreen(): Boolean") &&
                reconcileBody.contains("restoreStoppedScreen()") &&
                onResumeBody.contains("val wasRestoring=restoreStoppedPage") &&
                onResumeBody.contains("restoreStoppedScreen()") &&
                onResumeBody.contains("!wasRestoring && !restoreStoppedPage"),
        )
        assertFalse(
            "onMediaItemTransition must keep decoderFallbackQuality across gapless switches to prevent 1080P decode oscillation (BUG-D7)",
            onTransBody.contains("decoderFallbackQuality=null"),
        )
        assertTrue(
            "onMediaItemTransition must pause on sleepTriggered before UI updates, NEVER run prewarmFreshProfile on prefetchWorker, and EpisodePanel must clear episodePanel + set requestedAutoplay=true before skipEpisode (BUG-D7 & BUG-REG-4)",
            onTransBody.indexOf("if(sleepTriggered) created.pause()") in 0 until onTransBody.indexOf("activeEntry=next") &&
                !onTransBody.contains("prewarmFreshProfile") &&
                !src.contains("prefetchWorker.execute { runCatching { PlaybackDeviceSession.shared.prewarmFreshProfile") &&
                !src.contains("prefetchWorker.submit {\n                runCatching { scope.run { PlaybackDeviceSession.shared.prewarmFreshProfile") &&
                epPanelBody.contains("val oldPanel=episodePanel; episodePanel=null; oldPanel?.dismiss()") &&
                epPanelBody.contains("requestedAutoplay=true; pausedForLifecycle=false; sleepStopped=false") &&
                epPanelBody.contains("skipEpisode(selected-episodeIndex)"),
        )
        val prewarmBody = extractFunctionBody(src, "private fun triggerProfilePrewarm(")
        val dsSrc = readSource("VideoDataSource.kt")
        val releaseBody = extractFunctionBody(src, "private fun releasePlayer(")
        val rebuildBody = extractFunctionBody(src, "private fun rebuildPlayerInPlace(")
        val stopBody = extractFunctionBody(src, "override fun onStop(")
        val trimMemBody = extractFunctionBody(src, "override fun onTrimMemory(")
        assertTrue(
            "triggerProfilePrewarm must run on io with profilePrewarmHttp + maxPrewarm=1 gated on !hasPrewarmed(), and VideoDataSource must use zero-copy readInto()",
            prewarmBody.contains("PlaybackDeviceSession.shared.hasPrewarmed()") &&
                prewarmBody.contains("io.submit") &&
                prewarmBody.contains("prewarmFreshProfile(profilePrewarmHttp,maxPrewarm=1)") &&
                dsSrc.contains("video.readInto(position,target,targetOffset,") &&
                !dsSrc.contains("video.read("),
        )
        val pauseBody = extractFunctionBody(src, "override fun onPause(")
        val pauseFlushIdx = pauseBody.indexOf("if(deferredTransitionGen!=-1) flushDeferredTransitionCleanup()")
        val pauseFgIdx = pauseBody.indexOf("foreground=false")
        assertTrue(
            "onPause must flush pending deferredTransitionCleanup BEFORE foreground=false and cancelPrefetch (prevents dropped prune/cross-season observation on onPause->onResume without onStop)",
            pauseFlushIdx in 0 until pauseFgIdx,
        )
        assertTrue(
            "skipEpisode(+1) fast-promote must remove stale pendingItem from preloadManager when preloadedSource is null",
            skipBody.contains("if(pendingItem!=null && pendingItem!=activeEntry?.preloadItem)") &&
                skipBody.contains("preloadManager?.remove(pendingItem)"),
        )
        assertTrue(
            "Deferred transition cleanup and early prefetch must be cancelled on releasePlayer, rebuildPlayerInPlace, onStop, and onTrimMemory",
            releaseBody.contains("cancelEarlyPrefetch()") &&
                releaseBody.contains("cancelDeferredTransitionCleanup()") &&
                rebuildBody.contains("cancelEarlyPrefetch()") &&
                rebuildBody.contains("cancelDeferredTransitionCleanup()") &&
                stopBody.contains("cancelEarlyPrefetch()") &&
                stopBody.contains("cancelDeferredTransitionCleanup()") &&
                trimMemBody.contains("cancelDeferredTransitionCleanup()"),
        )

        val danmakuSrc = readSource("TvDanmaku.kt")
        val danmakuSettingsBody = extractFunctionBody(danmakuSrc, "fun showSettings(")
        assertTrue(
            "TvDanmaku.showSettings must gate on isForeground() (not !active) so Settings-tab 弹幕设置 works when player is inactive (V3 P0)",
            danmakuSrc.contains("private val isForeground: () -> Boolean = { true }") &&
                danmakuSettingsBody.contains("if (destroyed || !isForeground()) return") &&
                danmakuSettingsBody.contains("if (!destroyed && isForeground() && anchor.isAttachedToWindow)") &&
                !danmakuSettingsBody.contains("if (!active || destroyed)"),
        )

        val accountSrc = readSource("OfficialAccountManager.kt")
        val sendBody = extractFunctionBody(accountSrc, "fun sendPhoneCode(")
        val verifyBody = extractFunctionBody(accountSrc, "fun verifyPhoneCode(")
        assertTrue(
            "OfficialAccountManager sendPhoneCode and verifyPhoneCode must cancel oldScope/oldFuture outside synchronized(lock) (V3)",
            sendBody.contains("oldScope?.cancel()") &&
                sendBody.contains("oldFuture?.cancel(true)") &&
                verifyBody.contains("oldScope?.cancel()") &&
                verifyBody.contains("oldFuture?.cancel(true)") &&
                !sendBody.contains("phoneScope?.cancel()") &&
                !verifyBody.contains("phoneScope?.cancel()"),
        )
    }
}
