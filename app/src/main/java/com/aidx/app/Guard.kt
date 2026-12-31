package com.aidx.app

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Rules for the parental PIN, free of Android so they can be tested directly. */
internal object PinRules {
    fun valid(pin: String) = pin.length in 4..8 && pin.all { it in '0'..'9' }

    fun seal(pin: String, salt: ByteArray = ByteArray(16).also(SecureRandom()::nextBytes)): String = hex(salt) + ":" + hex(hash(pin, salt))
    fun opens(pin: String, sealed: String): Boolean {
        val (salt, wanted) = sealed.split(':').takeIf { it.size == 2 } ?: return false
        return MessageDigest.isEqual(hex(hash(pin, bytes(salt))).toByteArray(), wanted.toByteArray())
    }
    /** How long to wait after wrong attempts: five are free, then ever longer. */
    fun waitMs(wrong: Int): Long = if (wrong < 5) 0 else (30_000L shl (wrong - 5).coerceAtMost(6))

    private fun hash(pin: String, salt: ByteArray) = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(pin.toCharArray(), salt, 60_000, 256)).encoded
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun bytes(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/** Keeps settings, network, private folder and deleting behind a PIN. Going back to the lists locks them again. */
internal class Guard(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aidx_guard", Context.MODE_PRIVATE)
    val on: Boolean get() = prefs.contains("pin")
    val locked: Boolean get() = on && !opened
    /** Milliseconds until the next attempt counts. A clock set back does not lock anyone out for longer than the wait itself. */
    fun waitMs(): Long { val w = PinRules.waitMs(prefs.getInt("wrong", 0)); return (prefs.getLong("at", 0) + w - System.currentTimeMillis()).coerceIn(0, w) }
    fun open(pin: String): Boolean {
        if (waitMs() > 0) return false
        val ok = PinRules.opens(pin, prefs.getString("pin", "").orEmpty())
        prefs.edit().putInt("wrong", if (ok) 0 else prefs.getInt("wrong", 0) + 1).putLong("at", System.currentTimeMillis()).commit()
        if (ok) opened = true
        return ok
    }
    fun set(pin: String) { require(PinRules.valid(pin)); prefs.edit().clear().putString("pin", PinRules.seal(pin)).apply(); opened = true }
    fun close() { opened = false }
    fun clear() = prefs.edit().clear().apply()
    /** A minute away is short enough to pick a file and too short to hand the phone over unlocked. */
    fun left() { leftAt = System.nanoTime() }
    fun back() { if (leftAt != 0L && System.nanoTime() - leftAt > 60_000_000_000L) opened = false; leftAt = 0L }
    private companion object { @Volatile var opened = false; @Volatile var leftAt = 0L }
}
