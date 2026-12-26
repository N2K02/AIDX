@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** Media3 video renderer backed by AIDX's decoder (CPU), screen stage (GPU) and filter (NPU). */
class AidxVideoRenderer(
    joiningMs: Long,
    handler: Handler?,
    listener: VideoRendererEventListener?,
    private val tuning: Tuning,
) : DecoderVideoRenderer(joiningMs, handler, listener, 50) {

    private var screen = 0L
    private val guard = ScreenGuard()

    override fun getName() = "AidxVideoRenderer"

    override fun supportsFormat(format: Format): Int {
        val codec = codecOf(format.sampleMimeType)
        return RendererCapabilities.create(
            when {
                codec == null || !AidxNative.available -> C.FORMAT_UNSUPPORTED_TYPE
                format.cryptoType != C.CRYPTO_TYPE_NONE || format.drmInitData != null -> C.FORMAT_UNSUPPORTED_DRM
                uncovered(codec, format) != null -> C.FORMAT_UNSUPPORTED_SUBTYPE
                // Android's renderer is next in line, so refusing here hands the video to the video chip.
                !tuning.accepts(format.width, format.height, format.frameRate) -> C.FORMAT_UNSUPPORTED_SUBTYPE
                else -> return RendererCapabilities.create(C.FORMAT_HANDLED, ADAPTIVE_NOT_SEAMLESS, TUNNELING_NOT_SUPPORTED)
            },
        )
    }

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?,
    ): Decoder<DecoderInputBuffer, out VideoDecoderOutputBuffer, out DecoderException> {
        val codec = codecOf(format.sampleMimeType) ?: throw DecoderException("Unexpected format")
        uncovered(codec, format)?.let { throw DecoderException("Not covered by AIDX: $it") }
        val cores = Runtime.getRuntime().availableProcessors()
        val most = Processors.maxThreads(cores)
        val frameMs = Processors.frameMs(format.frameRate)
        val bytes = if (format.bitrate > 0) format.bitrate / 8000f * frameMs else format.width * format.height * 0.0125f
        val known = tuning.costs.expect(codec, format.width, format.height, bytes)
        val threads = if (known != null) CostBook.threads(known, frameMs, most) else Processors.decoderThreads(cores, format.width, format.height, format.frameRate)
        EngineStats.reset()
        EngineStats.threads = threads
        return AidxDecoder(codec, format, configOf(format), threads, most, tuning)
    }

    override fun setDecoderOutputMode(outputMode: Int) = Unit

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        try {
            if (screen == 0L) screen = AidxNative.screenCreate()
            val sharpen = if (EngineStats.stage == EnhanceStage.GPU) SHARPEN else 0f
            val degrees = outputBuffer.format?.rotationDegrees ?: 0
            val began = android.os.SystemClock.elapsedRealtimeNanos()
            val note = AidxNative.screenDraw(screen, outputBuffer.decoderPrivate, surface, sharpen, degrees, tuning.look.values(tuning.compare),
                FileColour.space(outputBuffer.format?.colorInfo?.colorSpace ?: -1), FileColour.transfer(outputBuffer.format?.colorInfo?.colorTransfer ?: -1)).orEmpty()
            val ms = (android.os.SystemClock.elapsedRealtimeNanos() - began) / 1e6f
            EngineStats.screenMs = if (EngineStats.screenMs == 0f) ms else EngineStats.screenMs * 0.95f + ms * 0.05f
            EngineStats.gpuNote = note
            if (pictures++ % 12 == 0L) lookAtScreen()
            if (guard.broken(note)) throw DecoderException("GPU stage failed: $note")
        } finally {
            outputBuffer.release()
        }
    }

    private var pictures = 0L
    private val size = IntArray(2)
    private fun lookAtScreen() {
        val scene = FloatArray(11)
        val seen = AidxNative.screenSeen(screen, size, scene)
        EngineStats.screenWidth = size[0]; EngineStats.screenHeight = size[1]
        if (seen) EngineStats.scene = scene
    }

    override fun onDisabled() {
        super.onDisabled()
        // Detach from the surface so Android's decoder can use it next.
        if (screen != 0L) AidxNative.screenDestroy(screen)
        screen = 0L
    }

    companion object {
        private const val SHARPEN = 0.5f

        internal fun codecOf(mime: String?): Int? = when (mime) {
            MimeTypes.VIDEO_H264 -> AidxNative.CODEC_H264
            MimeTypes.VIDEO_H265 -> AidxNative.CODEC_HEVC
            MimeTypes.VIDEO_VP9 -> AidxNative.CODEC_VP9
            MimeTypes.VIDEO_AV1 -> AidxNative.CODEC_AV1
            MimeTypes.VIDEO_MJPEG -> AidxNative.CODEC_MJPEG
            else -> null
        }

        private fun configOf(format: Format): ByteArray? =
            format.initializationData.takeIf { it.isNotEmpty() }?.reduce { a, b -> a + b }

        /** Reason this stream is outside AIDX's coverage, or null when it is covered. */
        private fun uncovered(codec: Int, format: Format): String? =
            when (codec) {
                AidxNative.CODEC_H264 -> configOf(format)?.let(AidxNative::probeH264)
                AidxNative.CODEC_HEVC -> configOf(format)?.let(AidxNative::probeHevc)
                AidxNative.CODEC_AV1 -> configOf(format)?.let(AidxNative::probeAv1)
                AidxNative.CODEC_VP9 -> FileColour.vp9Gap(format.codecs)
                else -> null
            }
    }
}

/** Shifts the clock the video follows, which moves the sound against the picture. */
private class DelayedAudioSink(sink: AudioSink, private val tuning: Tuning) : ForwardingAudioSink(sink) {
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val at = super.getCurrentPositionUs(sourceEnded)
        return if (at == AudioSink.CURRENT_POSITION_NOT_SET) at else at + tuning.audioDelayMs * 1000L
    }
}

/** Runs the subtitle renderer on a shifted clock. Methods with a Java default body must be forwarded by hand. */
private class DelayedTextRenderer(private val inner: Renderer, private val tuning: Tuning) : Renderer by inner {
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) = inner.render(positionUs - tuning.subtitleDelayMs * 1000L, elapsedRealtimeUs)
    override fun getDurationToProgressUs(positionUs: Long, elapsedRealtimeUs: Long) = inner.getDurationToProgressUs(positionUs, elapsedRealtimeUs)
    override fun setPlaybackSpeed(currentPlaybackSpeed: Float, targetPlaybackSpeed: Float) = inner.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed)
    override fun enableMayRenderStartOfStream() = inner.enableMayRenderStartOfStream()
    override fun release() = inner.release()
}

/** Puts AIDX ahead of Android's decoder. Formats it does not cover fall through automatically. */
class AidxRenderersFactory(
    context: Context,
    private val useAidx: Boolean,
    private val tuning: Tuning,
) : DefaultRenderersFactory(context) {
    init { setEnableDecoderFallback(true) }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? =
        super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)?.let { DelayedAudioSink(it, tuning) }

    override fun buildTextRenderers(context: Context, output: TextOutput, outputLooper: Looper, extensionRendererMode: Int, out: ArrayList<Renderer>) {
        val made = ArrayList<Renderer>()
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, made)
        made.mapTo(out) { DelayedTextRenderer(it, tuning) }
    }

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
        if (useAidx) out.add(AidxVideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener, tuning))
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
    }
}
