package com.aidx.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LevellerTest {
    private fun tone(seconds: Float, db: Float, rate: Int = 48_000): ShortArray {
        val a = Math.pow(10.0, db / 20.0) * sqrt(2.0) * 32768
        return ShortArray((seconds * rate).toInt() * 2) { (a * sin(2 * PI * 440 * (it / 2) / rate)).coerceIn(-32768.0, 32767.0).toInt().toShort() }
    }
    private fun level(s: ShortArray, from: Int = s.size / 2) = (from until s.size).sumOf { s[it].toDouble() * s[it] }.let { (10 * log10(it / (s.size - from) / (32768.0 * 32768.0))).toFloat() }
    private fun Leveller.run(s: ShortArray, piece: Int = 3000): ShortArray {
        val out = s.copyOf(); var at = 0
        while (at < out.size) { val n = minOf(piece, out.size - at); val b = out.copyOfRange(at, at + n); process(b, n); b.copyInto(out, at); at += n }
        return out
    }
    private fun night() = Leveller().apply { configure(48_000, 2); strength = 1f }

    @Test fun switchedOffChangesNothing() {
        val s = tone(1f, -40f); val l = Leveller().apply { configure(48_000, 2) }
        assertTrue(s.contentEquals(l.run(s)))
    }
    @Test fun quietSpeechComesUp() { val s = tone(8f, -36f); assertEquals(-26f, level(night().run(s)), 1f) }
    @Test fun aSuddenNoiseComesDown() {
        val l = night(); l.run(tone(8f, -30f))
        val out = l.run(tone(1f, -6f))
        assertTrue("${level(out)}", level(out) < -9f)
    }
    @Test fun itNeverClipsOrTurnsOver() {
        val l = night(); l.run(tone(8f, -40f))
        val loud = tone(0.5f, -3f); val out = l.run(loud)
        for (i in out.indices) if (abs(loud[i].toInt()) > 500) assertTrue(loud[i] > 0 == out[i] > 0)
    }
    @Test fun silenceIsNotPumpedUp() {
        val l = night(); l.run(tone(5f, -24f)); val before = l.gainDb
        l.run(ShortArray(48_000 * 2 * 5))
        assertEquals(before, l.gainDb, 1f)
    }
    @Test fun theGainHasNoSteps() {
        // A constant input shows the gain itself.
        val l = night(); val out = l.run(ShortArray(48_000 * 2 * 4) { 600 }, piece = 777 * 2)
        for (i in 2 until out.size) assertTrue(abs(out[i] - out[i - 2]) <= 3)
        assertTrue(out.last() > 900)
    }
    @Test fun switchingOffFadesOut() {
        val l = night(); l.run(tone(6f, -36f)); l.strength = 0f; l.run(tone(4f, -36f))
        assertEquals(0f, l.gainDb, 0f)
    }
}
