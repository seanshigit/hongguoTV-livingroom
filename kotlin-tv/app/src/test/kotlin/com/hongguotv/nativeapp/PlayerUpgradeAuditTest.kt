// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.PlaybackQuality
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM structural audit for the Media3 1.11.2 player upgrade:
 * - pinned Media3 1.11.2 dependencies
 * - 3-layer buffered progress bar drawable
 * - seamless TV frame-rate strategy and 10s seek increments
 * - native Media3 scrubbing mode with safe teardown in seekRunnable and cancelPendingSeek
 * - 1-shot automatic hardware-decoder step-down without mutating user quality preference
 * - unified Cinema Obsidian AAA styling on in-player AlertDialogs
 */
class PlayerUpgradeAuditTest {
    private fun appDir(): File {
        val candidates = listOf(
            File("."),
            File("app"),
            File("kotlin-tv/app"),
        )
        return candidates.firstOrNull {
            File(it, "build.gradle.kts").isFile &&
                File(it, "src/main/kotlin/com/hongguotv/nativeapp/MainActivity.kt").isFile
        } ?: error("Could not locate kotlin-tv/app from ${File(".").absolutePath}")
    }

    private fun readBuildGradle(): String = File(appDir(), "build.gradle.kts").readText()

    private fun readSource(name: String): String =
        File(appDir(), "src/main/kotlin/com/hongguotv/nativeapp/$name").readText()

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

    @Test
    fun buildGradlePinsMedia3_1_11_2() {
        val gradle = readBuildGradle()
        assertTrue(
            "app/build.gradle.kts must pin androidx.media3:media3-exoplayer:1.11.2",
            gradle.contains("""implementation("androidx.media3:media3-exoplayer:1.11.2")"""),
        )
        assertTrue(
            "app/build.gradle.kts must pin androidx.media3:media3-ui:1.11.2",
            gradle.contains("""implementation("androidx.media3:media3-ui:1.11.2")"""),
        )
    }

    @Test
    fun tvStyleProgressDrawableIncludesBufferedSecondaryLayer() {
        val styleSrc = readSource("TvStyle.kt")
        val body = extractFunctionBody(styleSrc, "fun progressDrawable(")
        val bgIdx = body.indexOf("android.R.id.background")
        val secIdx = body.indexOf("android.R.id.secondaryProgress")
        val progIdx = body.indexOf("android.R.id.progress")

        assertTrue("progressDrawable must set android.R.id.background", bgIdx >= 0)
        assertTrue("progressDrawable must set android.R.id.secondaryProgress", secIdx >= 0)
        assertTrue("progressDrawable must set android.R.id.progress", progIdx >= 0)
        assertTrue(
            "progressDrawable layers must be ordered background -> secondaryProgress -> progress",
            bgIdx < secIdx && secIdx < progIdx,
        )
        assertTrue("progressDrawable must style track with surface", body.contains("setColor(surface)"))
        assertTrue("progressDrawable must style buffered track with outline", body.contains("setColor(outline)"))
        assertTrue("progressDrawable must style fill with accent", body.contains("setColor(accent)"))
        assertEquals(
            "progressDrawable must wrap both buffered and fill drawables in ClipDrawable",
            2,
            Regex("""ClipDrawable\(""").findAll(body).count(),
        )
    }

    @Test
    fun mainActivityConfiguresSeamlessFrameRateAndSeekIncrements() {
        val mainSrc = readSource("MainActivity.kt")
        val body = extractFunctionBody(mainSrc, "private fun attachPreparedVideo(")

        assertTrue(
            "attachPreparedVideo must enable VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS",
            body.contains("setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS)"),
        )
        assertTrue(
            "attachPreparedVideo must configure 10s seek-back increment",
            body.contains("setSeekBackIncrementMs(10_000L)"),
        )
        assertTrue(
            "attachPreparedVideo must configure 10s seek-forward increment",
            body.contains("setSeekForwardIncrementMs(10_000L)"),
        )
    }

