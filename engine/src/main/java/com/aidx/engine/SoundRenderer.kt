@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.engine

import android.content.Context
import android.media.AudioManager
import android.media.Spatializer
import android.os.Build
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.Util
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class SoundProblem(message: String) : DecoderException(message)

/** Feeds [SoundDecoder] on Media3's decoder thread. Media3 fills the empty places of both lists itself. */
@Suppress("UNCHECKED_CAST")
internal class SoundPipe(format: Format) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, SoundProblem>(
    arrayOfNulls<DecoderInputBuffer>(16) as Array<DecoderInputBuffer>, arrayOfNulls<SimpleDecoderOutputBuffer>(16) as Array<SimpleDecoderOutputBuffer>,
) {
    private val decoder = SoundDecoder.open(format.sampleMimeType, format.initializationData.firstOrNull(), format.sampleRate.coerceAtLeast(0), format.channelCount.coerceAtLeast(0))
        ?: throw SoundProblem("${SoundFormats.label(format.sampleMimeType)} could not be started")
    @Volatile var rate = 0; private set
    @Volatile var channels = 0; private set
    private var damaged = 0

    init { setInitialInputBufferSize(if (format.maxInputSize > 0) format.maxInputSize else 24_576) }

    override fun getName() = "AIDX sound"
    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    override fun createOutputBuffer() = SimpleDecoderOutputBuffer { releaseOutputBuffer(it) }
    override fun createUnexpectedDecodeException(error: Throwable) = SoundProblem("Unexpected: ${error.message}")

    override fun decode(input: DecoderInputBuffer, output: SimpleDecoderOutputBuffer, reset: Boolean): SoundProblem? {
        if (reset) { decoder.flush(); damaged = 0 }
        val data = checkNotNull(input.data)
        val n = decoder.decode(data, data.position(), data.remaining())
        if (n == 0) {
            // A click is better than a film that stops. Only sound that never works is an error.
            if (++damaged >= 100) return SoundProblem("The sound is damaged")
            output.shouldBeSkipped = true
            return null
        }
        damaged = 0
        rate = decoder.rate; channels = decoder.channels
        val to = output.init(input.timeUs, n)
        decoder.take(to)
        to.position(0); to.limit(n)
        return null
    }

    override fun release() { super.release(); decoder.close() }
}

/** Dolby, DTS and other sound that phones often lack, and any common sound whose Android decoder failed. */
internal class SoundRenderer(handler: Handler, listener: AudioRendererEventListener, sink: AudioSink, private val tuning: Tuning) : DecoderAudioRenderer<SoundPipe>(handler, listener, sink) {
    override fun getName() = "AidxSoundRenderer"
    override fun supportsFormatInternal(format: Format): Int = when {
        !SoundDecoder.can(format.sampleMimeType) || !SoundFormats.take(format.sampleMimeType, tuning.sound) -> C.FORMAT_UNSUPPORTED_TYPE
        format.cryptoType != C.CRYPTO_TYPE_NONE || format.drmInitData != null -> C.FORMAT_UNSUPPORTED_DRM
        else -> C.FORMAT_HANDLED
    }
    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?) = SoundPipe(format)
    override fun getOutputFormat(decoder: SoundPipe): Format = Util.getPcmFormat(C.ENCODING_PCM_16BIT, decoder.channels, decoder.rate)
}

/** Runs [Voices] and [Room] on 16-bit sound. */
internal class VoiceStage(context: Context, private val voices: Voices, private val room: Room) : BaseAudioProcessor() {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private var input = ShortArray(0)
    private var output = ShortArray(0)
    private var channels = 2

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount !in 2..8) return AudioProcessor.AudioFormat.NOT_SET
        channels = inputAudioFormat.channelCount
        val out = voices.configure(inputAudioFormat.sampleRate, channels, keep = channels > 2 && spatial())
        room.leaveToAndroid = out > 2
        room.configure(inputAudioFormat.sampleRate, channels)
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, out, C.ENCODING_PCM_16BIT)
    }

    /** Headphones that place surround sound in the room get all channels. */
    private fun spatial(): Boolean = Build.VERSION.SDK_INT >= 32 && runCatching {
        val s = checkNotNull(audio).spatializer
        s.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE && s.isAvailable && s.isEnabled
    }.getOrDefault(false)

    override fun onFlush() = room.reset()

    override fun queueInput(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining() / 2
        if (n == 0) return
        if (input.size < n) { input = ShortArray(n); output = ShortArray(n) }
        inputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(input, 0, n)
        inputBuffer.position(inputBuffer.limit())
        val made = voices.process(input, n, output)
        if (!room.leaveToAndroid) room.process(input, made / 2, output, voices.strength)
        val out = replaceOutputBuffer(made * 2)
        out.asShortBuffer().put(output, 0, made)
        out.position(made * 2)
        out.flip()
    }
}
