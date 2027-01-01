package com.aidx.engine

/** Bounded UTF-8 validation before decoding already supplied subtitle bytes.
 * Null means native unavailable; callers use their strict managed decoder. */
object Utf8Native {
    private external fun validateNative(bytes: ByteArray): Int
    private val available by lazy {
        try {
            System.loadLibrary("aidx")
            validateNative("ASCII".toByteArray(Charsets.UTF_8)) == 2 &&
                validateNative("🧪".toByteArray(Charsets.UTF_8)) == 1 &&
                validateNative(byteArrayOf(0xC0.toByte(),0x80.toByte())) == 0
        } catch (_: LinkageError) { false } catch (_: SecurityException) { false }
    }
    enum class Kind { INVALID, UNICODE, ASCII }

    fun valid(bytes: ByteArray): Boolean? = classify(bytes)?.let { it != Kind.INVALID }

    fun classify(bytes: ByteArray): Kind? {
        if (bytes.size>5_000_000 || !available) return null
        return try {
            when (validateNative(bytes)) { 2 -> Kind.ASCII; 1 -> Kind.UNICODE; 0 -> Kind.INVALID; else -> null }
        } catch (_: LinkageError) { null } catch (_: SecurityException) { null }
    }
}
