package com.aidx.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundTest {
    @Test fun everySoundTypeFindsItsDecoder() {
        assertEquals("ac3", SoundFormats.decoder("audio/ac3")); assertEquals("eac3", SoundFormats.decoder("audio/eac3-joc"))
        assertEquals("dca", SoundFormats.decoder("audio/vnd.dts.hd;profile=lbr")); assertEquals("truehd", SoundFormats.decoder("audio/true-hd")); assertEquals("mp2", SoundFormats.decoder("audio/mpeg-L2"))
        assertNull(SoundFormats.decoder("audio/opus")); assertNull(SoundFormats.decoder(null))
        assertEquals("DTS", SoundFormats.label("audio/vnd.dts")); assertEquals("AC4", SoundFormats.label("audio/ac4"))
    }

    @Test fun appleSetupDataGetsItsHeaderOnce() {
        val inner = ByteArray(24) { it.toByte() }
        val c = checkNotNull(SoundFormats.config("alac", inner))
        assertEquals(36, c.size); assertEquals(36, c[3].toInt()); assertEquals("alac", String(c, 4, 4))
        assertTrue(c.contentEquals(SoundFormats.config("alac", c))); assertNull(SoundFormats.config("ac3", inner))
    }

    @Test fun eachSoundDecoderStandsInForTheOther() {
        assertTrue(SoundFormats.take("audio/ac3", 0) && SoundFormats.take("audio/ac3", 1)); assertTrue("ours failed", !SoundFormats.take("audio/ac3", 2))
        assertTrue("Android does this well", !SoundFormats.take("audio/mp4a-latm", 0) && !SoundFormats.take("audio/mpeg", 2)); assertTrue(SoundFormats.take("audio/mp4a-latm", 1) && SoundFormats.take("audio/flac", 1))
        assertTrue("unknown", (0..2).none { SoundFormats.take("audio/opus", it) })
        val c = byteArrayOf(17, 144.toByte()); assertTrue(c.contentEquals(SoundFormats.config("aac", c)))
    }

    private fun fold(channels: Int, loud: Int, strength: Float = 0f, keep: Boolean = false, level: Int = 8000): Pair<Int, ShortArray> {
        val v = Voices().apply { this.strength = strength }
        val n = v.configure(48_000, channels, keep)
        val s = ShortArray(channels * 480) { if (it % channels == loud) (level * sin(2 * PI * 1000 * (it / channels) / 48_000)).toInt().toShort() else 0 }
        val out = ShortArray(s.size)
        val made = v.process(s, s.size, out)
        return n to out.copyOf(made)
    }
    private fun peak(s: ShortArray, c: Int) = s.filterIndexed { i, _ -> i % 2 == c }.maxOf { abs(it.toInt()) }

    @Test fun surroundFoldsIntoTwoChannels() {
        for (channels in 3..8) for (c in 0 until channels) {
            val (n, out) = fold(channels, c)
            assertEquals(2, n); assertEquals(960, out.size)
            val l = peak(out, 0); val r = peak(out, 1)
            when {
                channels >= 6 && c == 3 -> assertTrue("bass stays out", l == 0 && r == 0)
                c == 0 -> assertTrue(l > 3000 && r == 0)
                c == 1 -> assertTrue(l == 0 && r > 3000)
                c == 2 && channels != 4 || channels == 7 && c == 4 -> assertTrue("$channels/$c in the middle", l == r && l > 1500)
                else -> assertTrue("$channels/$c on one side", (l == 0) != (r == 0))
            }
        }
    }

    @Test fun clearerVoicesLiftTheCentreAndLowerTheRest() {
        assertTrue(peak(fold(6, 2, 1f).second, 0) > peak(fold(6, 2).second, 0) * 1.8)
        assertTrue(peak(fold(6, 4, 1f).second, 0) < peak(fold(6, 4).second, 0) * 0.7)
        // Without a centre channel, words are what both sides share.
        val v = Voices().apply { strength = 1f; configure(48_000, 2, false) }
        val s = ShortArray(9600) { (4000 * sin(2 * PI * 1600 * (it / 2) / 48_000)).toInt().toShort() }
        val out = ShortArray(9600); v.process(s, s.size, out)
        assertTrue(out.drop(4800).maxOf { it.toInt() } > 6000)
    }

    @Test fun ordinarySoundIsUntouchedAndLoudSoundNeverCracks() {
        val s = ShortArray(1000) { (it * 37 % 60000 - 30000).toShort() }
        val out = ShortArray(1000)
        assertEquals(2, Voices().configure(44_100, 2, false)); Voices().apply { configure(44_100, 2, false) }.process(s, 1000, out)
        assertTrue(s.contentEquals(out))
        val v = Voices().apply { strength = 1f; configure(48_000, 6, false) }
        val all = ShortArray(6000) { if (it / 6 % 2 == 0) 32767 else -32768 }
        val folded = ShortArray(6000); val n = v.process(all, 6000, folded)
        for (i in 0 until n) assertTrue("no wrap-around", (folded[i] > 0) == (i / 2 % 2 == 0))
    }

    @Test fun spatialHeadphonesGetEveryChannel() {
        val (n, out) = fold(6, 4, 0f, keep = true)
        assertEquals(6, n); assertEquals(2880, out.size)
    }
}

