@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.engine

import android.content.Context
import android.os.Handler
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
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** Media3 video renderer backed by AIDX's decoder (CPU), screen stage (GPU) and filter (NPU). */
class AidxVideoRenderer(
    joiningMs: Long,
    handler: Handler?,
    listener: VideoRendererEventListener?,
    private val enhance: () -> EnhanceMode,
) : DecoderVideoRenderer(joiningMs, handler, listener, 50) {

    private var screen = 0L

    override fun getName() = "AidxVideoRenderer"

    override fun supportsFormat(format: Format): Int {
        val codec = codecOf(format.sampleMimeType)
        return RendererCapabilities.create(
            when {
                codec == null || !AidxNative.available -> C.FORMAT_UNSUPPORTED_TYPE
                format.cryptoType != C.CRYPTO_TYPE_NONE || format.drmInitData != null -> C.FORMAT_UNSUPPORTED_DRM
                uncovered(codec, format) != null -> C.FORMAT_UNSUPPORTED_SUBTYPE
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
        val threads = Processors.decoderThreads(Runtime.getRuntime().availableProcessors(), format.width, format.height, format.frameRate)
        EngineStats.reset()
        EngineStats.threads = threads
        return AidxDecoder(codec, format, configOf(format), threads, enhance)
    }

    override fun setDecoderOutputMode(outputMode: Int) = Unit

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        try {
            if (screen == 0L) screen = AidxNative.screenCreate()
            val sharpen = if (EngineStats.stage == EnhanceStage.GPU) SHARPEN else 0f
            EngineStats.gpuNote = AidxNative.screenDraw(screen, outputBuffer.decoderPrivate, surface, sharpen).orEmpty()
        } finally {
            outputBuffer.release()
        }
    }

    override fun onDisabled() {
        super.onDisabled()
        // Detach from the surface so Android's decoder can use it next.
        if (screen != 0L) AidxNative.screenDestroy(screen)
        screen = 0L
    }

    companion object {
        private const val SHARPEN = 0.5f

        private fun codecOf(mime: String?): Int? = when (mime) {
            MimeTypes.VIDEO_H264 -> AidxNative.CODEC_H264
            MimeTypes.VIDEO_MJPEG -> AidxNative.CODEC_MJPEG
            else -> null
        }

        private fun configOf(format: Format): ByteArray? =
            format.initializationData.takeIf { it.isNotEmpty() }?.reduce { a, b -> a + b }

        /** Reason this stream is outside AIDX's coverage, or null when it is covered. */
        private fun uncovered(codec: Int, format: Format): String? =
            if (codec == AidxNative.CODEC_H264) configOf(format)?.let(AidxNative::probeH264) else null
    }
}

/** Puts AIDX ahead of Android's decoder. Formats it does not cover fall through automatically. */
class AidxRenderersFactory(
    context: Context,
    private val useAidx: Boolean,
    private val enhance: () -> EnhanceMode,
) : DefaultRenderersFactory(context) {
    init { setEnableDecoderFallback(true) }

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
        if (useAidx) out.add(AidxVideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener, enhance))
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
    }
}
