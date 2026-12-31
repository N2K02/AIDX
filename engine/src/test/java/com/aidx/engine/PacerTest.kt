package com.aidx.engine

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PacerTest {
    /** Plays 24 pictures a second with a clock that jitters by [jitterMs]; returns the time between pictures. */
    private fun play(speed: Float = 1f, jitterMs: Int = 4, p: Pacer = Pacer()): List<Double> {
        val r = java.util.Random(1)
        val at = ArrayList<Long>()
        for (i in 0 until 240) {
            val timeUs = i * 1_000_000L / 24
            val trueNs = 1_000_000_000_000L + (timeUs * 1000 / speed).toLong()
            val now = trueNs - 5_000_000 - r.nextInt(25_000_000)
            val sampled = now - 1_000_000
            val position = ((sampled - 1_000_000_000_000L) * speed / 1000).toLong() + (r.nextInt(jitterMs * 2000 + 1) - jitterMs * 1000)
            at += p.due(now, sampled, position, timeUs, speed).also { assertTrue(it > now) }
            assertTrue("in step with the sound", abs(at.last() - trueNs) < 9_000_000)
        }
        return at.zipWithNext { a, b -> (b - a) / 1e6 }
    }

    @Test fun picturesComeEvenly() {
        assertTrue(play().all { abs(it - 41.67) < 1.0 })
        assertTrue(play(speed = 1.5f).all { abs(it - 27.78) < 1.0 })
    }

    @Test fun lateOrFarPicturesAreShownAtOnce() {
        val p = Pacer()
        assertEquals(0L, p.due(1_000_000_000, 1_000_000_000, 500_000, 400_000, 1f))
        p.forget(); assertEquals("a single picture after a seek", 0L, p.due(1_000_000_000, 1_000_000_000, 500_000, 700_000, 1f))
        p.forget(); assertEquals(1_020_000_000L, p.due(1_000_000_000, 1_000_000_000, 500_000, 520_000, 1f))
    }

    @Test fun aJumpOfTheClockIsFollowed() {
        val p = Pacer()
        p.due(1_000_000_000, 1_000_000_000, 0, 20_000, 1f)
        assertEquals(1_100_000_000L, p.due(1_080_000_000, 1_080_000_000, 41_667, 61_667, 1f))
    }
}
