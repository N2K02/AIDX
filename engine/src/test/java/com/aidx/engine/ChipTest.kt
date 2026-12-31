package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChipTest {
    private fun route(level: ChipWork = ChipWork.FULL, hdr: Boolean = false, locked: Boolean = false, wanted: Boolean = true, saving: Boolean = false, heat: Int = 0) =
        ChipRoute.work(level, hdr, locked, wanted, saving, heat)
    /** Plays [seconds] at 60 pictures a second from [from]; every [each]th is late. Returns how often the work changed. */
    private fun play(g: ChipGuard, from: Int, seconds: Int, each: Int): Int {
        var changes = 0
        for (i in 0 until seconds * 60) if (g.shown(from * 1000L + i * 1000L / 60, each > 0 && i % each == 0)) changes++
        return changes
    }

    @Test fun ordinaryVideosGetEverything() = assertEquals(ChipWork.FULL, route())

    @Test fun someVideosBelongToTheChipAlone() {
        for (r in listOf(route(hdr = true), route(locked = true), route(wanted = false), route(saving = true), route(heat = 4))) assertEquals(ChipWork.DIRECT, r)
        assertEquals(ChipWork.LIGHT, route(heat = 3))
        assertEquals("never more than the phone manages", ChipWork.DIRECT, route(level = ChipWork.DIRECT, heat = 3))
        assertTrue(ChipRoute.hdr(6) && ChipRoute.hdr(7) && !ChipRoute.hdr(3) && !ChipRoute.hdr(-1))
    }

    @Test fun aSmoothVideoKeepsItsExtras() {
        val g = ChipGuard(ChipWork.FULL)
        assertEquals(0, play(g, 0, 120, 0)); assertEquals(0, play(g, 120, 60, 25))
        assertEquals(ChipWork.FULL, g.work)
    }

    @Test fun lateVideoLosesExtrasStepByStepAndQuickly() {
        val g = ChipGuard(ChipWork.FULL)
        assertEquals(1, play(g, 0, 5, 3)); assertEquals(ChipWork.LIGHT, g.work)
        assertEquals("that was enough", 0, play(g, 5, 60, 0)); assertEquals(ChipWork.LIGHT, g.work)
        assertEquals(1, play(g, 65, 5, 2)); assertEquals(ChipWork.DIRECT, g.work)
        assertEquals(0, play(g, 70, 20, 1))
    }

    @Test fun extrasComeBackByThemselves() {
        val g = ChipGuard(ChipWork.FULL)
        /** Seconds until everything is back; the chip shows its pictures alone meanwhile, so nobody reports them. */
        fun back(from: Int): Int { for (t in 0..4000) if (g.recover(from * 1000L + t * 400L, true) && g.work == ChipWork.FULL) return t * 400 / 1000; return -1 }
        play(g, 0, 12, 2); assertEquals(ChipWork.DIRECT, g.work)
        assertTrue("within half a minute", back(12) in 15..25)
        play(g, 40, 5, 0)
        // Too early: every failed try doubles the wait, up to two minutes.
        play(g, 45, 4, 2); assertEquals(ChipWork.LIGHT, g.work)
        assertTrue(back(50) in 15..25)
        play(g, 80, 4, 2); assertTrue(back(90) in 35..45)
        repeat(6) { k -> play(g, 200 + k * 300, 4, 2); assertTrue(back(210 + k * 300) in 1..122) }
        // A long good time makes it forget.
        for (t in 0..100) g.recover(3_000_000L + t * 400, true)
        play(g, 3100, 4, 2); assertTrue(back(3110) in 5..12)
    }

    @Test fun saysWhyTheChipDrawsAlone() {
        assertEquals("saving battery", ChipRoute.why(false, false, false, true, true, 0)); assertEquals("HDR video", ChipRoute.why(false, true, false, true, false, 0))
        assertTrue(ChipRoute.why(false, false, false, true, false, 0).startsWith("pictures ran late")); assertEquals("the GPU refused", ChipRoute.why(true, false, false, true, false, 0))
    }

    @Test fun nothingComesBackWhilePausedOrWithoutAGpu() {
        val g = ChipGuard(ChipWork.LIGHT)
        for (t in 0..1000) assertFalse(g.recover(t * 400L, false))
        g.giveUp(); for (t in 1000..3000) assertFalse(g.recover(t * 400L, true))
        assertEquals(ChipWork.DIRECT, g.work)
        assertEquals("an old bad memory is no life sentence", ChipWork.LIGHT, ChipGuard(ChipWork.DIRECT).work)
    }

    @Test fun startsAndPausesAreNotHeldAgainstTheGpu() {
        val g = ChipGuard(ChipWork.FULL)
        assertEquals("the first moments", 0, play(g, 0, 1, 1))
        for (k in 1..20) { g.settle(); assertEquals("seeking around", 0, play(g, k * 10, 1, 1)) }
        assertEquals("after a long pause", 0, play(g, 5000, 1, 1))
        assertEquals(ChipWork.FULL, g.work)
    }

    @Test fun lessonsLastPerKindOfVideoAndGetASecondChance() {
        val b = ChipBook()
        assertEquals(ChipWork.FULL, b.start(3840, 2160, 60f))
        b.learn(3840, 2160, 60f, ChipWork.LIGHT)
        val later = ChipBook().apply { load(b.save()) }
        assertEquals(ChipWork.LIGHT, later.start(3840, 2160, 60f)); assertEquals("turned", ChipWork.LIGHT, later.start(2160, 3840, 59.94f))
        assertEquals(ChipWork.FULL, later.start(3840, 2160, 30f)); assertEquals(ChipWork.FULL, later.start(1920, 1080, 60f))
        repeat(ChipBook.SECOND_CHANCE) { later.newVideo() }
        assertEquals(ChipWork.FULL, later.start(3840, 2160, 60f))
        for (bad in listOf("", ";;", "a=1", "3840:2160:60=9,0", "x=1,-2", "=")) assertEquals(ChipWork.FULL, ChipBook().apply { load(bad) }.start(3840, 2160, 60f))
        repeat(200) { b.learn(100 + it, 100, 30f, ChipWork.LIGHT) }
        assertTrue(b.save().split(';').size <= ChipBook.MOST)
    }

    @Test fun everyCoreHelpsWithAv1() {
        assertEquals(9, Processors.maxThreads(9, AidxNative.CODEC_AV1)); assertEquals(7, Processors.maxThreads(9, AidxNative.CODEC_HEVC))
        assertEquals(1, Processors.maxThreads(1, AidxNative.CODEC_AV1))
    }

    @Test fun subtitlesTakeWhatTheVideoLeaves() {
        assertEquals(5, SpeechRules.threads(9, 0, false)); assertEquals(2, SpeechRules.threads(9, 0, true)); assertEquals(2, SpeechRules.threads(9, 2, false))
        assertTrue(SpeechRules.threads(1, 0, false) == 1 && SpeechRules.threads(1, 0, true) == 1)
        // A video that just fits leaves no room for listening, so the chip takes it.
        fun takes(reserved: Int) = Pilot(Brain()).apply { newVideo(adaptive = false); this.reserved = reserved }.accepts(Tuning.Ask(AidxNative.CODEC_H264, 3840, 2160, 30f, 25_000_000) { true })
        assertTrue(takes(0)); assertFalse(takes(4))
    }
}
