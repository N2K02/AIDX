package com.aidx.engine

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Evens out loudness: quiet speech comes up, explosions come down. Works on 16-bit samples in place, ten
 * milliseconds at a time, and never clips. With [strength] 0 the sound passes unchanged.
 */
class Leveller {
    /** 0 leaves the sound alone, 1 is for the night. */
    @Volatile var strength = 0f
    /** Amplification right now in decibels. */
    var gainDb = 0f; private set

    private var channels = 2
    private var block = 480
    private var usualDb = TARGET_DB // loudness of the last seconds, silence not counted
    private var heard = false

    fun configure(rate: Int, channels: Int) { this.channels = channels.coerceAtLeast(1); block = (rate / 100).coerceAtLeast(1) }

    /** Any number of whole frames, [count] samples from the start of [s]. */
    fun process(s: ShortArray, count: Int) {
        var at = 0
        while (at < count) {
            val n = minOf(block * channels, count - at)
            piece(s, at, n)
            at += n
        }
    }

    private fun piece(s: ShortArray, from: Int, n: Int) {
        val k = strength.coerceIn(0f, 1f)
        if (k == 0f && gainDb == 0f) return
        var sum = 0.0
        for (i in from until from + n) sum += s[i].toDouble() * s[i]
        val db = (10 * log10(sum / n / (32768.0 * 32768.0) + 1e-10)).toFloat()
        if (db > SILENCE_DB) {
            // Learns the usual loudness quickly at first, then over a few seconds.
            if (!heard) { heard = true; usualDb = db } else usualDb += (db - usualDb) * if (db > usualDb) 0.01f else 0.004f
        }
        var want = if (heard) (TARGET_DB - usualDb).coerceIn(-6f, 10f) * k else 0f
        val over = db + want - LOUD_DB
        if (over > 0f) want -= over * 0.6f * k
        val next = if (want < gainDb) maxOf(want, gainDb - 3f) else minOf(want, gainDb + 0.08f)
        val a = 10f.pow(gainDb / 20)
        val b = 10f.pow(next / 20)
        gainDb = if (abs(next) < 0.01f && k == 0f) 0f else next
        val frames = n / channels
        for (f in 0 until frames) {
            val g = a + (b - a) * (f + 1) / frames // no steps between pieces
            for (c in 0 until channels) {
                val i = from + f * channels + c
                val x = s[i] / 32768f * g
                val m = abs(x)
                val y = if (m <= KNEE) x else (KNEE + (1 - KNEE) * tanh((m - KNEE) / (1 - KNEE))) * if (x < 0) -1 else 1
                s[i] = Math.round(y * 32767f).coerceIn(-32768, 32767).toShort()
            }
        }
    }

    companion object {
        const val TARGET_DB = -21f
        const val SILENCE_DB = -52f
        const val LOUD_DB = -13f
        const val KNEE = 0.8f
    }
}
