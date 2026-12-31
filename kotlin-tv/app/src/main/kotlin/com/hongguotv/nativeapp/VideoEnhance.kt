// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.ActivityManager
import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import androidx.media3.common.Effect
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.hongguotv.core.ContentType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Honest device-local decoder strategy for Android TV Media3 1.11.2.
 * Upstream streams are HEVC (bytevc1/h265), so this controls real MediaCodec execution
 * rather than exposing a nonexistent codec toggle.
 */
enum class DecoderMode(val storedValue: String, val label: String, val desc: String) {
    AUTO("auto", "自动硬解", "默认硬件解码，异常时自动回退兼容模式"),
    HARDWARE_ASYNC("hardware_async", "异步性能硬解", "优先硬件解码并开启异步队列，缓解老旧盒子掉帧"),
    SOFTWARE_COMPAT("software_compat", "兼容软解", "优先软件解码，修复部分电视硬解花屏或报错"),
    ;

    companion object {
        fun fromStored(raw: String?): DecoderMode =
            entries.firstOrNull { it.storedValue == raw } ?: AUTO

        @androidx.annotation.OptIn(UnstableApi::class)
        fun configureRenderersFactory(
            context: Context,
            mode: DecoderMode,
            forceSoftwareFallback: Boolean = false,
        ): DefaultRenderersFactory =
            GaplessPlayback.createRenderersFactory(context, mode, forceSoftwareFallback)

        @androidx.annotation.OptIn(UnstableApi::class)
        internal fun applyToRenderersFactory(
            factory: DefaultRenderersFactory,
            mode: DecoderMode,
            forceSoftwareFallback: Boolean = false,
        ): DefaultRenderersFactory {
            val effective = if (forceSoftwareFallback) SOFTWARE_COMPAT else mode
            factory.setEnableDecoderFallback(true)
            when (effective) {
                AUTO -> Unit
                HARDWARE_ASYNC -> {
                    factory.forceEnableMediaCodecAsynchronousQueueing()
                    factory.setMediaCodecSelector(HardwareFirstCodecSelector)
                }
                SOFTWARE_COMPAT -> {
                    factory.setMediaCodecSelector(MediaCodecSelector.PREFER_SOFTWARE)
                }
            }
            return factory
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private object HardwareFirstCodecSelector : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ) = MediaCodecSelector.DEFAULT
        .getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        .sortedBy { info ->
            when {
                info.hardwareAccelerated -> 0
                !info.softwareOnly -> 1
                else -> 2
            }
        }
}

/**
 * Content-aware GPU secondary clarity enhancement modes (default OFF -> strict zero-copy bypass).
 */
enum class VideoEnhanceMode(
    val storedValue: String,
    val label: String,
    val shortLabel: String,
    val desc: String,
    val minTier: Int,
) {
    OFF("off", "关闭 · 原画直出", "原画", "零 GPU 拷贝直出，最省电最稳定", 0),
    CAS("cas", "标准清晰 · CAS", "CAS清晰", "FidelityFX CAS 自适应锐化，全机型流畅", 0),
    SGSR("sgsr", "智能超分 · SGSR", "SGSR超分", "Snapdragon GSR 边缘导向超分（中高端电视）", 1),
    ULTRA("ultra", "旗舰超清 · FSR/漫剧", "旗舰超清", "短剧 FSR 1.0 超分 / 漫剧线条去模糊（旗舰电视）", 2),
    ;

    companion object {
        fun fromStored(raw: String?): VideoEnhanceMode =
            entries.firstOrNull { it.storedValue == raw } ?: OFF

        fun effectiveFor(requested: VideoEnhanceMode, deviceTier: Int): VideoEnhanceMode {
            if (requested == OFF) return OFF
            val clampedTier = deviceTier.coerceIn(0, 2)
            return entries
                .filter { it.ordinal <= requested.ordinal && it.minTier <= clampedTier }
                .maxByOrNull { it.ordinal }
                ?: OFF
        }

        fun stepDown(current: VideoEnhanceMode): VideoEnhanceMode = when (current) {
            ULTRA -> SGSR
            SGSR -> CAS
            CAS -> OFF
            OFF -> OFF
        }
    }
}

/**
 * Deterministic TV GPU/SoC capability tier classifier (Tier 0 / 1 / 2) with cached EGL probe.
 * Tier 2 strictly requires verified flagship GPUs + >= 3 GB RAM (no blind >= 4 GB promotion).
 */
object TvDeviceTier {
    private const val TWO_GB = 2L * 1024L * 1024L * 1024L
    private const val THREE_GB = 3L * 1024L * 1024L * 1024L
    private const val GLES_30 = 0x30000

    private val LOW_END_GPU_TOKENS = listOf(
        "mali-400", "mali-450", "mali-t720", "mali-t820", "mali-g31",
        "powervr ge83", "powervr rogue ge83", "ge8300", "ge8320",
        "swiftshader", "llvmpipe", "emulator",
    )
    private val HIGH_END_GPU_TOKENS = listOf(
        "mali-g610", "mali-g710", "mali-g715", "mali-g76", "mali-g77", "mali-g78",
        "immortalis", "adreno (tm) 6", "adreno (tm) 7", "adreno 6", "adreno 7",
        "tegra", "apple", "radeon", "geforce",
    )

    @Volatile private var cachedTier: Int? = null
    @Volatile private var cachedRenderer: String = ""

