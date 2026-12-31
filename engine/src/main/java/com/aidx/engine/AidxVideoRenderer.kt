@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Media3 video renderer backed by AIDX's decoder (CPU), screen stage (GPU) and filter (NPU). */
class AidxVideoRenderer(
    private val codecContext: Context,
    joiningMs: Long,
    handler: Handler?,
    listener: VideoRendererEventListener?,
    private val tuning: Tuning,
) : DecoderVideoRenderer(joiningMs, handler, listener, 50) {

    private var screen = 0L
    private val guard = ScreenGuard()

    private val pacer = Pacer()
    private var positionUs = 0L
    private var sampledNs = 0L
    private var speed = 1f

    override fun getName() = "AidxVideoRenderer"

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        this.positionUs = positionUs
        sampledNs = System.nanoTime() - (android.os.SystemClock.elapsedRealtime() * 1000 - elapsedRealtimeUs).coerceIn(0, 50_000) * 1000
        super.render(positionUs, elapsedRealtimeUs)
    }
    override fun setPlaybackSpeed(currentPlaybackSpeed: Float, targetPlaybackSpeed: Float) {
        super.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed)
        speed = currentPlaybackSpeed
        pacer.forget()
    }
    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        pacer.forget()
        super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
    }
    override fun onStarted() { pacer.forget(); super.onStarted() }

    override fun supportsFormat(format: Format): Int {
        val codec = codecOf(format.sampleMimeType)
        return RendererCapabilities.create(
            when {
                codec == null || !AidxNative.available -> C.FORMAT_UNSUPPORTED_TYPE
                tuning.refuse -> C.FORMAT_UNSUPPORTED_SUBTYPE
                format.cryptoType != C.CRYPTO_TYPE_NONE || format.drmInitData != null -> C.FORMAT_UNSUPPORTED_DRM
                uncovered(codec, format) != null -> C.FORMAT_UNSUPPORTED_SUBTYPE
                // Android's renderer is next in line, so refusing here hands the video to the video chip.
                !tuning.accepts(Tuning.Ask(codec, format.width, format.height, format.frameRate, format.bitrate) { chipCan(codecContext, format) }) -> C.FORMAT_UNSUPPORTED_SUBTYPE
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
        val most = Processors.maxThreads(cores, codec)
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
            // The network already adds what sharpening would only guess, but the clean-up before it is needed either way.
            val sharpen = when (EngineStats.stage) { EnhanceStage.GPU -> tuning.sharpness; EnhanceStage.NPU -> tuning.sharpness * 0.5f; else -> 0f }
            val due = if (state == Renderer.STATE_STARTED) pacer.due(System.nanoTime(), sampledNs, positionUs, outputBuffer.timeUs, speed) else 0L
            val degrees = outputBuffer.format?.rotationDegrees ?: 0
            val began = android.os.SystemClock.elapsedRealtimeNanos()
            val note = AidxNative.screenDraw(screen, outputBuffer.decoderPrivate, surface, sharpen, degrees, tuning.look.values(tuning.compare, tuning.crop),
                FileColour.space(outputBuffer.format?.colorInfo?.colorSpace ?: -1), FileColour.transfer(outputBuffer.format?.colorInfo?.colorTransfer ?: -1), due).orEmpty()
            val ms = (android.os.SystemClock.elapsedRealtimeNanos() - began) / 1e6f
            EngineStats.screenMs = if (EngineStats.screenMs == 0f) ms else EngineStats.screenMs * 0.95f + ms * 0.05f
            EngineStats.gpuNote = note
            if (pictures++ % 12 == 0L) lookAtScreen(screen, size)
            matcher.match(surface, EngineStats.fps)
            if (guard.broken(note)) throw DecoderException("GPU stage failed: $note")
        } finally {
            outputBuffer.release()
        }
    }

    private var pictures = 0L
    private val size = IntArray(2)
    private val matcher = ScreenMatcher()

    override fun onDisabled() {
        super.onDisabled()
        // Detach from the surface so Android's decoder can use it next.
        if (screen != 0L) AidxNative.screenDestroy(screen)
        screen = 0L
        matcher.forget()
    }

    companion object {
        /** The phone has a video chip for this format, size and speed. Software decoders would not help. */
        private fun chipCan(context: Context, format: Format): Boolean = runCatching {
            MediaCodecUtil.getDecoderInfos(checkNotNull(format.sampleMimeType), false, false).any { it.hardwareAccelerated && it.isFormatSupported(context, format) }
        }.getOrDefault(false)

        internal fun codecOf(mime: String?): Int? = when (mime) {
            MimeTypes.VIDEO_H264 -> AidxNative.CODEC_H264
            MimeTypes.VIDEO_H265 -> AidxNative.CODEC_HEVC
            MimeTypes.VIDEO_VP9 -> AidxNative.CODEC_VP9
            MimeTypes.VIDEO_AV1 -> AidxNative.CODEC_AV1
            MimeTypes.VIDEO_MJPEG -> AidxNative.CODEC_MJPEG
            MimeTypes.VIDEO_MPEG, MimeTypes.VIDEO_MPEG2 -> AidxNative.CODEC_MPEG2
            MimeTypes.VIDEO_MP4V, MimeTypes.VIDEO_DIVX -> AidxNative.CODEC_MPEG4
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

/** Runs the [Leveller] on ordinary 16-bit sound. Anything else, such as sound decoded by a receiver, passes by. */
private class LevellerStage(private val leveller: Leveller) : BaseAudioProcessor() {
    private var samples = ShortArray(0)
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        leveller.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }
    override fun queueInput(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining() / 2
        if (n == 0) return
        if (samples.size < n) samples = ShortArray(n)
        inputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(samples, 0, n)
        inputBuffer.position(inputBuffer.limit())
        leveller.process(samples, n)
        val out = replaceOutputBuffer(n * 2)
        out.asShortBuffer().put(samples, 0, n)
        out.position(n * 2)
        out.flip()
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

/** Puts AIDX ahead of the video chip, whose pictures AIDX draws as well. Formats it does not cover fall through automatically. */
class AidxRenderersFactory(
    context: Context,
    private val tuning: Tuning,
) : DefaultRenderersFactory(context) {
    init { setEnableDecoderFallback(true) }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink? =
        DelayedAudioSink(
            DefaultAudioSink.Builder(context).setEnableFloatOutput(enableFloatOutput).setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                .setAudioProcessors(arrayOf(VoiceStage(context, tuning.voices, tuning.room), LevellerStage(tuning.leveller))).build(),
            tuning,
        )

    override fun buildAudioRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        audioSink: AudioSink, eventHandler: Handler, eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
    ) {
        out.add(SoundRenderer(eventHandler, eventListener, audioSink, tuning)) // asked first, and modest about what Android does well
        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
    }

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
        out.add(AidxVideoRenderer(context, allowedVideoJoiningTimeMs, eventHandler, eventListener, tuning))
        out.add(
            ChipRenderer(
                MediaCodecVideoRenderer.Builder(context).setCodecAdapterFactory(codecAdapterFactory).setMediaCodecSelector(mediaCodecSelector)
                    .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs).setEnableDecoderFallback(enableDecoderFallback)
                    .setEventHandler(eventHandler).setEventListener(eventListener).setMaxDroppedFramesToNotify(50),
                tuning,
            ),
        )
    }
}