class SoundPrintTest {
    private val rate = SoundPrint.RATE
    /** Something like music or speech: a few tones that change every quarter second. */
    private fun sound(seconds: Int, seed: Int) = java.util.Random(seed.toLong()).let { r ->
        val out = FloatArray(seconds * rate)
        for (block in 0 until seconds * 4) {
            val f = DoubleArray(5) { 300 + r.nextDouble() * 3000 }; val a = DoubleArray(5) { r.nextDouble() * 0.12 }
            for (i in 0 until rate / 4) { var v = 0.0; for (k in 0 until 5) v += a[k] * sin(2 * PI * f[k] * i / rate); out[block * rate / 4 + i] = v.toFloat() }
        }
        out
    }
    private fun print(vararg parts: FloatArray) = SoundPrint.Maker().apply { parts.forEach { p -> var at = 0; while (at < p.size) { val n = minOf(7001, p.size - at); add(p.copyOfRange(at, at + n), n); at += n } } }.print()

    @Test fun theSharedOpeningIsFoundInBothEpisodes() {
        val intro = sound(30, 1)
        val noise = java.util.Random(5)
        val other = FloatArray(intro.size) { intro[it] * 0.6f + (noise.nextFloat() - 0.5f) * 0.02f } // another encoding, quieter
        val a = print(sound(41, 2), intro, sound(60, 3))
        val b = print(sound(12, 4).copyOf(12 * rate + 333), other, sound(70, 6))
        val m = checkNotNull(SoundPrint.shared(a, b))
        assertTrue("$m", abs(m.aMs.first - 41_000) < 1500 && abs(m.aMs.last - 71_000) < 1500)
        assertTrue("$m", abs(m.bMs.first - 12_000) < 1500 && abs(m.bMs.last - 42_000) < 1500)
    }

    @Test fun differentSoundSilenceAndWholeCopiesAreNoOpening() {
        assertNull(SoundPrint.shared(print(sound(80, 2)), print(sound(80, 3))))
        assertNull(SoundPrint.shared(print(FloatArray(60 * rate)), print(FloatArray(60 * rate))))
        val jingle = sound(6, 9)
        assertNull("a short jingle", SoundPrint.shared(print(sound(30, 2), jingle, sound(30, 3)), print(sound(20, 4), jingle, sound(40, 5))))
        val same = print(sound(200, 7))
        assertNull("the same episode twice", SoundPrint.shared(same, same)); assertNull(SoundPrint.shared(IntArray(0), same))
        assertTrue(SoundPrint.shared(same, same, maxMs = 300_000) != null)
    }

    @Test fun tenMinutesAreComparedQuickly() {
        val r = java.util.Random(1)
        val a = IntArray(9400) { r.nextInt() or 1 }; val b = IntArray(9400) { r.nextInt() or 1 }
        val t = System.nanoTime(); assertNull(SoundPrint.shared(a, b)); assertTrue((System.nanoTime() - t) / 1e9 < 5)
    }
}
