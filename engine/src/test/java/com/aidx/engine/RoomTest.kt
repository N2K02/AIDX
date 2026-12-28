package com.aidx.engine

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomTest {
    private val rate = 48_000
    /** Noise with as much low as high sound, like films. */
    private fun noise(n: Int, seed: Int): FloatArray {
        val r = java.util.Random(seed.toLong()); var a = 0f; var b = 0f; var c = 0f
        return FloatArray(n) { val w = r.nextGaussian().toFloat() * 0.04f; a = 0.997f * a + w * 0.099f; b = 0.963f * b + w * 0.297f; c = 0.57f * c + w * 1.05f; a + b + c + w * 0.18f }
    }
    private fun film(channels: Int, frames: Int, at: (Int, Int) -> Float) = ShortArray(channels * frames) { (at(it % channels, it / channels) * 32767).toInt().coerceIn(-32768, 32767).toShort() }
    private fun play(film: ShortArray, channels: Int, on: Listening, block: Int = 1024, strength: Float = 0f, room: Room = Room().apply { listening = on; configure(rate, channels) }): Pair<ShortArray, ShortArray> {
        val v = Voices().apply { this.strength = strength; configure(rate, channels, false) }
        val dry = ArrayList<Short>(); val wet = ArrayList<Short>()
        for (from in film.indices step block * channels) {
            val part = film.copyOfRange(from, minOf(film.size, from + block * channels))
            val out = ShortArray(maxOf(part.size, 2)); val made = v.process(part, part.size, out)
            dry += out.take(made); room.process(part, made / 2, out, strength); wet += out.take(made)
        }
        return dry.toShortArray() to wet.toShortArray()
    }
    private fun ear(s: ShortArray, e: Int, from: Int = rate) = FloatArray(s.size / 2 - from) { s[(it + from) * 2 + e] / 32768f }
    private fun rms(x: FloatArray) = sqrt(x.sumOf { (it * it).toDouble() } / x.size)
    private fun db(a: Double, b: Double) = 20 * log10(a / b)
    /** By how many samples [b] comes after [a]. */
    private fun lag(a: FloatArray, b: FloatArray) = (-45..45).maxByOrNull { d -> var s = 0.0; for (i in 100 until a.size - 100 step 2) s += a[i] * b[i + d]; s }!!

    @Test fun aSoundOnTheRightReachesTheLeftEarLaterAndQuieter() {
        val x = noise(rate * 3, 1)
        val (_, front) = play(film(2, x.size) { c, f -> if (c == 1) x[f] else 0f }, 2, Listening.HEADPHONES)
        assertTrue("quieter", db(rms(ear(front, 1)), rms(ear(front, 0))) in 2.0..14.0)
        // Beside the listener the way around the head is longest: about 0.65 ms, 31 samples.
        val (_, side) = play(film(8, x.size) { c, f -> if (c == 7) x[f] else 0f }, 8, Listening.HEADPHONES)
        assertTrue("${lag(ear(side, 1), ear(side, 0))}", lag(ear(side, 1), ear(side, 0)) in 24..38)
        assertTrue(rms(ear(side, 1)) > rms(ear(side, 0)))
        val (_, other) = play(film(8, x.size) { c, f -> if (c == 6) x[f] else 0f }, 8, Listening.HEADPHONES)
        assertTrue("the other side is the mirror image", lag(ear(other, 0), ear(other, 1)) in 24..38)
    }

    @Test fun voicesKeepTheirSound() {
        val x = noise(rate * 4, 2)
        for ((channels, voice) in listOf(2 to listOf(0, 1), 6 to listOf(2), 8 to listOf(2))) {
            val (dry, wet) = play(film(channels, x.size) { c, f -> if (c in voice) x[f] else 0f }, channels, Listening.HEADPHONES)
            val change = ear(wet, 0, rate * 2).let { w -> ear(dry, 0, rate * 2).let { d -> FloatArray(d.size) { w[it] - d[it] } } }
            assertTrue("$channels: ${db(rms(change), rms(ear(dry, 0, rate * 2)))}", db(rms(change), rms(ear(dry, 0, rate * 2))) < -20)
            val (d2, w2) = play(film(2, rate) { _, f -> x[f] }, 2, Listening.SPEAKER)
            assertTrue(d2.indices.all { abs(d2[it] - w2[it]) <= 1 })
        }
    }

    @Test fun turningItOnDoesNotChangeTheVolume() {
        for (channels in listOf(2, 4, 5, 6, 7, 8)) {
            val x = Array(channels) { noise(rate * 4, 10 + it) }; val shared = noise(rate * 4, 9)
            val (dry, wet) = play(film(channels, rate * 4) { c, f -> (if (channels >= 6 && c == 3) 0f else x[c][f]) * 0.5f + if (c < 2) shared[f] * 0.5f else 0f }, channels, Listening.HEADPHONES)
            val change = db(rms(ear(wet, 0)), rms(ear(dry, 0)))
            assertTrue("$channels channels: %.1f dB".format(change), abs(change) < 1.5)
        }
    }

    @Test fun phoneSpeakersSoundWider() {
        val a = noise(rate * 3, 3); val b = noise(rate * 3, 4)
        val (dry, wet) = play(film(2, a.size) { c, f -> if (c == 0) a[f] else b[f] }, 2, Listening.SPEAKER)
        fun width(s: ShortArray) = db(rms(FloatArray(rate) { (s[(it + rate) * 2] - s[(it + rate) * 2 + 1]) / 65536f }), rms(FloatArray(rate) { (s[(it + rate) * 2] + s[(it + rate) * 2 + 1]) / 65536f }))
        assertTrue("${width(wet) - width(dry)}", width(wet) - width(dry) in 1.5..5.0)
    }

    @Test fun nothingHappensWhereItWouldHarm() {
        val x = noise(4800, 5); val f = film(2, x.size) { c, i -> if (c == 0) x[i] else -x[i] }
        for (r in listOf(Room().apply { listening = Listening.OTHER }, Room().apply { listening = Listening.HEADPHONES; wanted = false }, Room().apply { listening = Listening.HEADPHONES; leaveToAndroid = true })) {
            r.configure(rate, 2); assertFalse(r.active)
            val (dry, wet) = play(f, 2, Listening.OTHER, room = r); assertTrue(dry.contentEquals(wet))
        }
    }

    @Test fun switchingHasNoClickAndEndsUntouched() {
        val r = Room().apply { listening = Listening.HEADPHONES; configure(rate, 2) }
        val tone = film(2, rate) { c, f -> 0.4f * kotlin.math.sin(2 * Math.PI * 300 * f / rate + c).toFloat() }
        fun jump(s: ShortArray) = (2 until s.size).maxOf { abs(s[it] - s[it - 2]) }
        val most = jump(play(tone, 2, Listening.OTHER).second) * 1.4
        assertTrue(jump(play(tone, 2, Listening.HEADPHONES, room = r).second) < most)
        r.listening = Listening.SPEAKER; assertTrue(jump(play(tone, 2, Listening.SPEAKER, room = r).second) < most)
        r.wanted = false; val (dry, wet) = play(tone, 2, Listening.SPEAKER, room = r)
        assertTrue(jump(wet) < most); assertTrue(dry.takeLast(rate).toShortArray().contentEquals(wet.takeLast(rate).toShortArray()))
    }

    @Test fun loudFilmsNeverCrackAndBlocksDoNotMatter() {
        for (n in 2..8) for (on in listOf(Listening.HEADPHONES, Listening.SPEAKER)) {
            fun out(level: Float) = play(film(n, 9600) { c, f -> if ((f / 40 + c) % 2 == 0) level else -level }, n, on).second
            val loud = out(1f); val quiet = out(0.1f)
            for (i in loud.indices) if (abs(quiet[i].toInt()) > 600) assertTrue("no wrap-around", loud[i] > 0 == quiet[i] > 0)
        }
        // The estimate of how open a recording is moves once per block; nothing else may depend on it.
        val x = noise(rate, 6); val f = film(6, x.size) { c, i -> x[(i + c * 997) % x.size] * 0.4f }
        val a = play(f, 6, Listening.HEADPHONES, 1024).second; val b = play(f, 6, Listening.HEADPHONES, 480).second
        assertTrue(a.indices.all { abs(a[it] - b[it]) < 120 })
    }

    @Test fun talkGetsLessRoomThanASceneWithSpace() {
        assertTrue(Room.walls(0f, false) < Room.walls(0.25f, false) / 3)
        assertTrue("a recording with plenty of space needs less", Room.walls(0.8f, false) < Room.walls(0.25f, false))
        val r = Room().apply { listening = Listening.HEADPHONES; configure(rate, 2) }
        val x = noise(rate * 3, 7); val y = noise(rate * 3, 8)
        play(film(2, x.size) { _, i -> x[i] }, 2, Listening.HEADPHONES, room = r); assertTrue(r.open < 0.01f)
        play(film(2, x.size) { c, i -> if (c == 0) x[i] else y[i] }, 2, Listening.HEADPHONES, room = r); assertTrue(r.open > 0.3f)
    }

    @Test fun lessRoomWhileSomebodySpeaks() {
        val x = noise(rate * 3, 21); val y = noise(rate * 3, 22)
        val f = film(2, x.size) { c, i -> if (i > rate * 2) 0f else if (c == 0) x[i] else y[i] }
        /** What the walls send back after the sound has stopped. */
        fun echo(talk: Float) = play(f, 2, Listening.HEADPHONES, room = Room().apply { listening = Listening.HEADPHONES; configure(rate, 2); this.talk = talk }).second.let { rms(ear(it, 0, rate * 2 + 500).copyOf(1200)) }
        assertTrue(echo(1f) < echo(0f) * 0.6)
    }

    @Test fun knowsWhatTheSoundComesOutOf() {
        fun of(vararg o: Pair<Int, String>) = Listening.of(o.toList())
        assertEquals(Listening.HEADPHONES, of(8 to "Pixel Buds Pro")); assertEquals(Listening.HEADPHONES, of(22 to "USB-C headset")); assertEquals(Listening.HEADPHONES, of(26 to "FreeBuds"))
        assertEquals(Listening.OTHER, of(8 to "Kitchen Speaker")); assertEquals(Listening.OTHER, of(8 to "My Car")); assertEquals(Listening.OTHER, of(27 to "x"))
        assertEquals(Listening.SPEAKER, of(2 to "Pixel 8 Pro")); assertEquals(Listening.OTHER, of(9 to "HDMI")); assertEquals(Listening.OTHER, of())
        assertEquals("both at once", Listening.OTHER, of(2 to "Pixel 8 Pro", 8 to "Pixel Buds Pro"))
        assertEquals(Listening.HEADPHONES, Listening.connected(listOf(1 to "Pixel", 2 to "Pixel", 18 to "Pixel", 3 to "Headset")))
        assertEquals(Listening.SPEAKER, Listening.connected(listOf(1 to "Pixel", 2 to "Pixel", 18 to "Pixel")))
        assertEquals(Listening.OTHER, Listening.connected(listOf(2 to "Pixel", 9 to "TV")))
    }
}
