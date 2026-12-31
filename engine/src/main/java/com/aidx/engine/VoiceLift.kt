package com.aidx.engine

/** The network that finds voices; see voice.h. It lives in the library of the sound decoders. */
internal object VoiceNative {
    val available: Boolean get() = SoundNative.available
    external fun open(rate: Int): Long
    external fun process(handle: Long, input: ShortArray, count: Int, strength: Float, automatic: Boolean, listen: Boolean): Int
    external fun take(handle: Long, to: ShortArray)
    external fun talk(handle: Long): Float
    external fun reset(handle: Long)
    external fun close(handle: Long)
}