    fun classify(
        isLowRam: Boolean,
        totalMemBytes: Long,
        glEsVersion: Int,
        cpuCores: Int,
        glRenderer: String = "",
    ): Int {
        val rendererLower = glRenderer.lowercase()
        val knownLowEnd = rendererLower.isNotBlank() && LOW_END_GPU_TOKENS.any { rendererLower.contains(it) }
        if (isLowRam || totalMemBytes < TWO_GB || glEsVersion < GLES_30 || cpuCores < 4 || knownLowEnd) {
            return 0
        }
        val knownHighEnd = rendererLower.isNotBlank() && HIGH_END_GPU_TOKENS.any { rendererLower.contains(it) }
        if (totalMemBytes >= THREE_GB && knownHighEnd) {
            return 2
        }
        return 1
    }

    fun tierLabel(tier: Int): String = when (tier.coerceIn(0, 2)) {
        0 -> "基础性能（支持 CAS 标准清晰）"
        1 -> "中高端性能（支持 CAS / SGSR 智能超分）"
        else -> "旗舰性能（支持全部画质增强）"
    }

    fun currentTier(context: Context): Int {
        cachedTier?.let { return it }
        return computeAndCache(context, probeRenderer = false)
    }

    fun probeAsync(context: Context, executor: java.util.concurrent.Executor) {
        val app = context.applicationContext
        executor.execute {
            runCatching { computeAndCache(app, probeRenderer = true) }
        }
    }

    private fun computeAndCache(context: Context, probeRenderer: Boolean): Int {
        val am = context.applicationContext.getSystemService(ActivityManager::class.java)
        val isLowRam = am?.isLowRamDevice == true
        val memInfo = ActivityManager.MemoryInfo()
        val totalMem = if (am != null) {
            am.getMemoryInfo(memInfo)
            memInfo.totalMem
        } else 0L
        val glEs = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
        val cores = Runtime.getRuntime().availableProcessors()
        val renderer = if (probeRenderer) {
            val probed = queryGlRenderer()
            if (probed.isNotBlank()) cachedRenderer = probed
            cachedRenderer
        } else cachedRenderer
        return classify(isLowRam, totalMem, glEs, cores, renderer).also { cachedTier = it }
    }

    private fun queryGlRenderer(): String {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return ""
        val versions = IntArray(2)
        if (!EGL14.eglInitialize(display, versions, 0, versions, 1)) return ""
        var context = EGL14.EGL_NO_CONTEXT
        var surface = EGL14.EGL_NO_SURFACE
        return try {
            val configAttrs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, num, 0) || num[0] <= 0) return ""
            val config = configs[0] ?: return ""
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
            )
            if (context == EGL14.EGL_NO_CONTEXT) return ""
            surface = EGL14.eglCreatePbufferSurface(
                display, config,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
            )
            if (surface == EGL14.EGL_NO_SURFACE) return ""
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return ""
            GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
            if (surface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
            if (context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
            runCatching { EGL14.eglReleaseThread() }
        }
    }
}

/**
 * Lock-free volatile preset holder read on Media3's GL thread by [DynamicEnhanceShaderProgram].
 * Updating mode/contentType switches GL programs on the next frame (< 16 ms, 0 ms EOS drain, 0 FBO re-alloc).
 */
class DynamicEnhanceController(
    initialMode: VideoEnhanceMode,
    initialContentType: ContentType,
) {
    data class State(val mode: VideoEnhanceMode, val contentType: ContentType)

    @Volatile
    private var state: State = State(initialMode, initialContentType)

    fun current(): State = state

    fun update(mode: VideoEnhanceMode, contentType: ContentType) {
        val cur = state
        if (cur.mode != mode || cur.contentType != contentType) {
            state = State(mode, contentType)
        }
    }
}

