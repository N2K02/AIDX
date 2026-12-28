package com.aidx.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Raw bridge to the sound decoders, in a library of its own. */
internal object SoundNative {
    val available: Boolean = runCatching { System.loadLibrary("aidx_sound") }.isSuccess
    external fun open(name: String, config: ByteArray?, rate: Int, channels: Int): Long
    external fun decode(handle: Long, data: ByteBuffer, offset: Int, size: Int): Int
    external fun take(handle: Long, to: ByteBuffer)
    external fun rate(handle: Long): Int
    external fun channels(handle: Long): Int
    external fun flush(handle: Long)
    external fun close(handle: Long)
}

/** Which sounds AIDX decodes itself. Android goes first where a phone can do it. */
object SoundFormats {
    /** The decoder's name for a Media3 or Android sound type, or null. */
    fun decoder(mime: String?): String? = when (mime?.lowercase()?.substringBefore(';')?.trim()) {
        "audio/ac3" -> "ac3"
        "audio/eac3", "audio/eac3-joc" -> "eac3"
        "audio/vnd.dts", "audio/vnd.dts.hd", "audio/vnd.dts.uhd" -> "dca"
        "audio/true-hd" -> "truehd"
        "audio/mpeg-l1" -> "mp1"
        "audio/mpeg-l2" -> "mp2"
        "audio/alac" -> "alac"
        else -> null
    }
    /** A name people know, for messages. */
    fun label(mime: String?): String = when (decoder(mime)) {
        "ac3" -> "Dolby Digital"; "eac3" -> "Dolby Digital Plus"; "dca" -> "DTS"; "truehd" -> "Dolby TrueHD"; "mp1", "mp2" -> "MPEG sound"; "alac" -> "Apple Lossless"
        else -> mime?.substringAfter('/')?.uppercase() ?: "unknown"
    }
    /** Setup data in the form the decoder expects. Players keep only the inner part of Apple's. */
    fun config(decoder: String, data: ByteArray?): ByteArray? = when {
        data == null || data.isEmpty() -> null
        decoder != "alac" -> null // the others carry everything in their packets
        data.size >= 12 && String(data, 4, 4, Charsets.US_ASCII) == "alac" -> data
        else -> ByteBuffer.allocate(12 + data.size).order(ByteOrder.BIG_ENDIAN).putInt(12 + data.size).put("alac".toByteArray()).putInt(0).put(data).array()
    }
}

/** Turns packets into 16-bit sound. For one thread at a time. */
class SoundDecoder private constructor(private var handle: Long) : AutoCloseable {
    val rate: Int get() = SoundNative.rate(handle)
    val channels: Int get() = SoundNative.channels(handle)

    /** [data] must be a direct buffer. Bytes of sound now ready for [take]; 0 for a damaged packet. */
    fun decode(data: ByteBuffer, offset: Int, size: Int): Int = SoundNative.decode(handle, data, offset, size).coerceAtLeast(0) * 2
    fun take(to: ByteBuffer) = SoundNative.take(handle, to)
    fun flush() = SoundNative.flush(handle)
    override fun close() { if (handle != 0L) SoundNative.close(handle); handle = 0 }

    companion object {
        fun can(mime: String?) = SoundFormats.decoder(mime) != null && SoundNative.available
        fun open(mime: String?, config: ByteArray?, rate: Int, channels: Int): SoundDecoder? {
            val name = SoundFormats.decoder(mime) ?: return null
            if (!SoundNative.available) return null
            return SoundNative.open(name, SoundFormats.config(name, config), rate, channels).takeIf { it != 0L }?.let(::SoundDecoder)
        }
    }
}
