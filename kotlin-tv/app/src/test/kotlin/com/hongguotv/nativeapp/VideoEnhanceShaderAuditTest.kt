// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.ContentType
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM audit for Media3 1.11.2 DecoderMode, GPU Secondary Clarity Pipeline (VideoEnhance),
 * GLSL shader structural contracts, strict ZERO-COPY OFF rule, circuit breakers, and NOTICE.md attributions.
 */
class VideoEnhanceShaderAuditTest {
    private fun repoRoot(): File {
        val candidates = listOf(File(".."), File("."), File("../.."))
        return candidates.firstOrNull {
            File(it, "kotlin-tv/app/build.gradle.kts").isFile ||
                File(it, "app/build.gradle.kts").isFile
        } ?: error("Could not locate kotlin-tv root from ${File(".").absolutePath}")
    }

    private fun kotlinTvDir(): File {
        val root = repoRoot()
        return if (File(root, "kotlin-tv/app/build.gradle.kts").isFile) File(root, "kotlin-tv") else root
    }

    private fun readAppSource(name: String): String =
        File(kotlinTvDir(), "app/src/main/kotlin/com/hongguotv/nativeapp/$name").readText()

    @Test
    fun deviceTierClassifierHandlesLowEndMidRangeAndFlagshipTvsDeterministically() {
        val gb = 1024L * 1024L * 1024L
        // Tier 0: low RAM, < 2GB, GLES 2.0, < 4 cores, or known low-end GPUs
        assertEquals(0, TvDeviceTier.classify(isLowRam = true, totalMemBytes = 4 * gb, glEsVersion = 0x30002, cpuCores = 8, glRenderer = "Mali-G57"))
        assertEquals(0, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 1536L * 1024 * 1024, glEsVersion = 0x30000, cpuCores = 4, glRenderer = "Mali-G52"))
        assertEquals(0, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 4 * gb, glEsVersion = 0x20000, cpuCores = 4, glRenderer = "Mali-G52"))
        assertEquals(0, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 4 * gb, glEsVersion = 0x30000, cpuCores = 2, glRenderer = "Mali-G52"))
        assertEquals(0, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 3 * gb, glEsVersion = 0x30002, cpuCores = 4, glRenderer = "Mali-G31"))
        assertEquals(0, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 3 * gb, glEsVersion = 0x30002, cpuCores = 4, glRenderer = "PowerVR Rogue GE8300"))
        assertEquals(0, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 4 * gb, glEsVersion = 0x30000, cpuCores = 4, glRenderer = "Android Emulator SwiftShader"))

        // Tier 1: >= 2GB, GLES 3.0+, >= 4 cores, non-low-end unknown or mid GPU (incl. 3GB Mali-G52, 3GB Mali-G57, and unknown 4GB GPUs)
        assertEquals(1, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 2 * gb, glEsVersion = 0x30000, cpuCores = 4, glRenderer = "Mali-G52"))
        assertEquals(1, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 3 * gb, glEsVersion = 0x30002, cpuCores = 4, glRenderer = "Mali-G52"))
        assertEquals(1, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 3 * gb, glEsVersion = 0x30002, cpuCores = 4, glRenderer = "ARM Mali-G57 MC2"))
        assertEquals(1, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 3 * gb, glEsVersion = 0x30000, cpuCores = 4, glRenderer = "Unknown TV GPU"))
        assertEquals(1, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 4 * gb, glEsVersion = 0x30000, cpuCores = 4, glRenderer = ""))

        // Tier 2: STRICTLY >= 3GB + verified flagship GPU (no blind >= 4GB promotion)
        assertEquals(2, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 3 * gb, glEsVersion = 0x30002, cpuCores = 8, glRenderer = "Adreno (TM) 650"))
        assertEquals(2, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 3 * gb, glEsVersion = 0x30002, cpuCores = 8, glRenderer = "Mali-G78"))
        assertEquals(2, TvDeviceTier.classify(isLowRam = false, totalMemBytes = 4 * gb, glEsVersion = 0x30002, cpuCores = 8, glRenderer = "Mali-G610 MC4"))
    }

    @Test
    fun modesTierClampingStepDownAndUpscale1080pCapWorkForLandscapeAndVerticalDramas() {
        assertEquals(DecoderMode.AUTO, DecoderMode.fromStored(null))
        assertEquals(DecoderMode.HARDWARE_ASYNC, DecoderMode.fromStored("hardware_async"))
        assertEquals(DecoderMode.SOFTWARE_COMPAT, DecoderMode.fromStored("software_compat"))

        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.fromStored(null))
        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.effectiveFor(VideoEnhanceMode.OFF, 2))
        assertEquals(VideoEnhanceMode.CAS, VideoEnhanceMode.effectiveFor(VideoEnhanceMode.ULTRA, 0))
        assertEquals(VideoEnhanceMode.SGSR, VideoEnhanceMode.effectiveFor(VideoEnhanceMode.ULTRA, 1))
        assertEquals(VideoEnhanceMode.ULTRA, VideoEnhanceMode.effectiveFor(VideoEnhanceMode.ULTRA, 2))
        assertEquals(VideoEnhanceMode.SGSR, VideoEnhanceMode.stepDown(VideoEnhanceMode.ULTRA))
        assertEquals(VideoEnhanceMode.CAS, VideoEnhanceMode.stepDown(VideoEnhanceMode.SGSR))
        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.stepDown(VideoEnhanceMode.CAS))
        assertEquals(VideoEnhanceMode.OFF, VideoEnhanceMode.stepDown(VideoEnhanceMode.OFF))

        // 16:9 landscape upscaling capped at <= 1080p
        assertEquals(1280 to 720, VideoEnhance.computeUpscaleDimensions(640, 360))
        assertEquals(1708 to 960, VideoEnhance.computeUpscaleDimensions(854, 480))
        assertEquals(1920 to 1080, VideoEnhance.computeUpscaleDimensions(1280, 720))
        assertEquals(1920 to 1080, VideoEnhance.computeUpscaleDimensions(1920, 1080))
        assertEquals(3840 to 2160, VideoEnhance.computeUpscaleDimensions(3840, 2160))

        // 9:16 vertical short-drama upscaling capped at short edge 1080 / long edge 1920
        assertEquals(1080 to 1920, VideoEnhance.computeUpscaleDimensions(540, 960))
        assertEquals(1080 to 1920, VideoEnhance.computeUpscaleDimensions(720, 1280))
        assertEquals(1080 to 1920, VideoEnhance.computeUpscaleDimensions(1080, 1920))

        // 4K SurfaceView cap preserving aspect ratio (<= 2.07 MP / <= 1920 long edge), null for <= 1080p
        assertEquals(1920 to 1080, VideoEnhance.computeSurfaceCapDimensions(3840, 2160))
        assertEquals(1080 to 1920, VideoEnhance.computeSurfaceCapDimensions(1215, 2160))
        assertEquals(1920 to 1080, VideoEnhance.computeSurfaceCapDimensions(2560, 1440))
        assertEquals(null, VideoEnhance.computeSurfaceCapDimensions(1920, 1080))
        assertEquals(null, VideoEnhance.computeSurfaceCapDimensions(1080, 1920))
        assertEquals(null, VideoEnhance.computeSurfaceCapDimensions(1280, 720))

        // Single DynamicEnhanceEffect routing + DynamicEnhanceController volatile hot-swap + strict ZERO-COPY OFF
        assertTrue(VideoEnhance.buildVideoEffects(VideoEnhanceMode.OFF, ContentType.SHORT, 2).isEmpty())
        val controller = DynamicEnhanceController(VideoEnhanceMode.CAS, ContentType.SHORT)
        val effects = VideoEnhance.buildVideoEffects(controller, 2)
        assertEquals(listOf(DynamicEnhanceEffect::class.java), effects.map { it.javaClass })
        assertEquals(effects, VideoEnhance.buildVideoEffects(controller, 2))
        controller.update(VideoEnhanceMode.ULTRA, ContentType.COMIC)
        assertEquals(DynamicEnhanceController.State(VideoEnhanceMode.ULTRA, ContentType.COMIC), controller.current())
        assertEquals(1, VideoEnhance.buildVideoEffects(VideoEnhanceMode.CAS, ContentType.SHORT, 0).size)
        assertEquals(1, VideoEnhance.buildVideoEffects(VideoEnhanceMode.SGSR, ContentType.SHORT, 1).size)
        assertEquals(1, VideoEnhance.buildVideoEffects(VideoEnhanceMode.ULTRA, ContentType.SHORT, 2).size)
        assertEquals(1, VideoEnhance.buildVideoEffects(VideoEnhanceMode.ULTRA, ContentType.COMIC, 2).size)
    }

    @Test
    fun allFiveGlslShadersSatisfyPortableOpenGlEsContractsAndUniformBindings() {
        val es100Vert = VideoEnhance.VERTEX_SHADER_ES100
        val es300Vert = VideoEnhance.VERTEX_SHADER_ES300
        assertTrue(es100Vert.startsWith("#version 100"))
        assertTrue(es100Vert.contains("attribute vec4 aFramePosition;"))
        assertTrue(es100Vert.contains("varying vec2 vTexSamplingCoord;"))
        assertTrue(es300Vert.startsWith("#version 300 es"))
        assertTrue(es300Vert.contains("in vec4 aFramePosition;"))
        assertTrue(es300Vert.contains("out highp vec2 vTexSamplingCoord;"))

        data class ShaderSpec(
            val name: String,
            val code: String,
            val versionHeader: String,
            val requiredUniforms: List<String>,
        )

        val specs = listOf(
            ShaderSpec("CAS_ES100", VideoEnhance.CAS_FRAGMENT_ES100, "#version 100", listOf("uTexSampler", "uTexelSize", "uSharpness")),
            ShaderSpec("SGSR1_ES300", VideoEnhance.SGSR1_FRAGMENT_ES300, "#version 300 es", listOf("uTexSampler", "uViewportInfo", "uEdgeSharpness", "uEdgeThreshold")),
            ShaderSpec("FSR1_EASU_ES300", VideoEnhance.FSR1_EASU_FRAGMENT_ES300, "#version 300 es", listOf("uTexSampler", "uInputSizeInv")),
            ShaderSpec("FSR1_RCAS_ES300", VideoEnhance.FSR1_RCAS_FRAGMENT_ES300, "#version 300 es", listOf("uTexSampler", "uTexelSize", "uSharpness")),
            ShaderSpec("ANIME4K_COMIC_ES300", VideoEnhance.ANIME4K_COMIC_DEBLUR_FRAGMENT_ES300, "#version 300 es", listOf("uTexSampler", "uTexelSize", "uStrength")),
        )

        for (spec in specs) {
            assertTrue("${spec.name} must start with ${spec.versionHeader}", spec.code.startsWith(spec.versionHeader))
            assertTrue("${spec.name} must declare precision mediump float for Mali FP16 ALU", spec.code.contains("precision mediump float;"))
            assertFalse("${spec.name} must NOT use GLES 3.1 textureGather", spec.code.contains("textureGather"))
            assertTrue("${spec.name} must define void main()", spec.code.contains("void main()"))
            assertEquals("${spec.name} curly braces must be balanced", spec.code.count { it == '{' }, spec.code.count { it == '}' })
            assertEquals("${spec.name} parentheses must be balanced", spec.code.count { it == '(' }, spec.code.count { it == ')' })
            for (u in spec.requiredUniforms) {
                assertTrue("${spec.name} must declare uniform $u", Regex("""uniform\s+(?:(?:highp|mediump|lowp)\s+)?\w+\s+$u\s*;""").containsMatchIn(spec.code))
            }
            if (spec.versionHeader == "#version 300 es") {
                assertTrue("${spec.name} must declare out mediump vec4 fragColor", spec.code.contains("out mediump vec4 fragColor;"))
                assertFalse("${spec.name} ES300 must use texture() not texture2D()", spec.code.contains("texture2D("))
            } else {
                assertTrue("${spec.name} ES100 must write gl_FragColor", spec.code.contains("gl_FragColor"))
            }
        }
    }

    @Test
    fun mainActivityEnforcesZeroCopyOffRuleCircuitBreakersMp4ExtractorAndLegalAttributions() {
        val gradle = File(kotlinTvDir(), "app/build.gradle.kts").readText()
        val notice = File(kotlinTvDir(), "NOTICE.md").readText()
        val mainSrc = readAppSource("MainActivity.kt")
        val enhanceSrc = readAppSource("VideoEnhance.kt")
        val gaplessSrc = readAppSource("GaplessPlayback.kt")
        val libSrc = readAppSource("Library.kt")

        assertTrue(
            "app/build.gradle.kts must depend on androidx.media3:media3-effect:1.11.2",
            gradle.contains("""implementation("androidx.media3:media3-effect:1.11.2")"""),
        )
        assertTrue(
            "NOTICE.md must credit FidelityFX CAS, FSR 1.0, Snapdragon GSR 1, Anime4K, and Media3 Effect",
            notice.contains("FidelityFX-CAS") &&
                notice.contains("FidelityFX-FSR") &&
                notice.contains("snapdragon-gsr") &&
                notice.contains("Anime4K") &&
                notice.contains("media3-effect"),
        )
        val drawFrameIdx = enhanceSrc.indexOf("override fun drawFrame(")
        val releaseIdx = enhanceSrc.indexOf("override fun release()", drawFrameIdx)
        val drawFrameBody = enhanceSrc.substring(drawFrameIdx, releaseIdx)
        assertTrue(
            "VideoEnhance must use single DynamicEnhanceShaderProgram with shouldClearTextureBuffer()=false, raw GLES20 zero-glGetError drawFrame, API 31+ default AUTO, GLES3 guard, and EGL14.eglReleaseThread()",
            enhanceSrc.contains("GlUtil.getContextMajorVersion() >= 3L") &&
                enhanceSrc.contains("override fun shouldClearTextureBuffer(): Boolean = false") &&
                enhanceSrc.contains("GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)") &&
                enhanceSrc.contains("AUTO -> Unit") &&
                enhanceSrc.contains("EGL14.eglReleaseThread()") &&
                !enhanceSrc.contains("eglTerminate(") &&
                !enhanceSrc.contains("GlProgram(") &&
                !drawFrameBody.contains("checkGlError") &&
                !drawFrameBody.contains("glGetError") &&
                !enhanceSrc.contains("experimentalSetEnableMediaCodecVideoRendererPrewarming") &&
                !mainSrc.contains("experimentalSetEnableMediaCodecVideoRendererPrewarming"),
        )
        assertTrue(
            "SGSR1 shader must use bilL reference + positive weight guard (no meanL / abs(aWY.x) edge inversion), and RCAS must include center pixel e in mn4/mx4",
            VideoEnhance.SGSR1_FRAGMENT_ES300.contains("mediump float bilL = lumaOf(bilinear);") &&
                VideoEnhance.SGSR1_FRAGMENT_ES300.contains("mediump float edgeGain = clamp(0.18 * uEdgeSharpness, 0.0, 0.36);") &&
                VideoEnhance.SGSR1_FRAGMENT_ES300.contains("aWY.x > 0.0001 ? clamp(aWY.y / aWY.x, minL, maxL) : bilL;") &&
                !VideoEnhance.SGSR1_FRAGMENT_ES300.contains("meanL") &&
                !VideoEnhance.SGSR1_FRAGMENT_ES300.contains("abs(aWY.x)") &&
                VideoEnhance.FSR1_RCAS_FRAGMENT_ES300.contains("mediump vec3 mn4 = min(min(min(b, d), min(f, h)), e);") &&
                VideoEnhance.FSR1_RCAS_FRAGMENT_ES300.contains("mediump vec3 mx4 = max(max(max(b, d), max(f, h)), e);"),
        )
        assertFalse(
            "CRITICAL ZERO-COPY OFF RULE: MainActivity must NEVER call setVideoEffects(emptyList())",
            mainSrc.contains("setVideoEffects(emptyList())"),
        )
        assertTrue(
            "MainActivity must cap 4K SurfaceView before attach, reuse RemoteVideo on OFF<->ON rebuild without refetch, hot-swap ON<->ON via activeEnhanceController without setVideoEffects, enforce 3s watchdog grace, handle 7000/7001 & 2nd-stage fallback, and restore MP4+fMP4 extractors",
            mainSrc.contains("if(activeEnhance!=VideoEnhanceMode.OFF)") &&
                mainSrc.contains("syncEnhanceSurfaceCap(playerView,activeEnhance!=VideoEnhanceMode.OFF)") &&
                mainSrc.contains("if(effects.isNotEmpty()) created.setVideoEffects(effects)") &&
                mainSrc.contains("activeEnhanceController?.update(") &&
                mainSrc.contains("reusableRemote.detachStreamForReuseAsync(io)") &&
                mainSrc.contains("if(now<enhanceWatchdogGraceUntilMs) return") &&
                mainSrc.contains("NavTab.CATEGORY -> if(categoryLibrary==CategoryLibrary.COMIC) ContentType.COMIC else ContentType.SHORT") &&
                mainSrc.contains("NavTab.RANKING -> if(selectedRankBoard.group==RankGroup.COMIC) ContentType.COMIC else ContentType.SHORT") &&
                mainSrc.contains("problem.errorCode==7000 || problem.errorCode==7001") &&
                mainSrc.contains("decoderFallbackSoftware=true") &&
                mainSrc.contains("onDroppedVideoFrames(") &&
                mainSrc.contains("GaplessPlayback.createExtractorsFactory()") &&
                gaplessSrc.contains("Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED, Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA)") &&
                gaplessSrc.contains("FragmentedMp4Extractor(") &&
                gaplessSrc.contains("FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA"),
        )
        assertTrue(
            "Library must store DecoderMode and VideoEnhanceMode in device-local SharedPreferences (never BackupData)",
            libSrc.contains("native-device-playback-v1") &&
                libSrc.contains("var decoderMode: DecoderMode") &&
                libSrc.contains("var videoEnhanceMode: VideoEnhanceMode"),
        )
    }

    @Test
    fun sgsr1MathProducesStrictlyPositiveWeightsAndMonotonicEdgeSharpeningWithoutInversion() {
        fun fastLanczos2(x: Double): Double {
            val wA = x - 4.0
            val wB = x * wA - wA
            return wB * (wA * wA)
        }

        fun evalSgsr1(
            sample: (Int, Int) -> Double,
            plx: Double,
            ply: Double,
            edgeSharpness: Double = 2.0,
        ): Pair<Double, Double> {
            val l00 = sample(0, 0)
            val l10 = sample(1, 0)
            val l01 = sample(0, 1)
            val l11 = sample(1, 1)
            val bilL = ((l00 * (1.0 - plx) + l10 * plx) * (1.0 - ply)) +
                ((l01 * (1.0 - plx) + l11 * plx) * ply)
            val minL = minOf(l00, l10, l01, l11)
            val maxL = maxOf(l00, l10, l01, l11)
            val invRange = 1.0 / maxOf(maxL - minL, 0.0001)
            val edgeGain = (0.18 * edgeSharpness).coerceIn(0.0, 0.36)
            val taps = listOf(
                Triple(-plx, -ply, l00),
                Triple(1.0 - plx, -ply, l10),
                Triple(-plx, 1.0 - ply, l01),
                Triple(1.0 - plx, 1.0 - ply, l11),
                Triple(-1.0 - plx, -ply, sample(-1, 0)),
                Triple(-1.0 - plx, 1.0 - ply, sample(-1, 1)),
                Triple(2.0 - plx, -ply, sample(2, 0)),
                Triple(2.0 - plx, 1.0 - ply, sample(2, 1)),
                Triple(-plx, -1.0 - ply, sample(0, -1)),
                Triple(1.0 - plx, -1.0 - ply, sample(1, -1)),
                Triple(-plx, 2.0 - ply, sample(0, 2)),
                Triple(1.0 - plx, 2.0 - ply, sample(1, 2)),
            )
            var sumW = 0.0
            var sumWL = 0.0
            for ((dx, dy, l) in taps) {
                val lumaTerm = (kotlin.math.abs(l - bilL) * invRange * edgeGain).coerceIn(0.0, 0.36)
                val x = minOf((dx * dx + dy * dy) * 0.55 + lumaTerm, 4.0)
                val w = fastLanczos2(x)
                sumW += w
                sumWL += w * l
            }
            val targetL = if (sumW > 0.0001) (sumWL / sumW).coerceIn(minL, maxL) else bilL
            return sumW to targetL
        }

        // 1. Vertical step edge: 0 on x <= 0, 1 on x >= 1
        val vertical: (Int, Int) -> Double = { x, _ -> if (x <= 0) 0.0 else 1.0 }
        val xs = listOf(0.05, 0.25, 0.45, 0.55, 0.75, 0.95)
        for (sharpness in listOf(1.75, 2.0)) {
            var prev = -1.0
            for (px in xs) {
                val (sumW, out) = evalSgsr1(vertical, px, 0.5, sharpness)
                assertTrue("Vertical sumW must stay strictly positive (got $sumW at px=$px)", sumW > 20.0)
                assertTrue("Vertical edge must stay monotonic (prev=$prev, out=$out at px=$px)", out >= prev - 1e-9)
                prev = out
            }
            val (_, darkSide) = evalSgsr1(vertical, 0.45, 0.5, sharpness)
            val (_, brightSide) = evalSgsr1(vertical, 0.55, 0.5, sharpness)
            assertTrue("Dark side of vertical step must sharpen darker than bilinear 0.45 (got $darkSide)", darkSide < 0.45)
            assertTrue("Bright side of vertical step must sharpen brighter than bilinear 0.55 (got $brightSide)", brightSide > 0.55)
        }

        // 2. Diagonal step edge: 0 where x + y <= 1, 1 where x + y >= 2
        val diagonal: (Int, Int) -> Double = { x, y -> if (x + y <= 1) 0.0 else 1.0 }
        val (diagW0, diagDark) = evalSgsr1(diagonal, 0.05, 0.05, 2.0)
        val (diagW1, diagMid) = evalSgsr1(diagonal, 0.50, 0.50, 2.0)
        val (diagW2, diagBright) = evalSgsr1(diagonal, 0.95, 0.95, 2.0)
        assertTrue("Diagonal sumW must stay strictly positive ($diagW0, $diagW1, $diagW2)", diagW0 > 20.0 && diagW1 > 20.0 && diagW2 > 20.0)
        assertTrue("Diagonal dark corner must NOT invert to white (got $diagDark)", diagDark < 0.10)
        assertTrue("Diagonal bright corner must stay bright (got $diagBright)", diagBright > 0.90)
        assertTrue("Diagonal profile must be monotonic ($diagDark <= $diagMid <= $diagBright)", diagDark <= diagMid && diagMid <= diagBright)
    }
}
