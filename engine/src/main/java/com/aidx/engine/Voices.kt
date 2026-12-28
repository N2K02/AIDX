package com.aidx.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Folds surround sound into two channels without losing the dialogue, which films keep in the centre channel, and
 * makes voices clearer on request. Channels arrive in Android's order: left, right, centre, bass, back, sides.
 */
class Voices {
    /** 0 leaves the balance of the film, 1 puts voices clearly in front. */
    @Volatile var strength = 0f
    /** The voice network helps by itself where talk drowns in music or noise. */
    @Volatile var automatic = true
    /** How sure the network is that somebody speaks right now, 0 to 1; below 0 while it does not listen. */
    @Volatile var talk = -1f
    private var channels = 2
    private var stereo = true
    private var b0 = 0f; private var a1 = 0f; private var a2 = 0f
    private var x1 = 0f; private var x2 = 0f; private var y1 = 0f; private var y2 = 0f

    /** [keep]: the output plays all channels itself, such as headphones with spatial sound. Returns the number of channels that come out. */
    fun configure(rate: Int, channels: Int, keep: Boolean): Int {
        this.channels = channels
        stereo = !(keep && channels > 2)
        // A wide band around 1.6 kHz, where consonants are.
        val w = 2 * PI * 1600 / rate.coerceAtLeast(8000)
        val alpha = sin(w) / (2 * 0.6)
        b0 = (alpha / (1 + alpha)).toFloat(); a1 = (-2 * cos(w) / (1 + alpha)).toFloat(); a2 = ((1 - alpha) / (1 + alpha)).toFloat()
        x1 = 0f; x2 = 0f; y1 = 0f; y2 = 0f
        return if (!stereo || channels < 2) channels else 2
    }

    /** Works on whole frames; returns the number of samples written to [out]. */
    fun process(s: ShortArray, count: Int, out: ShortArray, strength: Float = this.strength): Int {
        val k = strength.coerceIn(0f, 1f)
        val n = channels
        val frames = count / n
        if (n < 2 || (n == 2 && k == 0f)) { System.arraycopy(s, 0, out, 0, frames * n); return frames * n }
        if (!stereo) {
            System.arraycopy(s, 0, out, 0, frames * n)
            val c = centre(n)
            if (c >= 0 && k > 0f) for (f in 0 until frames) out[f * n + c] = limit(s[f * n + c] / 32768f * (1 + k))
            return frames * n
        }
        val middle = HALF * (1 + 1.1f * k)
        val around = HALF * (1 - 0.45f * k)
        val c = centre(n)
        val rest = if (c >= 0) c + (if (n >= 6) 2 else 1) else 2 // back and side channels follow; the bass channel stays out, as in every fold-down
        // Loud passages in all channels at once would clip, so everything is a little lower.
        val total = 1 / (1 + (if (c >= 0) HALF else 0f) * 0.5f + if (n > rest) HALF * 0.35f else 0f)
        for (f in 0 until frames) {
            val i = f * n
            var l = s[i] / 32768f
            var r = s[i + 1] / 32768f
            if (n > 2) {
                val m = if (c >= 0) s[i + c] / 32768f * middle else 0f
                l += m; r += m
                if (n - rest == 1) { val b = s[i + rest] / 32768f * around * HALF; l += b; r += b }
                else if (n == 7) { // one behind, two at the sides
                    val b = s[i + 4] / 32768f * around * HALF
                    l += b + s[i + 5] / 32768f * around; r += b + s[i + 6] / 32768f * around
                } else { var at = rest; while (at + 1 < n) { l += s[i + at] / 32768f * around; r += s[i + at + 1] / 32768f * around; at += 2 } }
                l *= total; r *= total
            } else {
                // Two channels: voices are what both have in common, in the band where words are understood.
                val x = (l + r) * 0.5f
                val y = b0 * (x - x2) - a1 * y1 - a2 * y2
                x2 = x1; x1 = x; y2 = y1; y1 = y
                val side = (l - r) * 0.5f * (1 - 0.25f * k)
                val m = x + y * 0.9f * k
                l = m + side; r = m - side
            }
            out[f * 2] = limit(l); out[f * 2 + 1] = limit(r)
        }
        return frames * 2
    }

    private fun centre(n: Int) = if (n == 3 || n >= 5) 2 else -1
    /** Straight up to 80 %, then bending, so loud moments never crack. */
    private fun limit(x: Float): Short {
        val m = abs(x)
        val y = if (m <= KNEE) x else (KNEE + (1 - KNEE) * tanh((m - KNEE) / (1 - KNEE))) * if (x < 0) -1 else 1
        return Math.round(y * 32767f).coerceIn(-32768, 32767).toShort()
    }
    private companion object { const val HALF = 0.7071f; const val KNEE = 0.8f }
}
