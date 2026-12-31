// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.ActivityManager
import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import androidx.media3.common.Effect
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.hongguotv.core.ContentType
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
        ): DefaultRenderersFactory {
            val effective = if (forceSoftwareFallback) SOFTWARE_COMPAT else mode
            val factory = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
            when (effective) {
                AUTO -> if (Build.VERSION.SDK_INT >= 28) {
                    factory.forceEnableMediaCodecAsynchronousQueueing()
                }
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
 */
object TvDeviceTier {
    private const val TWO_GB = 2L * 1024L * 1024L * 1024L
    private const val THREE_GB = 3L * 1024L * 1024L * 1024L
    private const val FOUR_GB = 4L * 1024L * 1024L * 1024L
    private const val GLES_30 = 0x30000

    private val LOW_END_GPU_TOKENS = listOf(
        "mali-400", "mali-450", "mali-t720", "mali-t820", "mali-g31",
        "powervr ge83", "powervr rogue ge83", "ge8300", "ge8320",
        "swiftshader", "llvmpipe", "emulator",
    )
    private val HIGH_END_GPU_TOKENS = listOf(
        "mali-g57", "mali-g610", "mali-g710", "mali-g72", "mali-g76", "mali-g77", "mali-g78",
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
        if (totalMemBytes >= THREE_GB && (knownHighEnd || totalMemBytes >= FOUR_GB)) {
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
        val renderer = if (probeRenderer && cachedRenderer.isBlank()) {
            queryGlRenderer().also { if (it.isNotBlank()) cachedRenderer = it }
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
 * Pure OpenGL ES shader library & Media3 1.11.2 GlEffect factory.
 *
 * ZERO-COPY OFF RULE:
 * [buildVideoEffects] returns an empty list when effective mode is [VideoEnhanceMode.OFF].
 * Callers MUST NOT invoke `player.setVideoEffects(...)` when effective mode is OFF.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object VideoEnhance {
    internal const val MAX_OUTPUT_SHORT_EDGE = 1080
    internal const val MAX_OUTPUT_LONG_EDGE = 1920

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

    fun buildVideoEffects(
        mode: VideoEnhanceMode,
        contentType: ContentType,
        deviceTier: Int,
    ): List<Effect> {
        val effective = VideoEnhanceMode.effectiveFor(mode, deviceTier)
        return when (effective) {
            VideoEnhanceMode.OFF -> emptyList()
            VideoEnhanceMode.CAS -> listOf(
                FidelityFxCasEffect(
                    sharpness = if (contentType == ContentType.COMIC) 0.50f else 0.58f,
                    poolCapacity = if (deviceTier.coerceIn(0, 2) == 0) 1 else 2,
                ),
            )
            VideoEnhanceMode.SGSR -> listOf(
                SnapdragonGsrEffect(edgeSharpness = if (contentType == ContentType.COMIC) 1.75f else 2.0f),
            )
            VideoEnhanceMode.ULTRA -> when (contentType) {
                ContentType.SHORT -> listOf(
                    FidelityFxFsrEasuEffect(),
                    FidelityFxFsrRcasEffect(sharpness = 0.65f),
                )
                ContentType.COMIC -> listOf(
                    Anime4kComicDeblurEffect(strength = 0.62f),
                    FidelityFxFsrRcasEffect(sharpness = 0.45f),
                )
            }
        }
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
out vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

    /**
     * Pass 1 (CAS — MIT, GPUOpen-Effects/FidelityFX-CAS):
     * 5-tap cross Contrast Adaptive Sharpening in GLSL ES 1.00 with fast gamma2/sqrt approximation.
     */
    internal const val CAS_FRAGMENT_ES100 = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uTexelSize;
uniform float uSharpness;
varying vec2 vTexSamplingCoord;

vec3 toLinear(vec3 c) { return c * c; }
vec3 toGamma(vec3 c) { return sqrt(max(c, vec3(0.0))); }

void main() {
  vec2 uv = vTexSamplingCoord;
  vec3 b = toLinear(texture2D(uTexSampler, uv + vec2(0.0, -uTexelSize.y)).rgb);
  vec3 d = toLinear(texture2D(uTexSampler, uv + vec2(-uTexelSize.x, 0.0)).rgb);
  vec3 e = toLinear(texture2D(uTexSampler, uv).rgb);
  vec3 f = toLinear(texture2D(uTexSampler, uv + vec2(uTexelSize.x, 0.0)).rgb);
  vec3 h = toLinear(texture2D(uTexSampler, uv + vec2(0.0, uTexelSize.y)).rgb);

  vec3 mnRGB = min(min(min(d, e), min(f, b)), h);
  vec3 mxRGB = max(max(max(d, e), max(f, b)), h);
  vec3 rcpMRGB = 1.0 / max(mxRGB, vec3(0.0001));
  vec3 ampRGB = sqrt(clamp(min(mnRGB, 1.0 - mxRGB) * rcpMRGB, 0.0, 1.0));
  float peak = -1.0 / mix(8.0, 5.0, clamp(uSharpness, 0.0, 1.0));
  vec3 wRGB = ampRGB * peak;
  vec3 rcpWeightRGB = 1.0 / (1.0 + 4.0 * wRGB);
  vec3 outLin = clamp(((b + d + f + h) * wRGB + e) * rcpWeightRGB, 0.0, 1.0);
  gl_FragColor = vec4(toGamma(outLin), 1.0);
}
"""

    /**
     * Pass 2 (SGSR 1 — BSD-3-Clause, SnapdragonGameStudios/snapdragon-gsr):
     * 1-pass portable 12-tap texture() edge-directed Lanczos2 spatial SR with flat-region early-out.
     */
    internal const val SGSR1_FRAGMENT_ES300 = """#version 300 es
precision highp float;
uniform sampler2D uTexSampler;
uniform vec4 uViewportInfo;
uniform float uEdgeSharpness;
uniform float uEdgeThreshold;
in vec2 vTexSamplingCoord;
out vec4 fragColor;

float lumaOf(vec3 c) {
  return dot(c, vec3(0.299, 0.587, 0.114));
}

float fastLanczos2(float x) {
  float wA = x - 4.0;
  float wB = x * wA - wA;
  wA *= wA;
  return wB * wA;
}

vec2 weightY(float dx, float dy, float l, float bilL, float invRange, float edgeGain) {
  float x = (dx * dx + dy * dy) * 0.55 + clamp(abs(l - bilL) * invRange * edgeGain, 0.0, 0.36);
  float w = fastLanczos2(min(x, 4.0));
  return vec2(w, w * l);
}

void main() {
  vec2 invSize = uViewportInfo.xy;
  vec2 inSize = uViewportInfo.zw;
  vec2 pp = vTexSamplingCoord * inSize - 0.5;
  vec2 fp = floor(pp);
  vec2 pl = pp - fp;
  vec2 baseUv = (fp + 0.5) * invSize;

  vec3 c00 = texture(uTexSampler, baseUv).rgb;
  vec3 c10 = texture(uTexSampler, baseUv + vec2(invSize.x, 0.0)).rgb;
  vec3 c01 = texture(uTexSampler, baseUv + vec2(0.0, invSize.y)).rgb;
  vec3 c11 = texture(uTexSampler, baseUv + invSize).rgb;

  float l00 = lumaOf(c00);
  float l10 = lumaOf(c10);
  float l01 = lumaOf(c01);
  float l11 = lumaOf(c11);

  float edgeVote = abs(l00 - l11) + abs(l10 - l01);
  vec3 bilinear = mix(mix(c00, c10, pl.x), mix(c01, c11, pl.x), pl.y);
  if (edgeVote < uEdgeThreshold) {
    fragColor = vec4(bilinear, 1.0);
    return;
  }

  float lm10 = lumaOf(texture(uTexSampler, baseUv + vec2(-invSize.x, 0.0)).rgb);
  float lm11 = lumaOf(texture(uTexSampler, baseUv + vec2(-invSize.x, invSize.y)).rgb);
  float l20  = lumaOf(texture(uTexSampler, baseUv + vec2(2.0 * invSize.x, 0.0)).rgb);
  float l21  = lumaOf(texture(uTexSampler, baseUv + vec2(2.0 * invSize.x, invSize.y)).rgb);
  float l0m1 = lumaOf(texture(uTexSampler, baseUv + vec2(0.0, -invSize.y)).rgb);
  float l1m1 = lumaOf(texture(uTexSampler, baseUv + vec2(invSize.x, -invSize.y)).rgb);
  float l02  = lumaOf(texture(uTexSampler, baseUv + vec2(0.0, 2.0 * invSize.y)).rgb);
  float l12  = lumaOf(texture(uTexSampler, baseUv + vec2(invSize.x, 2.0 * invSize.y)).rgb);

  float bilL = lumaOf(bilinear);
  float minL = min(min(l00, l10), min(l01, l11));
  float maxL = max(max(l00, l10), max(l01, l11));
  float invRange = 1.0 / max(maxL - minL, 0.0001);
  float edgeGain = clamp(0.18 * uEdgeSharpness, 0.0, 0.36);

  vec2 aWY = vec2(0.0);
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

  float targetL = aWY.x > 0.0001 ? clamp(aWY.y / aWY.x, minL, maxL) : bilL;
  float deltaL = targetL - bilL;
  vec3 minC = min(min(c00, c10), min(c01, c11));
  vec3 maxC = max(max(c00, c10), max(c01, c11));
  vec3 outColor = clamp(bilinear + vec3(deltaL), minC, maxC);
  fragColor = vec4(outColor, 1.0);
}
"""

    /**
     * Pass 3 (FSR 1.0 EASU — MIT, GPUOpen-Effects/FidelityFX-FSR):
     * 12-tap directional elliptical Lanczos spatial upscaler (portable texture(), GLSL ES 3.00).
     */
    internal const val FSR1_EASU_FRAGMENT_ES300 = """#version 300 es
precision highp float;
uniform sampler2D uTexSampler;
uniform vec4 uInputSizeInv;
in vec2 vTexSamplingCoord;
out vec4 fragColor;

float fsrLuma(vec3 c) {
  return 0.5 * c.g + 0.25 * (c.r + c.b);
}

void fsrEasuSet(
    inout vec2 dir, inout float len, vec2 pp, bool biS, bool biT, bool biU, bool biV,
    float lA, float lB, float lC, float lD, float lE) {
  float w = 0.0;
  if (biS) w = (1.0 - pp.x) * (1.0 - pp.y);
  if (biT) w = pp.x * (1.0 - pp.y);
  if (biU) w = (1.0 - pp.x) * pp.y;
  if (biV) w = pp.x * pp.y;
  float dc = lD - lC;
  float cb = lC - lB;
  float lenX = max(abs(dc), abs(cb));
  lenX = lenX > 0.0001 ? 1.0 / lenX : 0.0;
  float dirX = lD - lB;
  dir.x += dirX * w;
  lenX = clamp(abs(dirX) * lenX, 0.0, 1.0);
  lenX *= lenX;
  len += lenX * w;

  float ec = lE - lC;
  float ca = lC - lA;
  float lenY = max(abs(ec), abs(ca));
  lenY = lenY > 0.0001 ? 1.0 / lenY : 0.0;
  float dirY = lE - lA;
  dir.y += dirY * w;
  lenY = clamp(abs(dirY) * lenY, 0.0, 1.0);
  lenY *= lenY;
  len += lenY * w;
}

void fsrEasuTap(
    inout vec3 aC, inout float aW, vec2 off, vec2 dir, vec2 len, float lob, float clp, vec3 c) {
  vec2 v;
  v.x = (off.x * dir.x) + (off.y * dir.y);
  v.y = (off.x * -dir.y) + (off.y * dir.x);
  v *= len;
  float d2 = min(dot(v, v), clp);
  float wB = 0.4 * d2 - 1.0;
  float wA = lob * d2 - 1.0;
  wB *= wB;
  wA *= wA;
  wB = 1.5625 * wB - 0.5625;
  float w = wB * wA;
  aC += c * w;
  aW += w;
}

void main() {
  vec2 inSize = uInputSizeInv.xy;
  vec2 invSize = uInputSizeInv.zw;
  vec2 pp = vTexSamplingCoord * inSize - 0.5;
  vec2 fp = floor(pp);
  pp -= fp;
  vec2 uv = (fp + 0.5) * invSize;

  vec3 b = texture(uTexSampler, uv + vec2(0.0, -invSize.y)).rgb;
  vec3 c = texture(uTexSampler, uv + vec2(invSize.x, -invSize.y)).rgb;
  vec3 e = texture(uTexSampler, uv + vec2(-invSize.x, 0.0)).rgb;
  vec3 f = texture(uTexSampler, uv).rgb;
  vec3 g = texture(uTexSampler, uv + vec2(invSize.x, 0.0)).rgb;
  vec3 h = texture(uTexSampler, uv + vec2(2.0 * invSize.x, 0.0)).rgb;
  vec3 i = texture(uTexSampler, uv + vec2(-invSize.x, invSize.y)).rgb;
  vec3 j = texture(uTexSampler, uv + vec2(0.0, invSize.y)).rgb;
  vec3 k = texture(uTexSampler, uv + invSize).rgb;
  vec3 l = texture(uTexSampler, uv + vec2(2.0 * invSize.x, invSize.y)).rgb;
  vec3 n = texture(uTexSampler, uv + vec2(0.0, 2.0 * invSize.y)).rgb;
  vec3 o = texture(uTexSampler, uv + vec2(invSize.x, 2.0 * invSize.y)).rgb;

  float bL = fsrLuma(b); float cL = fsrLuma(c);
  float eL = fsrLuma(e); float fL = fsrLuma(f); float gL = fsrLuma(g); float hL = fsrLuma(h);
  float iL = fsrLuma(i); float jL = fsrLuma(j); float kL = fsrLuma(k); float lL = fsrLuma(l);
  float nL = fsrLuma(n); float oL = fsrLuma(o);

  vec2 dir = vec2(0.0);
  float len = 0.0;
  fsrEasuSet(dir, len, pp, true,  false, false, false, bL, eL, fL, gL, jL);
  fsrEasuSet(dir, len, pp, false, true,  false, false, cL, fL, gL, hL, kL);
  fsrEasuSet(dir, len, pp, false, false, true,  false, fL, iL, jL, kL, nL);
  fsrEasuSet(dir, len, pp, false, false, false, true,  gL, jL, kL, lL, oL);

  float dirR = dot(dir, dir);
  bool zro = dirR < 0.000030517578;
  dir = zro ? vec2(1.0, 0.0) : dir * inversesqrt(dirR);

  len *= 0.5;
  len *= len;
  float stretch = dot(dir, dir) / max(abs(dir.x), abs(dir.y));
  vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
  float lob = 0.5 + (0.21 - 0.5) * len;
  float clp = 1.0 / lob;

  vec3 aC = vec3(0.0);
  float aW = 0.0;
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

  vec3 min4 = min(min(f, g), min(j, k));
  vec3 max4 = max(max(f, g), max(j, k));
  vec3 outColor = clamp(aC / max(aW, 0.0001), min4, max4);
  fragColor = vec4(outColor, 1.0);
}
"""

    /**
     * Pass 4 (FSR 1.0 RCAS — MIT, GPUOpen-Effects/FidelityFX-FSR):
     * 5-tap Robust Contrast Adaptive Sharpening with highlight/shadow anti-ringing & noise suppression.
     */
    internal const val FSR1_RCAS_FRAGMENT_ES300 = """#version 300 es
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uTexelSize;
uniform float uSharpness;
in vec2 vTexSamplingCoord;
out vec4 fragColor;

float rcasLuma(vec3 c) {
  return 0.5 * c.g + 0.25 * (c.r + c.b);
}

void main() {
  vec2 uv = vTexSamplingCoord;
  vec3 b = texture(uTexSampler, uv + vec2(0.0, -uTexelSize.y)).rgb;
  vec3 d = texture(uTexSampler, uv + vec2(-uTexelSize.x, 0.0)).rgb;
  vec3 e = texture(uTexSampler, uv).rgb;
  vec3 f = texture(uTexSampler, uv + vec2(uTexelSize.x, 0.0)).rgb;
  vec3 h = texture(uTexSampler, uv + vec2(0.0, uTexelSize.y)).rgb;

  float bL = rcasLuma(b);
  float dL = rcasLuma(d);
  float eL = rcasLuma(e);
  float fL = rcasLuma(f);
  float hL = rcasLuma(h);

  float nz = 0.25 * (bL + dL + fL + hL) - eL;
  float rangeL = max(max(max(bL, dL), max(eL, max(fL, hL))) - min(min(bL, dL), min(eL, min(fL, hL))), 0.0001);
  nz = clamp(abs(nz) / rangeL, 0.0, 1.0);
  nz = -0.5 * nz + 1.0;

  vec3 mn4 = min(min(min(b, d), min(f, h)), e);
  vec3 mx4 = max(max(max(b, d), max(f, h)), e);
  vec3 hitMin = mn4 / max(4.0 * mx4, vec3(0.0001));
  vec3 hitMax = (1.0 - mx4) / min(4.0 * mn4 - 4.0, vec3(-0.0001));
  vec3 lobeRGB = max(-hitMin, hitMax);
  float lobe = max(-0.1875, min(max(lobeRGB.r, max(lobeRGB.g, lobeRGB.b)), 0.0));
  float con = exp2(-mix(1.2, 0.2, clamp(uSharpness, 0.0, 1.0)));
  lobe *= con * nz;

  vec3 outColor = clamp((lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0), 0.0, 1.0);
  fragColor = vec4(outColor, 1.0);
}
"""

    /**
     * Pass 5 (Anime4K Comic Deblur — MIT, bloc97/Anime4K):
     * 8-bit RGBA8 analytical Clamped-DoG contour deblur & highlight-clamped line sharpening for 漫剧.
     */
    internal const val ANIME4K_COMIC_DEBLUR_FRAGMENT_ES300 = """#version 300 es
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uTexelSize;
uniform float uStrength;
in vec2 vTexSamplingCoord;
out vec4 fragColor;

float comicLuma(vec3 c) {
  return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

void main() {
  vec2 uv = vTexSamplingCoord;
  vec2 dx = vec2(uTexelSize.x, 0.0);
  vec2 dy = vec2(0.0, uTexelSize.y);

  vec3 tl = texture(uTexSampler, uv - dx - dy).rgb;
  vec3 tc = texture(uTexSampler, uv - dy).rgb;
  vec3 tr = texture(uTexSampler, uv + dx - dy).rgb;
  vec3 ml = texture(uTexSampler, uv - dx).rgb;
  vec3 mc = texture(uTexSampler, uv).rgb;
  vec3 mr = texture(uTexSampler, uv + dx).rgb;
  vec3 bl = texture(uTexSampler, uv - dx + dy).rgb;
  vec3 bc = texture(uTexSampler, uv + dy).rgb;
  vec3 br = texture(uTexSampler, uv + dx + dy).rgb;

  float lTL = comicLuma(tl); float lTC = comicLuma(tc); float lTR = comicLuma(tr);
  float lML = comicLuma(ml); float lMC = comicLuma(mc); float lMR = comicLuma(mr);
  float lBL = comicLuma(bl); float lBC = comicLuma(bc); float lBR = comicLuma(br);

  float gx = (-lTL - 2.0 * lML - lBL) + (lTR + 2.0 * lMR + lBR);
  float gy = (-lTL - 2.0 * lTC - lTR) + (lBL + 2.0 * lBC + lBR);
  float grad = length(vec2(gx, gy));

  float blurL = (lTL + lTR + lBL + lBR + 2.0 * (lTC + lML + lMR + lBC) + 4.0 * lMC) * 0.0625;
  float dog = lMC - blurL;

  vec3 minC = min(min(min(tl, tc), min(tr, ml)), min(min(mc, mr), min(bl, min(bc, br))));
  vec3 maxC = max(max(max(tl, tc), max(tr, ml)), max(max(mc, mr), max(bl, max(bc, br))));

  float edgeMask = smoothstep(0.04, 0.25, grad);
  vec3 target = dog < 0.0 ? minC : maxC;
  float blend = clamp(abs(dog) * 3.5 * uStrength * edgeMask, 0.0, 0.55);
  vec3 deblurred = mix(mc, target, blend);
  vec3 clamped = clamp(deblurred, minC, maxC);
  fragColor = vec4(clamped, 1.0);
}
"""
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun requireGles3Context() {
    val major = try {
        GlUtil.getContextMajorVersion()
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }
    if (major < 3L) {
        throw VideoFrameProcessingException("OpenGL ES 3.0+ required for shader (active GLES $major)")
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private abstract class SinglePassShaderProgram(
    useHdr: Boolean,
    vertexGlsl: String,
    fragmentGlsl: String,
    private val upscaleTo1080p: Boolean,
    texturePoolCapacity: Int = 2,
) : BaseGlShaderProgram(useHdr, texturePoolCapacity.coerceIn(1, 2)) {
    protected val glProgram: GlProgram = try {
        GlProgram(vertexGlsl, fragmentGlsl).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
        }
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    protected var inputWidth: Int = 1
    protected var inputHeight: Int = 1

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        this.inputWidth = inputWidth.coerceAtLeast(1)
        this.inputHeight = inputHeight.coerceAtLeast(1)
        return if (upscaleTo1080p) {
            val (w, h) = VideoEnhance.computeUpscaleDimensions(this.inputWidth, this.inputHeight)
            Size(w, h)
        } else {
            Size(this.inputWidth, this.inputHeight)
        }
    }

    protected abstract fun bindPassUniforms()

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            bindPassUniforms()
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            glProgram.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
data class FidelityFxCasEffect(
    val sharpness: Float = 0.58f,
    val poolCapacity: Int = 2,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : SinglePassShaderProgram(
            useHdr = useHdr,
            vertexGlsl = VideoEnhance.VERTEX_SHADER_ES100,
            fragmentGlsl = VideoEnhance.CAS_FRAGMENT_ES100,
            upscaleTo1080p = false,
            texturePoolCapacity = poolCapacity,
        ) {
            override fun bindPassUniforms() {
                glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / inputWidth, 1f / inputHeight))
                glProgram.setFloatUniform("uSharpness", sharpness)
            }
        }
}

@androidx.annotation.OptIn(UnstableApi::class)
data class SnapdragonGsrEffect(
    val edgeSharpness: Float = 2.0f,
    val edgeThreshold: Float = 4f / 255f,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        requireGles3Context()
        return object : SinglePassShaderProgram(
            useHdr = useHdr,
            vertexGlsl = VideoEnhance.VERTEX_SHADER_ES300,
            fragmentGlsl = VideoEnhance.SGSR1_FRAGMENT_ES300,
            upscaleTo1080p = true,
            texturePoolCapacity = 2,
        ) {
            override fun bindPassUniforms() {
                glProgram.setFloatsUniform(
                    "uViewportInfo",
                    floatArrayOf(1f / inputWidth, 1f / inputHeight, inputWidth.toFloat(), inputHeight.toFloat()),
                )
                glProgram.setFloatUniform("uEdgeSharpness", edgeSharpness)
                glProgram.setFloatUniform("uEdgeThreshold", edgeThreshold)
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
class FidelityFxFsrEasuEffect : GlEffect {
    override fun equals(other: Any?): Boolean = other is FidelityFxFsrEasuEffect
    override fun hashCode(): Int = javaClass.hashCode()

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        requireGles3Context()
        return object : SinglePassShaderProgram(
            useHdr = useHdr,
            vertexGlsl = VideoEnhance.VERTEX_SHADER_ES300,
            fragmentGlsl = VideoEnhance.FSR1_EASU_FRAGMENT_ES300,
            upscaleTo1080p = true,
            texturePoolCapacity = 2,
        ) {
            override fun bindPassUniforms() {
                glProgram.setFloatsUniform(
                    "uInputSizeInv",
                    floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat(), 1f / inputWidth, 1f / inputHeight),
                )
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
data class FidelityFxFsrRcasEffect(val sharpness: Float = 0.65f) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        requireGles3Context()
        return object : SinglePassShaderProgram(
            useHdr = useHdr,
            vertexGlsl = VideoEnhance.VERTEX_SHADER_ES300,
            fragmentGlsl = VideoEnhance.FSR1_RCAS_FRAGMENT_ES300,
            upscaleTo1080p = false,
            texturePoolCapacity = 2,
        ) {
            override fun bindPassUniforms() {
                glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / inputWidth, 1f / inputHeight))
                glProgram.setFloatUniform("uSharpness", sharpness)
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
data class Anime4kComicDeblurEffect(val strength: Float = 0.62f) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        requireGles3Context()
        return object : SinglePassShaderProgram(
            useHdr = useHdr,
            vertexGlsl = VideoEnhance.VERTEX_SHADER_ES300,
            fragmentGlsl = VideoEnhance.ANIME4K_COMIC_DEBLUR_FRAGMENT_ES300,
            upscaleTo1080p = false,
            texturePoolCapacity = 2,
        ) {
            override fun bindPassUniforms() {
                glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / inputWidth, 1f / inputHeight))
                glProgram.setFloatUniform("uStrength", strength)
            }
        }
    }
}