    @Test
    fun mainActivityManagesScrubbingModeAndBufferedTimelineSafely() {
        val mainSrc = readSource("MainActivity.kt")
        val seekBody = extractFunctionBody(mainSrc, "private fun seek(")
        val cancelBody = extractFunctionBody(mainSrc, "private fun cancelPendingSeek(")
        val seekRunnableIdx = mainSrc.indexOf("private val seekRunnable")
        assertTrue("MainActivity.kt must define seekRunnable", seekRunnableIdx >= 0)
        val seekRunnableBody = extractBraceBlock(mainSrc, seekRunnableIdx)
        val updateBody = extractFunctionBody(mainSrc, "private fun updatePlaybackText(")
        val playEpisodeBody = extractFunctionBody(mainSrc, "private fun playEpisode(")

        assertTrue(
            "seek(...) must enable Media3 scrubbing mode before debounced seek",
            Regex("""isScrubbingModeEnabled\s*=\s*true""").containsMatchIn(seekBody) &&
                seekBody.contains("pendingSeekDirection"),
        )
        assertTrue(
            "seekRunnable must disable scrubbing mode and clear pendingSeekDirection",
            Regex("""isScrubbingModeEnabled\s*=\s*false""").containsMatchIn(seekRunnableBody) &&
                Regex("""pendingSeekDirection\s*=\s*0""").containsMatchIn(seekRunnableBody),
        )
        assertTrue(
            "cancelPendingSeek() must disable scrubbing mode and clear pendingSeekDirection",
            Regex("""isScrubbingModeEnabled\s*=\s*false""").containsMatchIn(cancelBody) &&
                Regex("""pendingSeekDirection\s*=\s*0""").containsMatchIn(cancelBody),
        )
        assertTrue(
            "updatePlaybackText() must update progressBar.secondaryProgress from bufferedPosition",
            updateBody.contains("progressBar.secondaryProgress") && updateBody.contains("bufferedPosition"),
        )
        assertTrue(
            "updatePlaybackText() must display distinct 快退至 / 快进至 feedback while seeking",
            updateBody.contains("\"快退至\"") && updateBody.contains("\"快进至\""),
        )
        assertTrue(
            "playEpisode(...) must reset progressBar.secondaryProgress to 0",
            Regex("""progressBar\.secondaryProgress\s*=\s*0""").containsMatchIn(playEpisodeBody),
        )
    }

    @Test
    fun mainActivityImplementsOneShotDecoderFallbackWithoutMutatingUserPreference() {
        val mainSrc = readSource("MainActivity.kt")
        val failureBody = extractFunctionBody(mainSrc, "private fun playerFailure(")
        val playEpisodeBody = extractFunctionBody(mainSrc, "private fun playEpisode(")
        val releaseBody = extractFunctionBody(mainSrc, "private fun releasePlayer(")

        // Verify PlaybackQuality step-down ordering directly against core.
        assertEquals(720, PlaybackQuality.options.filter { it < 1080 }.maxOrNull())
        assertEquals(480, PlaybackQuality.options.filter { it < 720 }.maxOrNull())
        assertNull(PlaybackQuality.options.filter { it < 480 }.maxOrNull())

        val fallbackIfIdx = failureBody.indexOf("if(decoding && decoderFallbackQuality")
        assertTrue(
            "playerFailure(...) must guard 1-shot decoder fallback with decoding && decoderFallbackQuality==null",
            fallbackIfIdx >= 0,
        )
        val fallbackBlock = extractBraceBlock(failureBody, fallbackIfIdx)
        assertTrue(
            "Auto decoder fallback must set decoderFallbackQuality and retry with recovering=true",
            fallbackBlock.contains("decoderFallbackQuality=fallback") &&
                Regex("""playEpisode\([^)]*recovering\s*=\s*true\)""").containsMatchIn(fallbackBlock),
        )
        assertFalse(
            "Auto decoder fallback must NOT mutate persistent library.maxQuality preference",
            Regex("""library\.maxQuality\s*=""").containsMatchIn(fallbackBlock),
        )
        assertTrue(
            "Manual lower-quality action button must compute step-down label dynamically and clear fallback",
            failureBody.contains("\"尝试 \${lower}P\"") &&
                failureBody.contains("decoderFallbackQuality=null"),
        )
        assertTrue(
            "playEpisode(...) must reset decoderFallbackQuality when !recovering and use effective maxQuality",
            playEpisodeBody.contains("if(!recovering) decoderFallbackQuality=null") &&
                playEpisodeBody.contains("decoderFallbackQuality ?: library.maxQuality"),
        )
        assertTrue(
            "playEpisode(...) must preserve decoderFallbackQuality across releasePlayer when recovering=true",
            playEpisodeBody.contains("releasePlayer(preserveDecoderFallback=recovering)") &&
                releaseBody.contains("if(!preserveDecoderFallback) decoderFallbackQuality=null"),
        )
    }

    @Test
    fun inPlayerDialogsApplyUnifiedTvToolsCinemaStyling() {
        val toolsSrc = readSource("TvTools.kt")
        assertTrue(
            "TvTools.kt must expose internal fun styleDialog(next: AlertDialog)",
            toolsSrc.contains("internal fun styleDialog(next: AlertDialog) = styleDialogWindowAndButtons(next)"),
        )

        val mainSrc = readSource("MainActivity.kt")
        val modalBody = extractFunctionBody(mainSrc, "private fun showTrackedModal(")
        val speedBody = extractFunctionBody(mainSrc, "private fun showSpeedPicker(")

        val modalShowIdx = modalBody.indexOf("dialog.show()")
        val modalStyleIdx = modalBody.indexOf("tvTools.styleDialog(")
        assertTrue(
            "showTrackedModal(...) must call tvTools.styleDialog(dialog) after dialog.show()",
            modalShowIdx in 0 until modalStyleIdx,
        )

        val speedShowIdx = speedBody.indexOf("dialog.show()")
        val speedStyleIdx = speedBody.indexOf("tvTools.styleDialog(")
        assertTrue(
            "showSpeedPicker(...) must call tvTools.styleDialog(dialog) after dialog.show()",
            speedShowIdx in 0 until speedStyleIdx,
        )
    }
}