/**
 * Pure OpenGL ES Mali-FP16 shader library & single-effect Media3 1.11.2 GlEffect factory.
 *
 * ZERO-COPY OFF RULE:
 * [buildVideoEffects] returns an empty list when effective mode is [VideoEnhanceMode.OFF].
 * Callers MUST NOT invoke `player.setVideoEffects(...)` when effective mode is OFF.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object VideoEnhance {
    internal const val MAX_OUTPUT_SHORT_EDGE = 1080
    internal const val MAX_OUTPUT_LONG_EDGE = 1920
    internal const val MAX_SURFACE_PIXELS = 1920L * 1080L

    internal fun computeUpscaleDimensions(inputWidth: Int, inputHeight: Int): Pair<Int, Int> {
        if (inputWidth <= 0 || inputHeight <= 0) return inputWidth.coerceAtLeast(1) to inputHeight.coerceAtLeast(1)
        val shortEdge = min(inputWidth, inputHeight)
        val longEdge = max(inputWidth, inputHeight)
        if (shortEdge >= MAX_OUTPUT_SHORT_EDGE || longEdge >= MAX_OUTPUT_LONG_EDGE) {
            return inputWidth to inputHeight
        }
        val scale = min(2.0, min(MAX_OUTPUT_SHORT_EDGE.toDouble() / shortEdge, MAX_OUTPUT_LONG_EDGE.toDouble() / longEdge))
        if (scale <= 1.02) return inputWidth to inputHeight
        val outW = (((inputWidth * scale).roundToInt() + 1) and 1.inv()).coerceAtLeast(inputWidth)
        val outH = (((inputHeight * scale).roundToInt() + 1) and 1.inv()).coerceAtLeast(inputHeight)
        return outW to outH
    }

    /**
     * Caps a 4K TV PlayerView SurfaceView to <= 2.07 MP (<= 1920 long edge) preserving aspect ratio
     * rounded to even pixels so HWC hardware scales 1080p -> 4K at 0% GPU cost.
     * Returns null when already <= 1080p.
     */
    internal fun computeSurfaceCapDimensions(viewW: Int, viewH: Int): Pair<Int, Int>? {
        if (viewW <= 0 || viewH <= 0) return null
        val area = viewW.toLong() * viewH.toLong()
        val longEdge = max(viewW, viewH)
        if (area <= MAX_SURFACE_PIXELS && longEdge <= MAX_OUTPUT_LONG_EDGE) return null
        val areaScale = sqrt(MAX_SURFACE_PIXELS.toDouble() / area.toDouble())
        val edgeScale = MAX_OUTPUT_LONG_EDGE.toDouble() / longEdge.toDouble()
        val scale = min(1.0, min(areaScale, edgeScale))
        val capW = (((viewW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)).coerceAtMost(viewW)
        val capH = (((viewH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)).coerceAtMost(viewH)
        return if (capW < viewW || capH < viewH) capW to capH else null
    }

    fun buildVideoEffects(
        controller: DynamicEnhanceController,
        deviceTier: Int,
    ): List<Effect> {
        val effective = VideoEnhanceMode.effectiveFor(controller.current().mode, deviceTier)
        if (effective == VideoEnhanceMode.OFF) return emptyList()
        return listOf(DynamicEnhanceEffect(controller, deviceTier.coerceIn(0, 2)))
    }

    fun buildVideoEffects(
        mode: VideoEnhanceMode,
        contentType: ContentType,
        deviceTier: Int,
    ): List<Effect> {
        val effective = VideoEnhanceMode.effectiveFor(mode, deviceTier)
        if (effective == VideoEnhanceMode.OFF) return emptyList()
        return buildVideoEffects(DynamicEnhanceController(effective, contentType), deviceTier)
    }

    internal const val VERTEX_SHADER_ES100 = """#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

    internal const val VERTEX_SHADER_ES300 = """#version 300 es
in vec4 aFramePosition;
out highp vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

    internal const val PASSTHROUGH_FRAGMENT_ES100 = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
void main() {
  gl_FragColor = vec4(texture2D(uTexSampler, vTexSamplingCoord).rgb, 1.0);
}
"""

    /**
     * Pass 1 (CAS — MIT, GPUOpen-Effects/FidelityFX-CAS):
     * Mali-FP16 tuned 5-tap cross Contrast Adaptive Sharpening (1 scalar sqrt on luma, 0 linear/gamma roundtrips).
     */
    internal const val CAS_FRAGMENT_ES100 = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uTexelSize;
uniform mediump float uSharpness;
varying vec2 vTexSamplingCoord;

mediump float casLuma(mediump vec3 c) {
  return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
  vec2 uv = vTexSamplingCoord;
  mediump vec3 b = texture2D(uTexSampler, uv + vec2(0.0, -uTexelSize.y)).rgb;
  mediump vec3 d = texture2D(uTexSampler, uv + vec2(-uTexelSize.x, 0.0)).rgb;
  mediump vec3 e = texture2D(uTexSampler, uv).rgb;
  mediump vec3 f = texture2D(uTexSampler, uv + vec2(uTexelSize.x, 0.0)).rgb;
  mediump vec3 h = texture2D(uTexSampler, uv + vec2(0.0, uTexelSize.y)).rgb;

  mediump float bL = casLuma(b);
  mediump float dL = casLuma(d);
  mediump float eL = casLuma(e);
  mediump float fL = casLuma(f);
  mediump float hL = casLuma(h);

  mediump float mnL = min(min(min(dL, eL), min(fL, bL)), hL);
  mediump float mxL = max(max(max(dL, eL), max(fL, bL)), hL);
  mediump float amp = sqrt(clamp(min(mnL, 1.0 - mxL) / max(mxL, 0.001), 0.0, 1.0));
  mediump float peak = -1.0 / mix(8.0, 5.0, clamp(uSharpness, 0.0, 1.0));
  mediump float w = amp * peak;
  mediump float rcpWeight = 1.0 / (1.0 + 4.0 * w);
  mediump vec3 outColor = clamp(((b + d + f + h) * w + e) * rcpWeight, 0.0, 1.0);
  gl_FragColor = vec4(outColor, 1.0);
}
"""

    /**
     * Pass 2 (SGSR 1 — BSD-3-Clause, SnapdragonGameStudios/snapdragon-gsr):
     * Mali-FP16 tuned 1-pass portable 12-tap edge-directed Lanczos2 spatial SR (only invoked when upscaling).
     */
    internal const val SGSR1_FRAGMENT_ES300 = """#version 300 es
precision mediump float;
uniform sampler2D uTexSampler;
uniform highp vec4 uViewportInfo;
uniform mediump float uEdgeSharpness;
uniform mediump float uEdgeThreshold;
in highp vec2 vTexSamplingCoord;
out mediump vec4 fragColor;

mediump float lumaOf(mediump vec3 c) {
  return dot(c, vec3(0.299, 0.587, 0.114));
}

mediump float fastLanczos2(mediump float x) {
  mediump float wA = x - 4.0;
  mediump float wB = x * wA - wA;
  wA *= wA;
  return wB * wA;
}

mediump vec2 weightY(mediump float dx, mediump float dy, mediump float l, mediump float bilL, mediump float invRange, mediump float edgeGain) {
  mediump float x = (dx * dx + dy * dy) * 0.55 + clamp(abs(l - bilL) * invRange * edgeGain, 0.0, 0.36);
  mediump float w = fastLanczos2(min(x, 4.0));
  return vec2(w, w * l);
}

void main() {
  highp vec2 invSize = uViewportInfo.xy;
  highp vec2 inSize = uViewportInfo.zw;
  highp vec2 pp = vTexSamplingCoord * inSize - 0.5;
  highp vec2 fp = floor(pp);
  mediump vec2 pl = pp - fp;
  highp vec2 baseUv = (fp + 0.5) * invSize;

  mediump vec3 c00 = texture(uTexSampler, baseUv).rgb;
  mediump vec3 c10 = texture(uTexSampler, baseUv + vec2(invSize.x, 0.0)).rgb;
  mediump vec3 c01 = texture(uTexSampler, baseUv + vec2(0.0, invSize.y)).rgb;
  mediump vec3 c11 = texture(uTexSampler, baseUv + invSize).rgb;

  mediump float l00 = lumaOf(c00);
  mediump float l10 = lumaOf(c10);
  mediump float l01 = lumaOf(c01);
  mediump float l11 = lumaOf(c11);

  mediump float edgeVote = abs(l00 - l11) + abs(l10 - l01);
  mediump vec3 bilinear = mix(mix(c00, c10, pl.x), mix(c01, c11, pl.x), pl.y);
  if (edgeVote < uEdgeThreshold) {
    fragColor = vec4(bilinear, 1.0);
    return;
  }

  mediump float lm10 = lumaOf(texture(uTexSampler, baseUv + vec2(-invSize.x, 0.0)).rgb);
  mediump float lm11 = lumaOf(texture(uTexSampler, baseUv + vec2(-invSize.x, invSize.y)).rgb);
  mediump float l20  = lumaOf(texture(uTexSampler, baseUv + vec2(2.0 * invSize.x, 0.0)).rgb);
  mediump float l21  = lumaOf(texture(uTexSampler, baseUv + vec2(2.0 * invSize.x, invSize.y)).rgb);
  mediump float l0m1 = lumaOf(texture(uTexSampler, baseUv + vec2(0.0, -invSize.y)).rgb);
  mediump float l1m1 = lumaOf(texture(uTexSampler, baseUv + vec2(invSize.x, -invSize.y)).rgb);
  mediump float l02  = lumaOf(texture(uTexSampler, baseUv + vec2(0.0, 2.0 * invSize.y)).rgb);
  mediump float l12  = lumaOf(texture(uTexSampler, baseUv + vec2(invSize.x, 2.0 * invSize.y)).rgb);

  mediump float bilL = lumaOf(bilinear);
  mediump float minL = min(min(l00, l10), min(l01, l11));
  mediump float maxL = max(max(l00, l10), max(l01, l11));
  mediump float invRange = 1.0 / max(maxL - minL, 0.001);
  mediump float edgeGain = clamp(0.18 * uEdgeSharpness, 0.0, 0.36);

  mediump vec2 aWY = vec2(0.0);
  aWY += weightY(-pl.x,       -pl.y,       l00,  bilL, invRange, edgeGain);
  aWY += weightY(1.0 - pl.x,  -pl.y,       l10,  bilL, invRange, edgeGain);
  aWY += weightY(-pl.x,       1.0 - pl.y,  l01,  bilL, invRange, edgeGain);
  aWY += weightY(1.0 - pl.x,  1.0 - pl.y,  l11,  bilL, invRange, edgeGain);
  aWY += weightY(-1.0 - pl.x, -pl.y,       lm10, bilL, invRange, edgeGain);
  aWY += weightY(-1.0 - pl.x, 1.0 - pl.y,  lm11, bilL, invRange, edgeGain);
  aWY += weightY(2.0 - pl.x,  -pl.y,       l20,  bilL, invRange, edgeGain);
  aWY += weightY(2.0 - pl.x,  1.0 - pl.y,  l21,  bilL, invRange, edgeGain);
  aWY += weightY(-pl.x,       -1.0 - pl.y, l0m1, bilL, invRange, edgeGain);
  aWY += weightY(1.0 - pl.x,  -1.0 - pl.y, l1m1, bilL, invRange, edgeGain);
  aWY += weightY(-pl.x,       2.0 - pl.y,  l02,  bilL, invRange, edgeGain);
  aWY += weightY(1.0 - pl.x,  2.0 - pl.y,  l12,  bilL, invRange, edgeGain);

  mediump float targetL = aWY.x > 0.0001 ? clamp(aWY.y / aWY.x, minL, maxL) : bilL;
  mediump float deltaL = targetL - bilL;
  mediump vec3 minC = min(min(c00, c10), min(c01, c11));
  mediump vec3 maxC = max(max(c00, c10), max(c01, c11));
  mediump vec3 outColor = clamp(bilinear + vec3(deltaL), minC, maxC);
  fragColor = vec4(outColor, 1.0);
}
"""

    /**
     * Pass 3 (FSR 1.0 EASU — MIT, GPUOpen-Effects/FidelityFX-FSR):
     * Mali-FP16 tuned 12-tap directional elliptical Lanczos spatial upscaler (invoked only when upscaling).
     */
    internal const val FSR1_EASU_FRAGMENT_ES300 = """#version 300 es
precision mediump float;
uniform sampler2D uTexSampler;
uniform highp vec4 uInputSizeInv;
in highp vec2 vTexSamplingCoord;
out mediump vec4 fragColor;

mediump float fsrLuma(mediump vec3 c) {
  return 0.5 * c.g + 0.25 * (c.r + c.b);
}

void fsrEasuSet(
    inout mediump vec2 dir, inout mediump float len, mediump vec2 pp, bool biS, bool biT, bool biU, bool biV,
    mediump float lA, mediump float lB, mediump float lC, mediump float lD, mediump float lE) {
  mediump float w = 0.0;
  if (biS) w = (1.0 - pp.x) * (1.0 - pp.y);
  if (biT) w = pp.x * (1.0 - pp.y);
  if (biU) w = (1.0 - pp.x) * pp.y;
  if (biV) w = pp.x * pp.y;
  mediump float dc = lD - lC;
  mediump float cb = lC - lB;
  mediump float lenX = max(abs(dc), abs(cb));
  lenX = lenX > 0.001 ? 1.0 / lenX : 0.0;
  mediump float dirX = lD - lB;
  dir.x += dirX * w;
  lenX = clamp(abs(dirX) * lenX, 0.0, 1.0);
  lenX *= lenX;
  len += lenX * w;

  mediump float ec = lE - lC;
  mediump float ca = lC - lA;
  mediump float lenY = max(abs(ec), abs(ca));
  lenY = lenY > 0.001 ? 1.0 / lenY : 0.0;
  mediump float dirY = lE - lA;
  dir.y += dirY * w;
  lenY = clamp(abs(dirY) * lenY, 0.0, 1.0);
  lenY *= lenY;
  len += lenY * w;
}

void fsrEasuTap(
    inout mediump vec3 aC, inout mediump float aW, mediump vec2 off, mediump vec2 dir, mediump vec2 len,
    mediump float lob, mediump float clp, mediump vec3 c) {
  mediump vec2 v;
  v.x = (off.x * dir.x) + (off.y * dir.y);
  v.y = (off.x * -dir.y) + (off.y * dir.x);
  v *= len;
  mediump float d2 = min(dot(v, v), clp);
  mediump float wB = 0.4 * d2 - 1.0;
  mediump float wA = lob * d2 - 1.0;
  wB *= wB;
  wA *= wA;
  wB = 1.5625 * wB - 0.5625;
  mediump float w = wB * wA;
  aC += c * w;
  aW += w;
}

void main() {
  highp vec2 inSize = uInputSizeInv.xy;
  highp vec2 invSize = uInputSizeInv.zw;
  highp vec2 ppFull = vTexSamplingCoord * inSize - 0.5;
  highp vec2 fp = floor(ppFull);
  mediump vec2 pp = ppFull - fp;
  highp vec2 uv = (fp + 0.5) * invSize;

  mediump vec3 b = texture(uTexSampler, uv + vec2(0.0, -invSize.y)).rgb;
  mediump vec3 c = texture(uTexSampler, uv + vec2(invSize.x, -invSize.y)).rgb;
  mediump vec3 e = texture(uTexSampler, uv + vec2(-invSize.x, 0.0)).rgb;
  mediump vec3 f = texture(uTexSampler, uv).rgb;
  mediump vec3 g = texture(uTexSampler, uv + vec2(invSize.x, 0.0)).rgb;
  mediump vec3 h = texture(uTexSampler, uv + vec2(2.0 * invSize.x, 0.0)).rgb;
  mediump vec3 i = texture(uTexSampler, uv + vec2(-invSize.x, invSize.y)).rgb;
  mediump vec3 j = texture(uTexSampler, uv + vec2(0.0, invSize.y)).rgb;
  mediump vec3 k = texture(uTexSampler, uv + invSize).rgb;
  mediump vec3 l = texture(uTexSampler, uv + vec2(2.0 * invSize.x, invSize.y)).rgb;
  mediump vec3 n = texture(uTexSampler, uv + vec2(0.0, 2.0 * invSize.y)).rgb;
  mediump vec3 o = texture(uTexSampler, uv + vec2(invSize.x, 2.0 * invSize.y)).rgb;

  mediump float bL = fsrLuma(b); mediump float cL = fsrLuma(c);
  mediump float eL = fsrLuma(e); mediump float fL = fsrLuma(f); mediump float gL = fsrLuma(g); mediump float hL = fsrLuma(h);
  mediump float iL = fsrLuma(i); mediump float jL = fsrLuma(j); mediump float kL = fsrLuma(k); mediump float lL = fsrLuma(l);
  mediump float nL = fsrLuma(n); mediump float oL = fsrLuma(o);

  mediump vec2 dir = vec2(0.0);
  mediump float len = 0.0;
  fsrEasuSet(dir, len, pp, true,  false, false, false, bL, eL, fL, gL, jL);
  fsrEasuSet(dir, len, pp, false, true,  false, false, cL, fL, gL, hL, kL);
  fsrEasuSet(dir, len, pp, false, false, true,  false, fL, iL, jL, kL, nL);
  fsrEasuSet(dir, len, pp, false, false, false, true,  gL, jL, kL, lL, oL);

  mediump float dirR = dot(dir, dir);
  bool zro = dirR < 0.0001;
  dir = zro ? vec2(1.0, 0.0) : dir * inversesqrt(dirR);

  len *= 0.5;
  len *= len;
  mediump float stretch = dot(dir, dir) / max(abs(dir.x), abs(dir.y));
  mediump vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
  mediump float lob = 0.5 + (0.21 - 0.5) * len;
  mediump float clp = 1.0 / lob;

  mediump vec3 aC = vec3(0.0);
  mediump float aW = 0.0;
  fsrEasuTap(aC, aW, vec2( 0.0, -1.0) - pp, dir, len2, lob, clp, b);
  fsrEasuTap(aC, aW, vec2( 1.0, -1.0) - pp, dir, len2, lob, clp, c);
  fsrEasuTap(aC, aW, vec2(-1.0,  0.0) - pp, dir, len2, lob, clp, e);
  fsrEasuTap(aC, aW, vec2( 0.0,  0.0) - pp, dir, len2, lob, clp, f);
  fsrEasuTap(aC, aW, vec2( 1.0,  0.0) - pp, dir, len2, lob, clp, g);
  fsrEasuTap(aC, aW, vec2( 2.0,  0.0) - pp, dir, len2, lob, clp, h);
  fsrEasuTap(aC, aW, vec2(-1.0,  1.0) - pp, dir, len2, lob, clp, i);
  fsrEasuTap(aC, aW, vec2( 0.0,  1.0) - pp, dir, len2, lob, clp, j);
  fsrEasuTap(aC, aW, vec2( 1.0,  1.0) - pp, dir, len2, lob, clp, k);
  fsrEasuTap(aC, aW, vec2( 2.0,  1.0) - pp, dir, len2, lob, clp, l);
  fsrEasuTap(aC, aW, vec2( 0.0,  2.0) - pp, dir, len2, lob, clp, n);
  fsrEasuTap(aC, aW, vec2( 1.0,  2.0) - pp, dir, len2, lob, clp, o);

  mediump vec3 min4 = min(min(f, g), min(j, k));
  mediump vec3 max4 = max(max(f, g), max(j, k));
  mediump vec3 outColor = clamp(aC / max(aW, 0.001), min4, max4);
  fragColor = vec4(outColor, 1.0);
}
"""

    /**
     * Pass 4 (FSR 1.0 RCAS — MIT, GPUOpen-Effects/FidelityFX-FSR):
     * Mali-FP16 tuned 5-tap Robust Contrast Adaptive Sharpening with center-inclusive anti-ringing.
     */
    internal const val FSR1_RCAS_FRAGMENT_ES300 = """#version 300 es
precision mediump float;
uniform sampler2D uTexSampler;
uniform highp vec2 uTexelSize;
uniform mediump float uSharpness;
in highp vec2 vTexSamplingCoord;
out mediump vec4 fragColor;

mediump float rcasLuma(mediump vec3 c) {
  return 0.5 * c.g + 0.25 * (c.r + c.b);
}

void main() {
  highp vec2 uv = vTexSamplingCoord;
  mediump vec3 b = texture(uTexSampler, uv + vec2(0.0, -uTexelSize.y)).rgb;
  mediump vec3 d = texture(uTexSampler, uv + vec2(-uTexelSize.x, 0.0)).rgb;
  mediump vec3 e = texture(uTexSampler, uv).rgb;
  mediump vec3 f = texture(uTexSampler, uv + vec2(uTexelSize.x, 0.0)).rgb;
  mediump vec3 h = texture(uTexSampler, uv + vec2(0.0, uTexelSize.y)).rgb;

  mediump float bL = rcasLuma(b);
  mediump float dL = rcasLuma(d);
  mediump float eL = rcasLuma(e);
  mediump float fL = rcasLuma(f);
  mediump float hL = rcasLuma(h);

  mediump float nz = 0.25 * (bL + dL + fL + hL) - eL;
  mediump float rangeL = max(max(max(bL, dL), max(eL, max(fL, hL))) - min(min(bL, dL), min(eL, min(fL, hL))), 0.001);
  nz = clamp(abs(nz) / rangeL, 0.0, 1.0);
  nz = -0.5 * nz + 1.0;

  mediump vec3 mn4 = min(min(min(b, d), min(f, h)), e);
  mediump vec3 mx4 = max(max(max(b, d), max(f, h)), e);
  mediump vec3 hitMin = mn4 / max(4.0 * mx4, vec3(0.001));
  mediump vec3 hitMax = (1.0 - mx4) / min(4.0 * mn4 - 4.0, vec3(-0.001));
  mediump vec3 lobeRGB = max(-hitMin, hitMax);
  mediump float lobe = max(-0.1875, min(max(lobeRGB.r, max(lobeRGB.g, lobeRGB.b)), 0.0));
  mediump float con = exp2(-mix(1.2, 0.2, clamp(uSharpness, 0.0, 1.0)));
  lobe *= con * nz;

  mediump vec3 outColor = clamp((lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0), 0.0, 1.0);
  fragColor = vec4(outColor, 1.0);
}
"""

    /**
     * Pass 5 (Anime4K Comic Deblur — MIT, bloc97/Anime4K):
     * Mali-FP16 single-pass fused Clamped-DoG contour deblur + min/max-clamped micro-detail sharpen for 漫剧.
     */
    internal const val ANIME4K_COMIC_DEBLUR_FRAGMENT_ES300 = """#version 300 es
precision mediump float;
uniform sampler2D uTexSampler;
uniform highp vec2 uTexelSize;
uniform mediump float uStrength;
in highp vec2 vTexSamplingCoord;
out mediump vec4 fragColor;

mediump float comicLuma(mediump vec3 c) {
  return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

void main() {
  highp vec2 uv = vTexSamplingCoord;
  highp vec2 dx = vec2(uTexelSize.x, 0.0);
  highp vec2 dy = vec2(0.0, uTexelSize.y);

  mediump vec3 tl = texture(uTexSampler, uv - dx - dy).rgb;
  mediump vec3 tc = texture(uTexSampler, uv - dy).rgb;
  mediump vec3 tr = texture(uTexSampler, uv + dx - dy).rgb;
  mediump vec3 ml = texture(uTexSampler, uv - dx).rgb;
  mediump vec3 mc = texture(uTexSampler, uv).rgb;
  mediump vec3 mr = texture(uTexSampler, uv + dx).rgb;
  mediump vec3 bl = texture(uTexSampler, uv - dx + dy).rgb;
  mediump vec3 bc = texture(uTexSampler, uv + dy).rgb;
  mediump vec3 br = texture(uTexSampler, uv + dx + dy).rgb;

  mediump float lTL = comicLuma(tl); mediump float lTC = comicLuma(tc); mediump float lTR = comicLuma(tr);
  mediump float lML = comicLuma(ml); mediump float lMC = comicLuma(mc); mediump float lMR = comicLuma(mr);
  mediump float lBL = comicLuma(bl); mediump float lBC = comicLuma(bc); mediump float lBR = comicLuma(br);

  mediump float gx = (-lTL - 2.0 * lML - lBL) + (lTR + 2.0 * lMR + lBR);
  mediump float gy = (-lTL - 2.0 * lTC - lTR) + (lBL + 2.0 * lBC + lBR);
  mediump float grad = length(vec2(gx, gy));

  mediump float blurL = (lTL + lTR + lBL + lBR + 2.0 * (lTC + lML + lMR + lBC) + 4.0 * lMC) * 0.0625;
  mediump float dog = lMC - blurL;

  mediump vec3 minC = min(min(min(tl, tc), min(tr, ml)), min(min(mc, mr), min(bl, min(bc, br))));
  mediump vec3 maxC = max(max(max(tl, tc), max(tr, ml)), max(max(mc, mr), max(bl, max(bc, br))));

  mediump float edgeMask = smoothstep(0.04, 0.25, grad);
  mediump vec3 target = dog < 0.0 ? minC : maxC;
  mediump float blend = clamp(abs(dog) * 3.5 * uStrength * edgeMask, 0.0, 0.55);
  mediump vec3 deblurred = mix(mc, target, blend);

  // Fused gentle anti-ringing detail boost in the same pass (eliminates chained RCAS FBO pass).
  mediump vec3 crossAvg = 0.25 * (tc + ml + mr + bc);
  mediump vec3 boosted = deblurred + (deblurred - crossAvg) * (0.32 * clamp(uStrength, 0.0, 1.0));
  mediump vec3 clamped = clamp(boosted, minC, maxC);
  fragColor = vec4(clamped, 1.0);
}
"""
}

@androidx.annotation.OptIn(UnstableApi::class)
data class DynamicEnhanceEffect(
    val controller: DynamicEnhanceController,
    val deviceTier: Int,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        DynamicEnhanceShaderProgram(useHdr, controller, deviceTier)
}

@androidx.annotation.OptIn(UnstableApi::class)
private class DynamicEnhanceShaderProgram(
    useHdr: Boolean,
    private val controller: DynamicEnhanceController,
    private val deviceTier: Int,
) : BaseGlShaderProgram(useHdr, if (deviceTier <= 0) 1 else 2) {
    private companion object {
        const val PASS_PASSTHROUGH = 0
        const val PASS_CAS = 1
        const val PASS_SGSR = 2
        const val PASS_EASU = 3
        const val PASS_RCAS = 4
        const val PASS_COMIC = 5
        const val PASS_COUNT = 6

        const val SGSR_EDGE_THRESHOLD = 10f / 255f
    }

    private class CompiledPass(
        val programId: Int,
        val aFramePositionLoc: Int,
        val uTexSamplerLoc: Int,
        val uSizeLoc: Int,
        val uParam1Loc: Int,
        val uParam2Loc: Int,
    ) {
        var uploadedW: Int = -1
        var uploadedH: Int = -1
        var uploadedParam1: Float = Float.NaN
        var uploadedParam2: Float = Float.NaN
    }

    private val gles3: Boolean = try {
        GlUtil.getContextMajorVersion() >= 3L
    } catch (_: GlUtil.GlException) {
        false
    }

    private val quadCoords: FloatBuffer = ByteBuffer
        .allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 1f,
                    1f, -1f, 0f, 1f,
                    -1f, 1f, 0f, 1f,
                    1f, 1f, 0f, 1f,
                ),
            )
            position(0)
        }

    private val programs = arrayOfNulls<CompiledPass>(PASS_COUNT)
    private var inputWidth: Int = 1
    private var inputHeight: Int = 1
    private var isUpscaling: Boolean = false

    override fun shouldClearTextureBuffer(): Boolean = false

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        this.inputWidth = inputWidth.coerceAtLeast(1)
        this.inputHeight = inputHeight.coerceAtLeast(1)
        val (outW, outH) = if (deviceTier <= 0) {
            this.inputWidth to this.inputHeight
        } else {
            VideoEnhance.computeUpscaleDimensions(this.inputWidth, this.inputHeight)
        }
        isUpscaling = outW > this.inputWidth || outH > this.inputHeight
        return Size(outW, outH)
    }

    private fun compileShader(type: Int, glsl: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw VideoFrameProcessingException("glCreateShader failed for type=$type")
        GLES20.glShaderSource(shader, glsl)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw VideoFrameProcessingException("GLSL compile failed: $log")
        }
        return shader
    }

    private fun compilePass(passId: Int): CompiledPass {
        val (vertGlsl, fragGlsl, sizeUniform, p1Uniform, p2Uniform) = when (passId) {
            PASS_CAS -> ShaderDesc(
                VideoEnhance.VERTEX_SHADER_ES100,
                VideoEnhance.CAS_FRAGMENT_ES100,
                "uTexelSize",
                "uSharpness",
                null,
            )
            PASS_SGSR -> ShaderDesc(
                VideoEnhance.VERTEX_SHADER_ES300,
                VideoEnhance.SGSR1_FRAGMENT_ES300,
                "uViewportInfo",
                "uEdgeSharpness",
                "uEdgeThreshold",
            )
            PASS_EASU -> ShaderDesc(
                VideoEnhance.VERTEX_SHADER_ES300,
                VideoEnhance.FSR1_EASU_FRAGMENT_ES300,
                "uInputSizeInv",
                null,
                null,
            )
            PASS_RCAS -> ShaderDesc(
                VideoEnhance.VERTEX_SHADER_ES300,
                VideoEnhance.FSR1_RCAS_FRAGMENT_ES300,
                "uTexelSize",
                "uSharpness",
                null,
            )
            PASS_COMIC -> ShaderDesc(
                VideoEnhance.VERTEX_SHADER_ES300,
                VideoEnhance.ANIME4K_COMIC_DEBLUR_FRAGMENT_ES300,
                "uTexelSize",
                "uStrength",
                null,
            )
            else -> ShaderDesc(
                VideoEnhance.VERTEX_SHADER_ES100,
                VideoEnhance.PASSTHROUGH_FRAGMENT_ES100,
                null,
                null,
                null,
            )
        }
        var vs = 0
        var fs = 0
        var prog = 0
        try {
            vs = compileShader(GLES20.GL_VERTEX_SHADER, vertGlsl)
            fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragGlsl)
            prog = GLES20.glCreateProgram()
            if (prog == 0) throw VideoFrameProcessingException("glCreateProgram failed")
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] != GLES20.GL_TRUE) {
                val log = GLES20.glGetProgramInfoLog(prog)
                throw VideoFrameProcessingException("GLSL link failed: $log")
            }
            GLES20.glDeleteShader(vs); vs = 0
            GLES20.glDeleteShader(fs); fs = 0
            val aPos = GLES20.glGetAttribLocation(prog, "aFramePosition")
            val uTex = GLES20.glGetUniformLocation(prog, "uTexSampler")
            val uSize = sizeUniform?.let { GLES20.glGetUniformLocation(prog, it) } ?: -1
            val uP1 = p1Uniform?.let { GLES20.glGetUniformLocation(prog, it) } ?: -1
            val uP2 = p2Uniform?.let { GLES20.glGetUniformLocation(prog, it) } ?: -1
            GLES20.glUseProgram(prog)
            if (uTex >= 0) GLES20.glUniform1i(uTex, 0)
            GlUtil.checkGlError()
            return CompiledPass(prog, aPos, uTex, uSize, uP1, uP2)
        } catch (t: Throwable) {
            if (vs != 0) GLES20.glDeleteShader(vs)
            if (fs != 0) GLES20.glDeleteShader(fs)
            if (prog != 0) GLES20.glDeleteProgram(prog)
            if (t is VideoFrameProcessingException) throw t
            throw VideoFrameProcessingException(t)
        }
    }

    private data class ShaderDesc(
        val vert: String,
        val frag: String,
        val sizeUniform: String?,
        val param1Uniform: String?,
        val param2Uniform: String?,
    )

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val state = controller.current()
        val effective = VideoEnhanceMode.effectiveFor(state.mode, deviceTier)
        val comic = state.contentType == ContentType.COMIC
        val passId: Int
        var param1 = 0f
        var param2 = 0f
        when (effective) {
            VideoEnhanceMode.OFF -> {
                passId = PASS_PASSTHROUGH
            }
            VideoEnhanceMode.CAS -> {
                passId = PASS_CAS
                param1 = if (comic) 0.50f else 0.58f
            }
            VideoEnhanceMode.SGSR -> {
                if (gles3 && isUpscaling) {
                    passId = PASS_SGSR
                    param1 = if (comic) 1.75f else 2.0f
                    param2 = SGSR_EDGE_THRESHOLD
                } else if (gles3) {
                    passId = PASS_RCAS
                    param1 = if (comic) 0.50f else 0.62f
                } else {
                    passId = PASS_CAS
                    param1 = if (comic) 0.50f else 0.58f
                }
            }
            VideoEnhanceMode.ULTRA -> {
                if (comic) {
                    if (gles3) {
                        passId = PASS_COMIC
                        param1 = 0.62f
                    } else {
                        passId = PASS_CAS
                        param1 = 0.52f
                    }
                } else if (gles3 && isUpscaling) {
                    passId = PASS_EASU
                } else if (gles3) {
                    passId = PASS_RCAS
                    param1 = 0.72f
                } else {
                    passId = PASS_CAS
                    param1 = 0.62f
                }
            }
        }

        val pass = programs[passId] ?: compilePass(passId).also { programs[passId] = it }

        // Raw GLES20 draw path: zero per-frame error-poll stalls and zero FloatArray allocations.
        GLES20.glUseProgram(pass.programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        if (pass.uSizeLoc >= 0 && (pass.uploadedW != inputWidth || pass.uploadedH != inputHeight)) {
            when (passId) {
                PASS_SGSR -> GLES20.glUniform4f(
                    pass.uSizeLoc,
                    1f / inputWidth,
                    1f / inputHeight,
                    inputWidth.toFloat(),
                    inputHeight.toFloat(),
                )
                PASS_EASU -> GLES20.glUniform4f(
                    pass.uSizeLoc,
                    inputWidth.toFloat(),
                    inputHeight.toFloat(),
                    1f / inputWidth,
                    1f / inputHeight,
                )
                else -> GLES20.glUniform2f(pass.uSizeLoc, 1f / inputWidth, 1f / inputHeight)
            }
            pass.uploadedW = inputWidth
            pass.uploadedH = inputHeight
        }
        if (pass.uParam1Loc >= 0 && pass.uploadedParam1 != param1) {
            GLES20.glUniform1f(pass.uParam1Loc, param1)
            pass.uploadedParam1 = param1
        }
        if (pass.uParam2Loc >= 0 && pass.uploadedParam2 != param2) {
            GLES20.glUniform1f(pass.uParam2Loc, param2)
            pass.uploadedParam2 = param2
        }
        if (pass.aFramePositionLoc >= 0) {
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            quadCoords.position(0)
            GLES20.glEnableVertexAttribArray(pass.aFramePositionLoc)
            GLES20.glVertexAttribPointer(pass.aFramePositionLoc, 4, GLES20.GL_FLOAT, false, 0, quadCoords)
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (pass.aFramePositionLoc >= 0) {
            GLES20.glDisableVertexAttribArray(pass.aFramePositionLoc)
        }
    }

    override fun release() {
        super.release()
        for (i in programs.indices) {
            programs[i]?.let { pass ->
                GLES20.glDeleteProgram(pass.programId)
            }
            programs[i] = null
        }
    }
}
