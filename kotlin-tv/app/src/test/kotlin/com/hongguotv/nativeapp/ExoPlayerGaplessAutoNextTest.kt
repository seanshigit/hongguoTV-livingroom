// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo as AndroidMediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PersistableBundle
import android.view.Surface
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoInfo
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import androidx.media3.exoplayer.source.preload.PreloadMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.StreamInfo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder

/**
 * Automated real Media3 1.11.2 gapless auto-next verification suite:
 *
 * Tier 1: Real `Mp4Extractor` + `GaplessPlayback` + `MediaCodecVideoRenderer`/`MediaCodecAudioRenderer`
 *         `canReuseCodec` + `DefaultLoadControl` `22 MB` starvation checks on real `ffmpeg`-encoded
 *         HEVC (`hvc1`) + AAC-LC (`44.1kHz`) MP4 files.
 * Tier 2: True end-to-end real `ExoPlayer` + `DefaultPreloadManager` + `PreloadMediaSource` +
 *         `GaplessPlayback` + `VideoDataSource` + `RemoteVideo` over a local in-process HTTP Range
 *         server driving continuous `ep1 -> ep2 -> ep3` `MEDIA_ITEM_TRANSITION_REASON_AUTO` playback,
 *         plus an explicit negative control proving unfixed `HEAD fbd2092` behavior reproduces
 *         `MediaCodec` destruction/recreation (`DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@androidx.annotation.OptIn(UnstableApi::class)
class ExoPlayerGaplessAutoNextTest {
    companion object {
        private lateinit var fixtureDir: File
        private lateinit var ep1File: File
        private lateinit var ep2File: File
        private lateinit var ep3File: File
        private lateinit var cross1File: File
        private lateinit var cross2File: File

        private fun resolveFfmpeg(): String {
            val candidates = listOf(
                "/opt/homebrew/bin/ffmpeg",
                "/usr/local/bin/ffmpeg",
                "/usr/bin/ffmpeg",
                "ffmpeg",
            )
            return candidates.firstOrNull { path ->
                path == "ffmpeg" || File(path).canExecute()
            } ?: "ffmpeg"
        }

        private fun runFfmpeg(vararg args: String) {
            val cmd = listOf(resolveFfmpeg(), "-hide_banner", "-loglevel", "error", "-y") + args.toList()
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            val exited = proc.waitFor(30, TimeUnit.SECONDS)
            if (!exited) {
                proc.destroyForcibly()
                error("ffmpeg timed out: ${cmd.joinToString(" ")}")
            }
            if (proc.exitValue() != 0) {
                error("ffmpeg failed (${proc.exitValue()}): $out")
            }
        }

        @BeforeClass
        @JvmStatic
        fun generateRealMp4Fixtures() {
            fixtureDir = Files.createTempDirectory("hongguotv-gapless-fixtures-").toFile()
            ep1File = File(fixtureDir, "ep1.mp4")
            ep2File = File(fixtureDir, "ep2.mp4")
            ep3File = File(fixtureDir, "ep3.mp4")
            cross1File = File(fixtureDir, "cross_1882x1080.mp4")
            cross2File = File(fixtureDir, "cross_1920x1080.mp4")

            // 3 consecutive portrait 1080x1920 25fps HEVC (hvc1) + 44.1kHz stereo AAC-LC episodes
            // with strictly escalating IDR frame sizes (> 2x per step) and AAC frame sizes.
            runFfmpeg(
                "-f", "lavfi", "-i", "color=c=0x101820:s=1080x1920:r=25:d=1.6",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=1.6,aformat=channel_layouts=stereo",
                "-c:v", "libx265", "-preset", "ultrafast", "-crf", "36", "-pix_fmt", "yuv420p",
                "-tag:v", "hvc1", "-x265-params", "log-level=none",
                "-c:a", "aac", "-b:a", "64k", "-ac", "2", "-ar", "44100",
                "-movflags", "+faststart", ep1File.absolutePath,
            )
            runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1080x1920:rate=25:duration=1.6",
                "-f", "lavfi", "-i", "anoisesrc=color=pink:amplitude=0.4:sample_rate=44100:duration=1.6,aformat=channel_layouts=stereo",
                "-c:v", "libx265", "-preset", "ultrafast", "-crf", "26", "-pix_fmt", "yuv420p",
                "-tag:v", "hvc1", "-x265-params", "log-level=none",
                "-c:a", "aac", "-b:a", "128k", "-ac", "2", "-ar", "44100",
                "-movflags", "+faststart", ep2File.absolutePath,
            )
            runFfmpeg(
                "-f", "lavfi", "-i", "color=c=gray:s=1080x1920:r=25:d=1.6,noise=alls=22:allf=t+u",
                "-f", "lavfi", "-i", "anoisesrc=color=white:amplitude=0.8:sample_rate=44100:duration=1.6,aformat=channel_layouts=stereo",
                "-c:v", "libx265", "-preset", "ultrafast", "-crf", "24", "-pix_fmt", "yuv420p",
                "-tag:v", "hvc1", "-x265-params", "log-level=none",
                "-c:a", "aac", "-b:a", "256k", "-ac", "2", "-ar", "44100",
                "-movflags", "+faststart", ep3File.absolutePath,
            )
            // Cross-resolution landscape pair matching real comic-drama cadence: 1882x1080 -> 1920x1080.
            runFfmpeg(
                "-f", "lavfi", "-i", "color=c=0x101820:s=1882x1080:r=25:d=0.6",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=0.6,aformat=channel_layouts=stereo",
                "-c:v", "libx265", "-preset", "ultrafast", "-crf", "30", "-pix_fmt", "yuv420p",
                "-tag:v", "hvc1", "-x265-params", "log-level=none",
                "-c:a", "aac", "-b:a", "96k", "-ac", "2", "-ar", "44100",
                "-movflags", "+faststart", cross1File.absolutePath,
            )
            runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=25:duration=0.6",
                "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=44100:duration=0.6,aformat=channel_layouts=stereo",
                "-c:v", "libx265", "-preset", "ultrafast", "-crf", "26", "-pix_fmt", "yuv420p",
                "-tag:v", "hvc1", "-x265-params", "log-level=none",
                "-c:a", "aac", "-b:a", "128k", "-ac", "2", "-ar", "44100",
                "-movflags", "+faststart", cross2File.absolutePath,
            )
        }

        @AfterClass
        @JvmStatic
        fun cleanupFixtures() {
            if (::fixtureDir.isInitialized) {
                fixtureDir.deleteRecursively()
            }
        }
    }

    private data class ExtractedFormats(
        val video: Format,
        val audio: Format,
    )

    private fun extractFormats(file: File, factory: ExtractorsFactory): ExtractedFormats {
        val bytes = file.readBytes()
        val dataReader = object : androidx.media3.common.DataReader {
            var pos = 0
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (pos >= bytes.size) return C.RESULT_END_OF_INPUT
                val toRead = minOf(length, bytes.size - pos)
                System.arraycopy(bytes, pos, buffer, offset, toRead)
                pos += toRead
                return toRead
            }
        }
        var videoFormat: Format? = null
        var audioFormat: Format? = null
        var tracksEnded = false
        val extractor: Extractor = factory.createExtractors().first()
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
                    override fun format(format: Format) {
                        when (type) {
                            C.TRACK_TYPE_VIDEO -> videoFormat = format
                            C.TRACK_TYPE_AUDIO -> audioFormat = format
                        }
                    }

                    override fun sampleData(
                        input: androidx.media3.common.DataReader,
                        length: Int,
                        allowEndOfInput: Boolean,
                        sampleDataPart: Int,
                    ): Int {
                        val skip = ByteArray(minOf(length, 4096))
                        return input.read(skip, 0, skip.size)
                    }

                    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                        data.skipBytes(length)
                    }

                    override fun sampleMetadata(
                        timeUs: Long,
                        flags: Int,
                        size: Int,
                        offset: Int,
                        cryptoData: TrackOutput.CryptoData?,
                    ) = Unit
                }

                override fun endTracks() {
                    tracksEnded = true
                }

                override fun seekMap(seekMap: SeekMap) = Unit
            },
        )
        val input = DefaultExtractorInput(dataReader, 0L, bytes.size.toLong())
        val posHolder = PositionHolder()
        var guard = 0
        while (!tracksEnded && guard++ < 500) {
            val res = extractor.read(input, posHolder)
            if (res == Extractor.RESULT_SEEK) {
                dataReader.pos = posHolder.position.toInt()
                val nextInput = DefaultExtractorInput(dataReader, posHolder.position, bytes.size.toLong())
                if (extractor.read(nextInput, posHolder) == Extractor.RESULT_END_OF_INPUT) break
            } else if (res == Extractor.RESULT_END_OF_INPUT) {
                break
            }
        }
        extractor.release()
        return ExtractedFormats(
            video = requireNotNull(videoFormat) { "Missing video track in ${file.name}" },
            audio = requireNotNull(audioFormat) { "Missing audio track in ${file.name}" },
        )
    }

    private fun rawLegacyExtractorsFactory(): ExtractorsFactory = ExtractorsFactory {
        arrayOf(
            Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED, Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA),
            FragmentedMp4Extractor(
                SubtitleParser.Factory.UNSUPPORTED,
                FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
            ),
        )
    }

    private fun legacyLoadControl(isConstrainedRam: Boolean): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 45_000, 250, 1_000)
            .setBackBuffer(10_000, true)
            .setTargetBufferBytes(if (isConstrainedRam) 10 * 1024 * 1024 else 16 * 1024 * 1024)
            .build()

    private fun buildHevcCodecInfo(
        name: String = "c2.test.hevc.hw",
        adaptive: Boolean = true,
        supports1080p: Boolean = true,
    ): MediaCodecInfo {
        val videoCaps: AndroidMediaCodecInfo.CodecCapabilities? = if (supports1080p) {
            AndroidMediaCodecInfo.CodecCapabilities.createFromProfileLevel(
                MimeTypes.VIDEO_H265,
                AndroidMediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
                AndroidMediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51,
            )
        } else {
            AndroidMediaCodecInfo.CodecCapabilities.createFromProfileLevel(
                MimeTypes.VIDEO_H265,
                AndroidMediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
                AndroidMediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31,
            )
        }
        val info = MediaCodecInfo.newInstance(
            name,
            MimeTypes.VIDEO_H265,
            MimeTypes.VIDEO_H265,
            videoCaps,
            /* hardwareAccelerated = */ true,
            /* softwareOnly = */ false,
            /* vendor = */ true,
            /* forceDisableAdaptive = */ !adaptive,
            /* forceSecure = */ false,
        )
        // MediaCodecInfo.newInstance derives adaptive from FEATURE_AdaptivePlayback; set explicitly
        // when simulating an adaptive TV hardware decoder under Robolectric.
        if (adaptive && !info.adaptive) {
            val f = MediaCodecInfo::class.java.getDeclaredField("adaptive")
            f.isAccessible = true
            f.setBoolean(info, true)
        }
        return info
    }

    private fun buildAacCodecInfo(name: String = "c2.test.aac.hw"): MediaCodecInfo {
        val format = MediaFormat.createAudioFormat(MimeTypes.AUDIO_AAC, 44100, 2)
        val audioCaps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(format)
            .setIsEncoder(false)
            .build()
        return MediaCodecInfo.newInstance(
            name,
            MimeTypes.AUDIO_AAC,
            MimeTypes.AUDIO_AAC,
            audioCaps,
            /* hardwareAccelerated = */ true,
            /* softwareOnly = */ false,
            /* vendor = */ true,
            /* forceDisableAdaptive = */ false,
            /* forceSecure = */ false,
        )
    }

    private data class VideoCodecLimits(
        val width: Int,
        val height: Int,
        val inputSize: Int,
    )

    private fun configureRendererCodecLimits(
        videoRenderer: MediaCodecVideoRenderer,
        codecInfo: MediaCodecInfo,
        initialFormat: Format,
    ): VideoCodecLimits {
        val getMax = MediaCodecVideoRenderer::class.java.getDeclaredMethod(
            "getCodecMaxValues",
            MediaCodecInfo::class.java,
            Format::class.java,
            Array<Format>::class.java,
        )
        getMax.isAccessible = true
        val maxValues = getMax.invoke(
            videoRenderer,
            codecInfo,
            initialFormat,
            arrayOf(initialFormat),
        )!!
        val maxField = MediaCodecVideoRenderer::class.java.getDeclaredField("codecMaxValues")
        maxField.isAccessible = true
        maxField.set(videoRenderer, maxValues)
        val cls = maxValues.javaClass
        val w = cls.getField("width").getInt(maxValues)
        val h = cls.getField("height").getInt(maxValues)
        val inputSize = cls.getField("inputSize").getInt(maxValues)
        return VideoCodecLimits(w, h, inputSize)
    }

    private fun invokeVideoCanReuseCodec(
        videoRenderer: MediaCodecVideoRenderer,
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
    ): DecoderReuseEvaluation {
        val m = MediaCodecVideoRenderer::class.java.getDeclaredMethod(
            "canReuseCodec",
            MediaCodecInfo::class.java,
            Format::class.java,
            Format::class.java,
            Boolean::class.javaPrimitiveType,
        )
        m.isAccessible = true
        return m.invoke(videoRenderer, codecInfo, oldFormat, newFormat, false) as DecoderReuseEvaluation
    }

    private fun configureAudioRendererCodecLimit(
        audioRenderer: MediaCodecAudioRenderer,
        codecInfo: MediaCodecInfo,
        initialFormat: Format,
    ): Int {
        val configField = BaseRenderer::class.java.getDeclaredField("configuration")
        configField.isAccessible = true
        configField.set(audioRenderer, RendererConfiguration.DEFAULT)
        val getMax = MediaCodecAudioRenderer::class.java.getDeclaredMethod(
            "getCodecMaxInputSize",
            MediaCodecInfo::class.java,
            Format::class.java,
            Array<Format>::class.java,
        )
        getMax.isAccessible = true
        val maxInput = getMax.invoke(
            audioRenderer,
            codecInfo,
            initialFormat,
            arrayOf(initialFormat),
        ) as Int
        val maxField = MediaCodecAudioRenderer::class.java.getDeclaredField("codecMaxInputSize")
        maxField.isAccessible = true
        maxField.setInt(audioRenderer, maxInput)
        return maxInput
    }

    private fun invokeAudioCanReuseCodec(
        audioRenderer: MediaCodecAudioRenderer,
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
    ): DecoderReuseEvaluation {
        val m = MediaCodecAudioRenderer::class.java.getDeclaredMethod(
            "canReuseCodec",
            MediaCodecInfo::class.java,
            Format::class.java,
            Format::class.java,
            Boolean::class.javaPrimitiveType,
        )
        m.isAccessible = true
        return m.invoke(audioRenderer, codecInfo, oldFormat, newFormat, false) as DecoderReuseEvaluation
    }

    // -------------------------------------------------------------------------
    // Tier 1: Real Mp4Extractor + Renderer canReuseCodec + DefaultLoadControl
    // -------------------------------------------------------------------------

    @Test
    fun tier1_extractorAndVideoFloorEliminateMaxInputSizeAndCrossResDiscards() {
        val context = RuntimeEnvironment.getApplication()
        val rawEp1 = extractFormats(ep1File, rawLegacyExtractorsFactory())
        val rawEp2 = extractFormats(ep2File, rawLegacyExtractorsFactory())
        val rawEp3 = extractFormats(ep3File, rawLegacyExtractorsFactory())

        // Sanity: real ffmpeg fixtures truly have strictly escalating stsz maxInputSize (> 2x video, escalating audio).
        assertTrue(
            "Expected escalating raw video maxInputSize: ep1=${rawEp1.video.maxInputSize}, ep2=${rawEp2.video.maxInputSize}, ep3=${rawEp3.video.maxInputSize}",
            rawEp1.video.maxInputSize > 0 &&
                rawEp2.video.maxInputSize > rawEp1.video.maxInputSize * 2 &&
                rawEp3.video.maxInputSize > rawEp2.video.maxInputSize * 2,
        )
        assertTrue(
            "Expected escalating raw audio maxInputSize: ep1=${rawEp1.audio.maxInputSize}, ep2=${rawEp2.audio.maxInputSize}, ep3=${rawEp3.audio.maxInputSize}",
            rawEp1.audio.maxInputSize > 0 &&
                rawEp2.audio.maxInputSize > rawEp1.audio.maxInputSize &&
                rawEp3.audio.maxInputSize > rawEp2.audio.maxInputSize,
        )

        val fixedEp1 = extractFormats(ep1File, GaplessPlayback.createExtractorsFactory())
        val fixedEp2 = extractFormats(ep2File, GaplessPlayback.createExtractorsFactory())
        val fixedEp3 = extractFormats(ep3File, GaplessPlayback.createExtractorsFactory())

        assertEquals(Format.NO_VALUE, fixedEp1.video.maxInputSize)
        assertEquals(Format.NO_VALUE, fixedEp2.video.maxInputSize)
        assertEquals(Format.NO_VALUE, fixedEp3.video.maxInputSize)
        assertEquals(Format.NO_VALUE, fixedEp1.audio.maxInputSize)
        assertEquals(Format.NO_VALUE, fixedEp2.audio.maxInputSize)
        assertEquals(Format.NO_VALUE, fixedEp3.audio.maxInputSize)

        val hevcInfo = buildHevcCodecInfo(adaptive = true, supports1080p = true)
        val aacInfo = buildAacCodecInfo()

        // 1. Negative check on raw legacy Mp4Extractor -> MUST hit DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED (64)
        val legacyVideoRenderer = MediaCodecVideoRenderer.Builder(context).build()
        configureRendererCodecLimits(legacyVideoRenderer, hevcInfo, rawEp1.video)
        val legacyVideoEval = invokeVideoCanReuseCodec(legacyVideoRenderer, hevcInfo, rawEp1.video, rawEp2.video)
        assertTrue(
            "Legacy raw Mp4Extractor must reproduce DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED on video (got reasons=${legacyVideoEval.discardReasons})",
            (legacyVideoEval.discardReasons and DecoderReuseEvaluation.DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED) != 0,
        )
        assertEquals(DecoderReuseEvaluation.REUSE_RESULT_NO, legacyVideoEval.result)

        val legacyAudioRenderer = MediaCodecAudioRenderer(context, MediaCodecSelector.DEFAULT)
        configureAudioRendererCodecLimit(legacyAudioRenderer, aacInfo, rawEp1.audio)
        val legacyAudioEval = invokeAudioCanReuseCodec(legacyAudioRenderer, aacInfo, rawEp1.audio, rawEp2.audio)
        assertTrue(
            "Legacy raw Mp4Extractor must reproduce DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED on audio (got reasons=${legacyAudioEval.discardReasons})",
            (legacyAudioEval.discardReasons and DecoderReuseEvaluation.DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED) != 0,
        )
        assertEquals(DecoderReuseEvaluation.REUSE_RESULT_NO, legacyAudioEval.result)

        // 2. Positive check on production GaplessPlayback -> ZERO DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED across ep1->ep2->ep3
        val gaplessVideoRenderer = GaplessMediaCodecVideoRenderer(MediaCodecVideoRenderer.Builder(context))
        configureRendererCodecLimits(gaplessVideoRenderer, hevcInfo, fixedEp1.video)
        for ((from, to) in listOf(fixedEp1 to fixedEp2, fixedEp2 to fixedEp3)) {
            val vEval = invokeVideoCanReuseCodec(gaplessVideoRenderer, hevcInfo, from.video, to.video)
            assertEquals(
                "Gapless video reuse must have 0 DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED (got reasons=${vEval.discardReasons})",
                0,
                vEval.discardReasons and DecoderReuseEvaluation.DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED,
            )
            assertTrue(
                "Gapless video must reuse codec without recreation (got result=${vEval.result}, reasons=${vEval.discardReasons})",
                vEval.result >= DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION,
            )
        }

        val gaplessAudioRenderer = MediaCodecAudioRenderer(context, MediaCodecSelector.DEFAULT)
        configureAudioRendererCodecLimit(gaplessAudioRenderer, aacInfo, fixedEp1.audio)
        for ((from, to) in listOf(fixedEp1 to fixedEp2, fixedEp2 to fixedEp3)) {
            val aEval = invokeAudioCanReuseCodec(gaplessAudioRenderer, aacInfo, from.audio, to.audio)
            assertEquals(
                "Gapless audio reuse must have 0 DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED (got reasons=${aEval.discardReasons})",
                0,
                aEval.discardReasons and DecoderReuseEvaluation.DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED,
            )
            assertTrue(
                "Gapless audio must reuse codec without recreation (got result=${aEval.result}, reasons=${aEval.discardReasons})",
                aEval.result != DecoderReuseEvaluation.REUSE_RESULT_NO,
            )
        }

        // 3. Cross-resolution check: 1882x1080 -> 1920x1080
        val fixedCross1 = extractFormats(cross1File, GaplessPlayback.createExtractorsFactory())
        val fixedCross2 = extractFormats(cross2File, GaplessPlayback.createExtractorsFactory())
        assertEquals(1882, fixedCross1.video.width)
        assertEquals(1920, fixedCross2.video.width)

        // Legacy MediaCodecVideoRenderer discards on VIDEO_MAX_RESOLUTION_EXCEEDED (256)
        val legacyCrossRenderer = MediaCodecVideoRenderer.Builder(context).build()
        configureRendererCodecLimits(legacyCrossRenderer, hevcInfo, fixedCross1.video)
        val legacyCrossEval = invokeVideoCanReuseCodec(legacyCrossRenderer, hevcInfo, fixedCross1.video, fixedCross2.video)
        assertTrue(
            "Default MediaCodecVideoRenderer must discard 1882x1080->1920x1080 with VIDEO_MAX_RESOLUTION_EXCEEDED (got reasons=${legacyCrossEval.discardReasons})",
            (legacyCrossEval.discardReasons and DecoderReuseEvaluation.DISCARD_REASON_VIDEO_MAX_RESOLUTION_EXCEEDED) != 0,
        )

        // Production GaplessMediaCodecVideoRenderer floors adaptive 1882x1080 to 1920x1080 when supported -> 0 discards!
        assertTrue(
            "Test HEVC codecInfo must report 1920x1080@25fps supported",
            hevcInfo.isVideoSizeAndRateSupported(1920, 1080, 25.0),
        )
        val gaplessCrossRenderer = GaplessMediaCodecVideoRenderer(MediaCodecVideoRenderer.Builder(context))
        val crossMax = configureRendererCodecLimits(gaplessCrossRenderer, hevcInfo, fixedCross1.video)
        assertEquals(1920, crossMax.width)
        assertEquals(1080, crossMax.height)
        val gaplessCrossEval = invokeVideoCanReuseCodec(gaplessCrossRenderer, hevcInfo, fixedCross1.video, fixedCross2.video)
        assertEquals(
            "GaplessMediaCodecVideoRenderer must have 0 VIDEO_MAX_RESOLUTION_EXCEEDED on 1882x1080->1920x1080",
            0,
            gaplessCrossEval.discardReasons and DecoderReuseEvaluation.DISCARD_REASON_VIDEO_MAX_RESOLUTION_EXCEEDED,
        )
        assertEquals(
            "GaplessMediaCodecVideoRenderer must have 0 MAX_INPUT_SIZE_EXCEEDED on 1882x1080->1920x1080",
            0,
            gaplessCrossEval.discardReasons and DecoderReuseEvaluation.DISCARD_REASON_MAX_INPUT_SIZE_EXCEEDED,
        )
        assertTrue(
            "GaplessMediaCodecVideoRenderer must reuse codec across 1882x1080->1920x1080 (got result=${gaplessCrossEval.result})",
            gaplessCrossEval.result >= DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION,
        )

        // 4. Safety check: non-adaptive OR 720p-capped codecInfo MUST NOT exceed base resolution.
        val nonAdaptiveInfo = buildHevcCodecInfo(adaptive = false, supports1080p = true)
        val nonAdaptiveMax = configureRendererCodecLimits(gaplessCrossRenderer, nonAdaptiveInfo, fixedCross1.video)
        assertEquals(1882, nonAdaptiveMax.width)
        assertEquals(1080, nonAdaptiveMax.height)

        val lowCapAdaptiveInfo = buildHevcCodecInfo(adaptive = true, supports1080p = false)
        assertFalse(
            "720p-capped HEVC L3.1 codecInfo must NOT report 1920x1080@25fps supported",
            lowCapAdaptiveInfo.isVideoSizeAndRateSupported(1920, 1080, 25.0),
        )
        val format720p = fixedCross1.video.buildUpon().setWidth(1280).setHeight(720).build()
        val lowCapMax = configureRendererCodecLimits(gaplessCrossRenderer, lowCapAdaptiveInfo, format720p)
        assertEquals(1280, lowCapMax.width)
        assertEquals(720, lowCapMax.height)

        println(
            String.format(
                Locale.US,
                "GAPLESS_TIER1|rawVMax=%d->%d->%d|rawAMax=%d->%d->%d|legacyVideoDiscard=%d|legacyAudioDiscard=%d|crossLegacyDiscard=%d|crossFixedResult=%d",
                rawEp1.video.maxInputSize,
                rawEp2.video.maxInputSize,
                rawEp3.video.maxInputSize,
                rawEp1.audio.maxInputSize,
                rawEp2.audio.maxInputSize,
                rawEp3.audio.maxInputSize,
                legacyVideoEval.discardReasons,
                legacyAudioEval.discardReasons,
                legacyCrossEval.discardReasons,
                gaplessCrossEval.result,
            ),
        )
    }

    @Test
    fun tier1_loadControlEliminates22MbEpisodeStarvationAndKeepsLoadingToEof() {
        val videoTrackGroup = TrackGroup(
            Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setWidth(1080).setHeight(1920).build(),
        )
        val audioTrackGroup = TrackGroup(
            Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setSampleRate(44100).setChannelCount(2).build(),
        )
        val trackGroups = TrackGroupArray(videoTrackGroup, audioTrackGroup)
        val selections: Array<ExoTrackSelection> = arrayOf(
            FixedTrackSelection(videoTrackGroup, 0),
            FixedTrackSelection(audioTrackGroup, 0),
        )
        val playerId = PlayerId("tier1-load-control")
        val timeline = SinglePeriodTimeline(
            /* durationUs = */ 60_000_000L,
            /* isSeekable = */ true,
            /* isDynamic = */ false,
            /* useLiveConfiguration = */ false,
            /* manifest = */ null,
            MediaItem.fromUri("https://cdn.example.invalid/ep22mb.mp4"),
        )
        val periodId = MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0))

        fun params(posMs: Long, bufferedMs: Long) = LoadControl.Parameters(
            playerId,
            timeline,
            periodId,
            posMs * 1000L,
            bufferedMs * 1000L,
            1.0f,
            /* playWhenReady = */ true,
            /* rebuffering = */ false,
            C.TIME_UNSET,
            C.TIME_UNSET,
        )

        // Simulate a 22 MB high-bitrate 1080p episode (e.g. 1.5 MB/s):
        // Old DefaultLoadControl (16 MiB cap, prioritizeTimeOverSizeThresholds=false, 10s back-buffer)
        // hits targetBufferBytes at 16.5 MiB allocated while only 6s buffered ahead -> STARVES loading!
        val oldLoad = legacyLoadControl(isConstrainedRam = false)
        oldLoad.onPrepared(playerId)
        oldLoad.onTracksSelected(params(20_000L, 6_000L), trackGroups, selections)
        val oldAllocator = oldLoad.getAllocator(playerId)
        val oldHeld = ArrayList<androidx.media3.exoplayer.upstream.Allocation>()
        while (oldAllocator.totalBytesAllocated < 17 * 1024 * 1024) {
            oldHeld += oldAllocator.allocate()
        }
        val oldCanLoad = oldLoad.shouldContinueLoading(params(20_000L, 6_000L))
        assertFalse(
            "Old DefaultLoadControl must starve at 17 MiB allocated with 6s ahead (blocking isFullyBuffered)",
            oldCanLoad,
        )

        // New production GaplessPlayback.createLoadControl (3s back-buffer, 16/24 MiB cap,
        // prioritizeTimeOverSizeThresholds=true) continues loading smoothly across BOTH normal and constrained RAM!
        for (constrained in listOf(false, true)) {
            val fixedLoad = GaplessPlayback.createLoadControl(isConstrainedRam = constrained)
            fixedLoad.onPrepared(playerId)
            fixedLoad.onTracksSelected(params(20_000L, 6_000L), trackGroups, selections)
            val fixedAllocator = fixedLoad.getAllocator(playerId)
            val fixedHeld = ArrayList<androidx.media3.exoplayer.upstream.Allocation>()
            // Simulate 22 MB allocated (exceeding even constrained 16 MiB cap, still < 15s minBufferMs)
            while (fixedAllocator.totalBytesAllocated < 22 * 1024 * 1024) {
                fixedHeld += fixedAllocator.allocate()
            }
            for (bufferedMs in listOf(2_000L, 6_000L, 10_000L, 14_000L)) {
                assertTrue(
                    "Fixed LoadControl (constrained=$constrained) must continue loading at 22 MiB with ${bufferedMs}ms ahead",
                    fixedLoad.shouldContinueLoading(params(20_000L, bufferedMs)),
                )
            }
            // Verify back-buffer was shortened to 3s (non-keyframe-retained)
            assertEquals(3_000_000L, fixedLoad.getBackBufferDurationUs(playerId))
            assertFalse(fixedLoad.retainBackBufferFromKeyframe(playerId))
            fixedHeld.forEach(fixedAllocator::release)
        }
        oldHeld.forEach(oldAllocator::release)
    }

    // -------------------------------------------------------------------------
    // Tier 2: True End-to-End Real ExoPlayer + DefaultPreloadManager +
    //         PreloadMediaSource + VideoDataSource + RemoteVideo REASON_AUTO
    // -------------------------------------------------------------------------

    private data class E2eRunMetrics(
        val autoTransitionCount: Int,
        val bufferingTransitionsDuringPlayback: Int,
        val videoCodecCreateCount: Int,
        val audioCodecCreateCount: Int,
        val preloadPeriodReuseHits: Int,
        val boundaryHttpCalls: Int,
        val totalHttpRequests: Int,
        val endedReached: Boolean,
        val playerError: PlaybackException?,
    )

    private fun runEndToEndAutoNext(useGaplessFix: Boolean): E2eRunMetrics {
        val context = RuntimeEnvironment.getApplication()
        val clock = Clock.DEFAULT
        val server = LocalRangeHttpServer(
            mapOf(
                "/ep1.mp4" to ep1File,
                "/ep2.mp4" to ep2File,
                "/ep3.mp4" to ep3File,
            ),
            nowMs = { clock.elapsedRealtime() },
        )
        server.start()
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val remotes = mutableListOf<RemoteVideo>()
        var player: ExoPlayer? = null
        var preloadManager: DefaultPreloadManager? = null
        val surfaceTexture = SurfaceTexture(0)
        val surface = Surface(surfaceTexture)
        val bgExec = Executors.newSingleThreadExecutor()
        val playbackThread = HandlerThread("test-exo-playback").apply { start() }

        try {
            val adapterFactory = CountingInMemoryCodecAdapterFactory()
            val hevcInfo = buildHevcCodecInfo(adaptive = true, supports1080p = true)
            val aacInfo = buildAacCodecInfo()
            val selector = MediaCodecSelector { mimeType, _, _ ->
                when (mimeType) {
                    MimeTypes.VIDEO_H265 -> listOf(hevcInfo)
                    MimeTypes.AUDIO_AAC -> listOf(aacInfo)
                    else -> emptyList()
                }
            }

            val extractorsFactory = if (useGaplessFix) {
                GaplessPlayback.createExtractorsFactory()
            } else {
                rawLegacyExtractorsFactory()
            }
            val loadControl = if (useGaplessFix) {
                GaplessPlayback.createLoadControl(isConstrainedRam = false)
            } else {
                legacyLoadControl(isConstrainedRam = false)
            }

            val renderersFactory: DefaultRenderersFactory = if (useGaplessFix) {
                object : GaplessRenderersFactory(context) {
                    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = adapterFactory
                    override fun buildAudioSink(
                        context: Context,
                        enableFloatOutput: Boolean,
                        enableAudioOutputPlaybackParams: Boolean,
                    ): AudioSink = ClockedTestAudioSink(clock)
                }
            } else {
                object : DefaultRenderersFactory(context) {
                    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = adapterFactory
                    override fun buildAudioSink(
                        context: Context,
                        enableFloatOutput: Boolean,
                        enableAudioOutputPlaybackParams: Boolean,
                    ): AudioSink = ClockedTestAudioSink(clock)
                }
            }.apply {
                setMediaCodecSelector(selector)
                setEnableDecoderFallback(true)
            }

            val preloadRangeMs = if (useGaplessFix) 2000L else 4000L
            val builder = DefaultPreloadManager.Builder(context) { _: Int ->
                DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(preloadRangeMs)
            }
                .setRenderersFactory(renderersFactory)
                .setLoadControl(loadControl)
                .setPreloadLooper(playbackThread.looper)
                .setClock(clock)

            val pm = builder.build()
            preloadManager = pm

            val epPaths = listOf("/ep1.mp4", "/ep2.mp4", "/ep3.mp4")
            val epIds = listOf("ep-1", "ep-2", "ep-3")
            val preloadedSources = mutableMapOf<String, PreloadMediaSource>()
            val periodCreateCounts = mutableMapOf<String, AtomicInteger>()
            val preloadCompleted = mutableSetOf<String>()
            val queuedNextIndex = AtomicInteger(0)

            fun makeRemote(idx: Int): RemoteVideo {
                val r = RemoteVideo(
                    http,
                    StreamInfo(server.url(epPaths[idx]), null, "1080P"),
                )
                remotes += r
                return r
            }

            fun buildCountingSource(idx: Int, remote: RemoteVideo): Pair<MediaItem, MediaSource> {
                val id = epIds[idx]
                val item = MediaItem.Builder()
                    .setMediaId(id)
                    .setUri("hongguotv://episode/$id")
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build()
                val rawSource = ProgressiveMediaSource.Factory({ VideoDataSource(remote) }, extractorsFactory)
                    .createMediaSource(item)
                val counter = AtomicInteger(0)
                periodCreateCounts[id] = counter
                val countingSource = object : WrappingMediaSource(rawSource) {
                    override fun createPeriod(
                        id: MediaSource.MediaPeriodId,
                        allocator: Allocator,
                        startPositionUs: Long,
                    ): MediaPeriod {
                        counter.incrementAndGet()
                        return super.createPeriod(id, allocator, startPositionUs)
                    }
                }
                return item to countingSource
            }

            // Prepare ep1 synchronously (mirrors MainActivity work { RemoteVideo.prepare() }).
            val ep1Remote = makeRemote(0).prepare()
            val (ep1Item, ep1Source) = buildCountingSource(0, ep1Remote)

            var initialReadySeen = false
            var bufferingDuringPlayback = 0
            var autoTransitions = 0
            var endedReached = false
            val playerError = AtomicReference<PlaybackException?>(null)
            val transitionTimesMs = CopyOnWriteArrayList<Long>()
            val claimedPreloadedIds = mutableSetOf<String>()
            val playingPeriodField = PreloadMediaSource::class.java.getDeclaredField("playingPreloadedMediaPeriodAndId").apply {
                isAccessible = true
            }

            fun recordIfPreloadedClaimed(epId: String?) {
                if (epId == null) return
                val pms = preloadedSources[epId] ?: return
                if (playingPeriodField.get(pms) != null) {
                    claimedPreloadedIds += epId
                }
            }

            fun triggerPreloadFor(nextIdx: Int, livePlayer: ExoPlayer) {
                if (nextIdx !in 1..2) return
                if (!queuedNextIndex.compareAndSet(nextIdx - 1, nextIdx)) return
                val nextRemote = makeRemote(nextIdx)
                // Warm first 512 KB off-main-thread just like MainActivity.maybePrefetch() -> RemoteVideo.warm().
                bgExec.submit {
                    nextRemote.warm(http)
                    Handler(Looper.getMainLooper()).post {
                        val (nextItem, nextSource) = buildCountingSource(nextIdx, nextRemote)
                        pm.add(nextSource, nextIdx)
                        pm.setCurrentPlayingIndex(nextIdx - 1)
                        pm.invalidate()
                    }
                }
            }

            val exo = builder.buildExoPlayer()
            player = exo
            exo.setVideoSurface(surface)
            exo.setVideoChangeFrameRateStrategy(
                if (useGaplessFix) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
                else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS,
            )

            pm.addListener(
                object : PreloadManagerListener {
                    override fun onCompleted(mediaItem: MediaItem) {
                        val id = mediaItem.mediaId
                        if (!preloadCompleted.add(id)) return
                        val preloaded = pm.getMediaSource(mediaItem) as? PreloadMediaSource ?: return
                        preloadedSources[id] = preloaded
                        // Mirrors MainActivity Stage-2 promotion: addMediaSource WITHOUT premature pm.remove!
                        exo.addMediaSource(preloaded)
                    }

                    override fun onError(exception: PreloadException) {
                        throw AssertionError("PreloadManager failed for ${exception.mediaItem.mediaId}", exception)
                    }
                },
            )

            exo.addListener(
                object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) {
                            if (!initialReadySeen) {
                                initialReadySeen = true
                                triggerPreloadFor(1, exo)
                            }
                        } else if (state == Player.STATE_BUFFERING) {
                            if (initialReadySeen) {
                                bufferingDuringPlayback++
                            }
                        } else if (state == Player.STATE_ENDED) {
                            endedReached = true
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            autoTransitions++
                            transitionTimesMs += clock.elapsedRealtime()
                            recordIfPreloadedClaimed(mediaItem?.mediaId)
                            val currentIdx = exo.currentMediaItemIndex
                            if (currentIdx == 1) {
                                triggerPreloadFor(2, exo)
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        playerError.set(error)
                    }
                },
            )

            exo.setMediaSource(ep1Source)
            exo.prepare()
            exo.playWhenReady = true

            // Drive Robolectric's main looper and playback HandlerThread looper until ep3 reaches STATE_ENDED.
            val mainShadow = Shadows.shadowOf(Looper.getMainLooper())
            val playbackShadow = Shadows.shadowOf(playbackThread.looper)
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            var step = 0
            while (!endedReached && playerError.get() == null && System.nanoTime() < deadlineNs) {
                mainShadow.idleFor(20, TimeUnit.MILLISECONDS)
                playbackShadow.idle()
                // Yield briefly so background OkHttp I/O threads serving RemoteVideo/VideoDataSource complete smoothly.
                if (step++ % 3 == 0) Thread.sleep(2)
            }
            playbackShadow.idle()
            mainShadow.idle()

            // Verify real PreloadMediaSource period reuse:
            // 1) PreloadMediaSource.playingPreloadedMediaPeriodAndId was non-null when ExoPlayer activated ep2 & ep3
            // 2) underlying WrappingMediaSource.createPeriod() was called ONLY ONCE (during preload, 0 rebuilds on play!)
            var reuseHits = 0
            for (epId in listOf("ep-2", "ep-3")) {
                recordIfPreloadedClaimed(epId)
                val creates = periodCreateCounts[epId]?.get() ?: -1
                if (epId in claimedPreloadedIds && creates == 1) {
                    reuseHits++
                }
            }

            // Count HTTP requests touching the incoming episode within [T_transition - 150ms, T_transition + 150ms]
            // on the shared playback clock.
            val httpLog = server.requestLogSnapshot()
            var boundaryCalls = 0
            for ((idx, transMs) in transitionTimesMs.withIndex()) {
                val incomingPath = epPaths.getOrNull(idx + 1) ?: continue
                boundaryCalls += httpLog.count { req ->
                    req.path == incomingPath && kotlin.math.abs(req.timestampMs - transMs) <= 150L
                }
            }

            return E2eRunMetrics(
                autoTransitionCount = autoTransitions,
                bufferingTransitionsDuringPlayback = bufferingDuringPlayback,
                videoCodecCreateCount = adapterFactory.videoCreateCount.get(),
                audioCodecCreateCount = adapterFactory.audioCreateCount.get(),
                preloadPeriodReuseHits = reuseHits,
                boundaryHttpCalls = boundaryCalls,
                totalHttpRequests = httpLog.size,
                endedReached = endedReached,
                playerError = playerError.get(),
            )
        } finally {
            player?.release()
            preloadManager?.release()
            playbackThread.quitSafely()
            remotes.forEach { runCatching { it.close() } }
            surface.release()
            surfaceTexture.release()
            bgExec.shutdownNow()
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
            server.stop()
        }
    }

    @Test
    fun tier2_gaplessProductionPipelineZeroCodecRecreationsZeroBufferingTwoReasonAutoTransitions() {
        val m = runEndToEndAutoNext(useGaplessFix = true)
        println(
            String.format(
                Locale.US,
                "GAPLESS_TIER2_FIXED|ended=%s|autoTransitions=%d|buffering=%d|videoCodecCreates=%d|audioCodecCreates=%d|preloadReuseHits=%d|boundaryHttpCalls=%d|totalHttp=%d",
                m.endedReached,
                m.autoTransitionCount,
                m.bufferingTransitionsDuringPlayback,
                m.videoCodecCreateCount,
                m.audioCodecCreateCount,
                m.preloadPeriodReuseHits,
                m.boundaryHttpCalls,
                m.totalHttpRequests,
            ),
        )
        assertTrue("Expected no ExoPlayer error, got ${m.playerError}", m.playerError == null)
        assertTrue("Expected playback to reach STATE_ENDED after ep3", m.endedReached)
        assertEquals("Expected 2 real REASON_AUTO transitions (ep1->ep2->ep3)", 2, m.autoTransitionCount)
        assertEquals("Expected 0 STATE_BUFFERING transitions during playback", 0, m.bufferingTransitionsDuringPlayback)
        assertEquals("Expected 1 video MediaCodec creation across all 3 episodes (0 teardowns)", 1, m.videoCodecCreateCount)
        assertEquals("Expected 1 audio MediaCodec creation across all 3 episodes (0 teardowns)", 1, m.audioCodecCreateCount)
        assertEquals("Expected both ep2 and ep3 to reuse PreloadMediaSource preloaded periods", 2, m.preloadPeriodReuseHits)
        assertEquals("Expected 0 boundary HTTP calls within +-150ms of REASON_AUTO transitions", 0, m.boundaryHttpCalls)
    }

    @Test
    fun legacyUnfixedPipelineReproducesCodecRecreationStutter() {
        val m = runEndToEndAutoNext(useGaplessFix = false)
        println(
            String.format(
                Locale.US,
                "GAPLESS_TIER2_LEGACY_CONTROL|ended=%s|autoTransitions=%d|buffering=%d|videoCodecCreates=%d|audioCodecCreates=%d|preloadReuseHits=%d|boundaryHttpCalls=%d|totalHttp=%d",
                m.endedReached,
                m.autoTransitionCount,
                m.bufferingTransitionsDuringPlayback,
                m.videoCodecCreateCount,
                m.audioCodecCreateCount,
                m.preloadPeriodReuseHits,
                m.boundaryHttpCalls,
                m.totalHttpRequests,
            ),
        )
        assertTrue("Expected negative control to complete playback cleanly (error=${m.playerError})", m.playerError == null)
        assertTrue("Expected negative control to reach STATE_ENDED", m.endedReached)
        assertEquals("Expected 2 transitions on negative control", 2, m.autoTransitionCount)
        assertTrue(
            "NEGATIVE CONTROL: Unfixed HEAD fbd2092 raw Mp4Extractor MUST reproduce audio MediaCodec teardown/recreation (got audioCodecCreateCount=${m.audioCodecCreateCount})",
            m.audioCodecCreateCount > 1,
        )
        assertTrue(
            "NEGATIVE CONTROL: Unfixed HEAD fbd2092 raw Mp4Extractor MUST reproduce video MediaCodec teardown/recreation (got videoCodecCreateCount=${m.videoCodecCreateCount})",
            m.videoCodecCreateCount > 1,
        )
    }

    // -------------------------------------------------------------------------
    // Real Media3 1.11.2 In-Memory MediaCodecAdapter + ClockedTestAudioSink +
    // Local In-Process HTTP Range Server
    // -------------------------------------------------------------------------

    private class CountingInMemoryCodecAdapterFactory : MediaCodecAdapter.Factory {
        val videoCreateCount = AtomicInteger(0)
        val audioCreateCount = AtomicInteger(0)

        override fun createAdapter(configuration: MediaCodecAdapter.Configuration): MediaCodecAdapter {
            val mime = configuration.format.sampleMimeType.orEmpty()
            val isVideo = mime.startsWith("video/")
            if (isVideo) videoCreateCount.incrementAndGet() else audioCreateCount.incrementAndGet()
            return InMemoryMediaCodecAdapter(configuration.format, isVideo)
        }
    }

    private class InMemoryMediaCodecAdapter(
        private val format: Format,
        private val isVideo: Boolean,
    ) : MediaCodecAdapter {
        private data class OutputFrame(val ptsUs: Long, val flags: Int, val size: Int)

        private val inputBuffers = Array(4) { ByteBuffer.allocate(2 * 1024 * 1024) }
        private val availableInputs = ArrayDeque<Int>().apply { for (i in 0 until 4) add(i) }
        private val outputBuffers = Array(4) { ByteBuffer.allocate(16 * 1024) }
        private val availableOutputs = ArrayDeque<Int>().apply { for (i in 0 until 4) add(i) }
        private val pendingOutputs = ArrayDeque<OutputFrame>()
        private var sentOutputFormat = false
        private val pcmFrameBytes = 1024 * (format.channelCount.takeIf { it > 0 } ?: 2) * 2
        private val outputFormat: MediaFormat = if (isVideo) {
            MediaFormat.createVideoFormat(
                format.sampleMimeType ?: MimeTypes.VIDEO_H265,
                format.width.takeIf { it > 0 } ?: 1080,
                format.height.takeIf { it > 0 } ?: 1920,
            )
        } else {
            MediaFormat.createAudioFormat(
                MimeTypes.AUDIO_RAW,
                format.sampleRate.takeIf { it > 0 } ?: 44100,
                format.channelCount.takeIf { it > 0 } ?: 2,
            ).apply {
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            }
        }

        override fun dequeueInputBufferIndex(): Int =
            if (availableInputs.isEmpty()) MediaCodec.INFO_TRY_AGAIN_LATER else availableInputs.removeFirst()

        override fun getInputBuffer(index: Int): ByteBuffer {
            val buf = inputBuffers[index]
            buf.clear()
            return buf
        }

        override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
            availableInputs.addLast(index)
            if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return
            val isEos = (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            val outSize = if (isVideo || isEos) 0 else pcmFrameBytes
            pendingOutputs.addLast(OutputFrame(presentationTimeUs, flags, outSize))
        }

        override fun queueSecureInputBuffer(
            index: Int,
            offset: Int,
            info: CryptoInfo,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            queueInputBuffer(index, offset, 0, presentationTimeUs, flags)
        }

        override fun dequeueOutputBufferIndex(info: MediaCodec.BufferInfo): Int {
            if (!sentOutputFormat) {
                sentOutputFormat = true
                return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            }
            if (pendingOutputs.isEmpty() || availableOutputs.isEmpty()) {
                return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            val frame = pendingOutputs.removeFirst()
            val outIdx = availableOutputs.removeFirst()
            val buf = outputBuffers[outIdx]
            buf.clear()
            buf.limit(frame.size)
            info.set(0, frame.size, frame.ptsUs, frame.flags)
            return outIdx
        }

        override fun getOutputFormat(): MediaFormat = outputFormat

        override fun getOutputBuffer(index: Int): ByteBuffer = outputBuffers[index]

        override fun releaseOutputBuffer(index: Int, render: Boolean) {
            availableOutputs.addLast(index)
        }

        override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) {
            availableOutputs.addLast(index)
        }

        override fun flush() {
            pendingOutputs.clear()
            availableInputs.clear()
            availableOutputs.clear()
            for (i in 0 until 4) {
                availableInputs.addLast(i)
                availableOutputs.addLast(i)
            }
        }

        override fun release() {
            pendingOutputs.clear()
        }

        override fun setOnFrameRenderedListener(
            listener: MediaCodecAdapter.OnFrameRenderedListener,
            handler: Handler,
        ) = Unit

        override fun setOutputSurface(surface: Surface) = Unit

        override fun detachOutputSurface() = Unit

        override fun setParameters(params: Bundle) = Unit

        override fun setVideoScalingMode(scalingMode: Int) = Unit

        override fun needsReconfiguration(): Boolean = false

        override fun getMetrics(): PersistableBundle = PersistableBundle()

        override fun subscribeToVendorParameters(names: List<String>) = Unit

        override fun unsubscribeFromVendorParameters(names: List<String>) = Unit
    }

    private class ClockedTestAudioSink(
        private val clock: Clock,
    ) : AudioSink {
        private var listener: AudioSink.Listener? = null
        private var playbackParams = PlaybackParameters.DEFAULT
        private var audioAttributes = AudioAttributes.DEFAULT
        private var skipSilence = false
        private var volume = 1f
        private var playing = false
        private var ended = false
        private var startedStream = false
        private var anchorStreamUs = 0L
        private var anchorClockMs = 0L
        private var writtenEndUs = 0L
        private var sampleRate = 44100
        private var channelCount = 2
        private var bytesPerFrame = 4

        override fun setListener(listener: AudioSink.Listener) {
            this.listener = listener
        }

        override fun supportsFormat(format: Format): Boolean =
            format.sampleMimeType == MimeTypes.AUDIO_RAW &&
                (format.pcmEncoding == C.ENCODING_PCM_16BIT || format.pcmEncoding == Format.NO_VALUE)

        override fun getFormatSupport(format: Format): Int =
            if (supportsFormat(format)) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            else AudioSink.SINK_FORMAT_UNSUPPORTED

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
            sampleRate = inputFormat.sampleRate.takeIf { it > 0 } ?: 44100
            channelCount = inputFormat.channelCount.takeIf { it > 0 } ?: 2
            bytesPerFrame = channelCount * 2
            ended = false
        }

        override fun configure(config: AudioSink.AudioSinkConfig) {
            configure(config.format, config.preferredBufferSizeOverride, null)
        }

        private fun livePositionUs(): Long {
            if (!startedStream) return AudioSink.CURRENT_POSITION_NOT_SET
            val elapsedMs = if (playing) (clock.elapsedRealtime() - anchorClockMs).coerceAtLeast(0L) else 0L
            val advancedUs = anchorStreamUs + (elapsedMs * 1000L * playbackParams.speed).toLong()
            return minOf(advancedUs, writtenEndUs)
        }

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
            if (!startedStream) return AudioSink.CURRENT_POSITION_NOT_SET
            val pos = livePositionUs()
            return if (sourceEnded && pos >= writtenEndUs) writtenEndUs else pos
        }

        override fun play() {
            if (!playing) {
                if (startedStream) {
                    anchorStreamUs = livePositionUs().coerceAtLeast(0L)
                    anchorClockMs = clock.elapsedRealtime()
                }
                playing = true
            }
        }

        override fun pause() {
            if (playing) {
                if (startedStream) {
                    anchorStreamUs = livePositionUs().coerceAtLeast(0L)
                    anchorClockMs = clock.elapsedRealtime()
                }
                playing = false
            }
        }

        override fun handleDiscontinuity() {
            startedStream = false
            ended = false
        }

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            val remaining = buffer.remaining()
            val frameDurationUs = if (remaining > 0 && bytesPerFrame > 0 && sampleRate > 0) {
                (remaining.toLong() / bytesPerFrame) * 1_000_000L / sampleRate
            } else {
                23_220L
            }
            if (!startedStream) {
                startedStream = true
                anchorStreamUs = presentationTimeUs
                anchorClockMs = clock.elapsedRealtime()
                writtenEndUs = presentationTimeUs + frameDurationUs
            } else {
                // Keep a modest 250ms virtual playback buffer ceiling so ExoPlayer consumes audio realistically
                // rather than draining the entire file instantaneously at t=0.
                val cur = livePositionUs()
                if (playing && presentationTimeUs - cur > 250_000L) {
                    return false
                }
                writtenEndUs = maxOf(writtenEndUs, presentationTimeUs + frameDurationUs)
            }
            buffer.position(buffer.limit())
            return true
        }

        override fun playToEndOfStream() {
            ended = true
        }

        override fun isEnded(): Boolean {
            if (!ended) return false
            if (!startedStream) return true
            return livePositionUs() >= writtenEndUs
        }

        override fun hasPendingData(): Boolean =
            startedStream && livePositionUs() < writtenEndUs

        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            if (startedStream) {
                anchorStreamUs = livePositionUs().coerceAtLeast(0L)
                anchorClockMs = clock.elapsedRealtime()
            }
            this.playbackParams = playbackParameters
        }

        override fun getPlaybackParameters(): PlaybackParameters = playbackParams

        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
            this.skipSilence = skipSilenceEnabled
        }

        override fun getSkipSilenceEnabled(): Boolean = skipSilence

        override fun setAudioAttributes(audioAttributes: AudioAttributes) {
            this.audioAttributes = audioAttributes
        }

        override fun getAudioAttributes(): AudioAttributes = audioAttributes

        override fun setAudioSessionId(audioSessionId: Int) = Unit

        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) = Unit

        override fun getAudioTrackBufferSizeUs(): Long = 250_000L

        override fun enableTunnelingV21() = Unit

        override fun disableTunneling() = Unit

        override fun setVolume(volume: Float) {
            this.volume = volume
        }

        override fun flush() {
            startedStream = false
            ended = false
            writtenEndUs = 0L
        }

        override fun reset() {
            flush()
            playing = false
        }
    }

    private data class RecordedHttpRequest(
        val path: String,
        val rangeHeader: String?,
        val timestampMs: Long,
    )

    private class LocalRangeHttpServer(
        private val filesByPath: Map<String, File>,
        private val nowMs: () -> Long,
    ) {
        private val running = AtomicBoolean(false)
        private val requests = CopyOnWriteArrayList<RecordedHttpRequest>()
        private var serverSocket: ServerSocket? = null
        private var acceptThread: Thread? = null
        private val pool: ExecutorService = Executors.newCachedThreadPool()

        val port: Int
            get() = requireNotNull(serverSocket).localPort

        fun url(path: String): String = "http://127.0.0.1:$port$path"

        fun requestLogSnapshot(): List<RecordedHttpRequest> = requests.toList()

        fun start() {
            val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            running.set(true)
            acceptThread = Thread({
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute { handleClient(client) }
                }
            }, "local-range-http-accept").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            running.set(false)
            runCatching { serverSocket?.close() }
            pool.shutdownNow()
        }

        private fun handleClient(socket: Socket) {
            socket.use { s ->
                s.soTimeout = 5000
                val reader = BufferedInputStream(s.getInputStream())
                val out = BufferedOutputStream(s.getOutputStream())
                while (running.get()) {
                    val reqLine = readLine(reader) ?: break
                    if (reqLine.isEmpty()) continue
                    val parts = reqLine.split(' ')
                    if (parts.size < 2) break
                    val method = parts[0]
                    val path = parts[1].substringBefore('?')
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val h = readLine(reader) ?: break
                        if (h.isEmpty()) break
                        val colon = h.indexOf(':')
                        if (colon > 0) {
                            headers[h.substring(0, colon).trim().lowercase(Locale.US)] =
                                h.substring(colon + 1).trim()
                        }
                    }
                    val rangeHeader = headers["range"]
                    requests += RecordedHttpRequest(path, rangeHeader, nowMs())
                    val file = filesByPath[path]
                    if (file == null || !file.isFile) {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        break
                    }
                    val total = file.length()
                    var start = 0L
                    var end = total - 1L
                    var isPartial = false
                    if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                        val spec = rangeHeader.removePrefix("bytes=").substringBefore(',')
                        val dash = spec.indexOf('-')
                        if (dash >= 0) {
                            val startStr = spec.substring(0, dash).trim()
                            val endStr = spec.substring(dash + 1).trim()
                            if (startStr.isNotEmpty()) start = startStr.toLong()
                            if (endStr.isNotEmpty()) end = minOf(endStr.toLong(), total - 1L)
                            isPartial = true
                        }
                    }
                    if (start < 0 || start >= total || end < start) {
                        out.write(
                            "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(),
                        )
                        out.flush()
                        break
                    }
                    val len = end - start + 1L
                    val status = if (isPartial) "206 Partial Content" else "200 OK"
                    val sb = StringBuilder()
                        .append("HTTP/1.1 ").append(status).append("\r\n")
                        .append("Content-Type: video/mp4\r\n")
                        .append("Accept-Ranges: bytes\r\n")
                        .append("Content-Length: ").append(len).append("\r\n")
                    if (isPartial) {
                        sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
                    }
                    sb.append("Connection: keep-alive\r\n\r\n")
                    out.write(sb.toString().toByteArray())
                    if (method != "HEAD") {
                        RandomAccessFile(file, "r").use { raf ->
                            raf.seek(start)
                            val buf = ByteArray(64 * 1024)
                            var remaining = len
                            while (remaining > 0L) {
                                val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                remaining -= read
                            }
                        }
                    }
                    out.flush()
                }
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            var sawAny = false
            while (true) {
                val b = input.read()
                if (b == -1) return if (sawAny) sb.toString() else null
                sawAny = true
                if (b == '\n'.code) {
                    if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                    return sb.toString()
                }
                sb.append(b.toChar())
            }
        }
    }
}
