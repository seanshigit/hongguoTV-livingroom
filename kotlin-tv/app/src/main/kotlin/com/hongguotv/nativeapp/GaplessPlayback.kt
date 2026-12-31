// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser

/**
 * Production Media3 1.11.2 gapless episode-switching factories shared between [MainActivity]
 * and automated Robolectric ExoPlayer tests.
 *
 * Eliminates the proven root causes of `REASON_AUTO` next-episode transition hitches on Android TV:
 * 1. Clears `Format.maxInputSize` emitted from MP4 `stsz` sample tables on video & audio tracks
 *    so larger peak IDR/AAC frames in episode N+1 never trigger `DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED`
 *    codec teardown/recreation (`drainAndReinitializeCodec`).
 * 2. Floors adaptive video decoder `CodecMaxValues` to orientation-matched 1080p (strictly gated by
 *    `MediaCodecInfo.isVideoSizeAndRateSupported`) so slight resolution shifts (`1882x1080 -> 1920x1080`
 *    or `720p -> 1080p`) reuse the live hardware `MediaCodec` without `VIDEO_MAX_RESOLUTION_EXCEEDED`.
 * 3. Configures `DefaultLoadControl` with a compact 3s non-keyframe-retained back-buffer, higher
 *    target byte ceiling, and `prioritizeTimeOverSizeThresholds = true` so large 1080p episodes
 *    reach `isFullyBuffered()` cleanly and allow `MediaPeriodQueue` to claim preloaded `N+1` periods.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object GaplessPlayback {
    const val MIN_BUFFER_MS: Int = 15_000
    const val MAX_BUFFER_MS: Int = 45_000
    const val BUFFER_FOR_PLAYBACK_MS: Int = 250
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS: Int = 1_000
    const val BACK_BUFFER_DURATION_MS: Int = 3_000
    const val CONSTRAINED_TARGET_BUFFER_BYTES: Int = 16 * 1024 * 1024
    const val NORMAL_TARGET_BUFFER_BYTES: Int = 24 * 1024 * 1024

    fun createExtractorsFactory(): ExtractorsFactory = ExtractorsFactory {
        arrayOf(
            MaxInputSizeClearingExtractor(
                Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED, Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA),
            ),
            MaxInputSizeClearingExtractor(
                FragmentedMp4Extractor(
                    SubtitleParser.Factory.UNSUPPORTED,
                    FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                ),
            ),
        )
    }

    fun createLoadControl(isConstrainedRam: Boolean): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS,
                MAX_BUFFER_MS,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            )
            .setBackBuffer(BACK_BUFFER_DURATION_MS, false)
            .setTargetBufferBytes(
                if (isConstrainedRam) CONSTRAINED_TARGET_BUFFER_BYTES else NORMAL_TARGET_BUFFER_BYTES,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

    fun createRenderersFactory(
        context: Context,
        mode: DecoderMode = DecoderMode.AUTO,
        forceSoftwareFallback: Boolean = false,
    ): DefaultRenderersFactory =
        DecoderMode.applyToRenderersFactory(GaplessRenderersFactory(context), mode, forceSoftwareFallback)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal open class GaplessRenderersFactory(
    context: Context,
) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        val builder = MediaCodecVideoRenderer.Builder(context)
            .setCodecAdapterFactory(codecAdapterFactory)
            .setMediaCodecSelector(mediaCodecSelector)
            .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
            .setEnableDecoderFallback(enableDecoderFallback)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
        out.add(GaplessMediaCodecVideoRenderer(builder))
        if (extensionRendererMode == EXTENSION_RENDERER_MODE_OFF) return
        val superOut = ArrayList<Renderer>()
        super.buildVideoRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            eventHandler,
            eventListener,
            allowedVideoJoiningTimeMs,
            superOut,
        )
        for (renderer in superOut) {
            if (renderer !is MediaCodecVideoRenderer) {
                out.add(renderer)
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal open class GaplessMediaCodecVideoRenderer(
    builder: Builder,
) : MediaCodecVideoRenderer(builder) {
    override fun getCodecMaxValues(
        codecInfo: MediaCodecInfo,
        format: Format,
        streamFormats: Array<Format>,
    ): CodecMaxValues {
        val base = super.getCodecMaxValues(codecInfo, format, streamFormats)
        if (!codecInfo.adaptive || format.width <= 0 || format.height <= 0) {
            return base
        }
        val isPortrait = format.height > format.width
        val floorW = if (isPortrait) 1080 else 1920
        val floorH = if (isPortrait) 1920 else 1080
        val targetW = maxOf(base.width, floorW)
        val targetH = maxOf(base.height, floorH)
        if (targetW == base.width && targetH == base.height) {
            return base
        }
        val fps = format.frameRate.takeIf { it > 0f }?.toDouble() ?: 30.0
        if (!codecInfo.isVideoSizeAndRateSupported(targetW, targetH, fps)) {
            return base
        }
        val flooredFormat = format.buildUpon()
            .setWidth(targetW)
            .setHeight(targetH)
            .setMaxInputSize(Format.NO_VALUE)
            .build()
        val computedInput = getCodecMaxInputSize(codecInfo, flooredFormat)
        return CodecMaxValues(targetW, targetH, maxOf(base.inputSize, computedInput))
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class MaxInputSizeClearingExtractor(
    private val delegate: Extractor,
) : Extractor {
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.getSniffFailureDetails()

    override fun init(output: ExtractorOutput) {
        delegate.init(MaxInputSizeClearingExtractorOutput(output))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        delegate.read(input, seekPosition)

    override fun seek(position: Long, timeUs: Long) {
        delegate.seek(position, timeUs)
    }

    override fun release() {
        delegate.release()
    }

    override fun getUnderlyingImplementation(): Extractor = delegate.getUnderlyingImplementation()
}

@androidx.annotation.OptIn(UnstableApi::class)
private class MaxInputSizeClearingExtractorOutput(
    private val delegate: ExtractorOutput,
) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput {
        val output = delegate.track(id, type)
        return if (type == C.TRACK_TYPE_VIDEO || type == C.TRACK_TYPE_AUDIO) {
            MaxInputSizeClearingTrackOutput(output)
        } else {
            output
        }
    }

    override fun endTracks() {
        delegate.endTracks()
    }

    override fun seekMap(seekMap: SeekMap) {
        delegate.seekMap(seekMap)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class MaxInputSizeClearingTrackOutput(
    private val delegate: TrackOutput,
) : TrackOutput {
    override fun durationUs(durationUs: Long) {
        delegate.durationUs(durationUs)
    }

    override fun format(format: Format) {
        val sanitized = if (format.maxInputSize != Format.NO_VALUE) {
            format.buildUpon().setMaxInputSize(Format.NO_VALUE).build()
        } else {
            format
        }
        delegate.format(sanitized)
    }

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int = delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        delegate.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }
}
