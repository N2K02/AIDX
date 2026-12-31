package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EffortTest {
    private val film = 1000f / 24

    /**
     * A pretend phone: the decoder finishes threads / work pictures per millisecond, side pictures are half
     * of the video. Returns the share of pictures that missed their moment in the last half.
     */
    private fun play(e: Effort, seconds: Int, work: (Int) -> Float, frameMs: Float = film, efficiency: Float = 0.8f): Float {
        var ready = 0f
        var missed = 0f
        var wanted = 0f
        val steps = seconds * Effort.PER_SECOND
        for (i in 0 until steps) {
            val full = work(i / Effort.PER_SECOND)
            val cost = when (e.ease) { 0 -> full; 1 -> full * 0.9f; else -> full * 0.55f }
            val need = 250f / frameMs
            ready += 250f * e.threads * efficiency / cost
            val short = (need - ready).coerceAtLeast(0f)
            ready = (ready - need).coerceIn(0f, 10f)
            if (i >= steps / 2) { missed += short; wanted += need }
            e.update(ready.toInt(), 10, 6, cost, 0)
        }
        return missed / wanted
    }

    @Test fun aHeavyFilmGetsEnoughThreadsAtOnce() {
        val e = Effort(3, 7, film) // what build 3 did: 3 threads, then it gave up after 3 seconds
        assertTrue(e.update(0, 10, 6, 130f, 0))
        assertTrue("threads ${e.threads}", e.threads >= 5)
        e.update(0, 10, 6, 130f, 0)
        assertEquals("the second warning uses everything", 7, e.threads)
    }

    @Test fun aHeavyFilmPlaysCompletely() {
        val e = Effort(3, 7, film)
        assertEquals(0f, play(e, 30, { 150f }), 0.001f)
        assertEquals("nothing had to be left out", 0, e.ease)
    }

    @Test fun beyondThePhoneItSavesWorkInsteadOfGivingUp() {
        val e = Effort(7, 7, film)
        assertTrue(play(e, 60, { 330f }) < 0.05f)
        assertTrue(e.ease > 0)
    }

    @Test fun qualityReturnsAfterAHardScene() {
        val e = Effort(5, 7, film)
        play(e, 60, { if (it < 10) 330f else 60f })
        assertEquals(0, e.ease)
        assertTrue("threads are given back: ${e.threads}", e.threads <= 3)
    }

    @Test fun lightVideosUseFewThreads() {
        val e = Effort(3, 7, film)
        assertEquals(0f, play(e, 60, { 20f }), 0.001f)
        assertEquals(1, e.threads)
    }

    @Test fun aSlowNetworkIsNotTheDecodersFault() {
        val e = Effort(2, 7, film)
        repeat(100) { e.update(0, 10, 0, 30f, 0) }
        assertEquals(2, e.threads)
        assertEquals(0, e.ease)
    }

    @Test fun borderlineVideosDoNotFlicker() {
        val e = Effort(7, 7, film)
        var changes = 0
        var last = 0
        play(e, 600, { if (e.ease != last) { changes++; last = e.ease }; 245f })
        assertTrue("$changes changes in ten minutes", changes < 40)
    }

    /** What the Pixel 8 Pro did with build 6: each seek ended in seven threads and less smoothing. */
    @Test fun aSeekIsNotAHeavyVideo() {
        val e = Effort(3, 7, film)
        repeat(20) { e.update(9, 10, 6, 38f, 1) }
        assertEquals(2, e.threads)
        assertTrue(e.catchUp())
        assertEquals("everyone helps", 7, e.threads)
        repeat(8) { e.catchUp(); e.update(0, 10, 6, 38f, 1) }
        assertEquals(0, e.ease)
        assertTrue(e.update(5, 10, 6, 67f, 1))
        assertEquals(3, e.threads)
        repeat(20) { e.update(9, 10, 6, 38f, 1) }
        assertEquals(2, e.threads)
        assertEquals(0, e.ease)
    }

    @Test fun aCorrectedFrameRateChangesTheNeed() {
        val e = Effort(2, 8, 40f)
        assertFalse(e.update(6, 10, 2, 30f, 0))
        e.frameMs = 1000f / 60 // the file did not say it shows 60 pictures a second
        assertTrue(e.update(6, 10, 2, 30f, 0))
        assertEquals(3, e.threads)
    }
}
