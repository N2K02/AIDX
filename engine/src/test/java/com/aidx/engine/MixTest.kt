package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MixTest {
    private val av1 = AidxNative.CODEC_AV1
    private val hevc = AidxNative.CODEC_HEVC
    private val h264 = AidxNative.CODEC_H264
    private fun ask(codec: Int, w: Int, h: Int, fps: Float, bitrate: Int = 0, chip: Boolean = true) = Tuning.Ask(codec, w, h, fps, bitrate) { chip }
    private fun pilot(mix: Mix = Mix(), order: DecoderOrder = DecoderOrder.MIX, adaptive: Boolean = false, heat: Int = 0) =
        Pilot(Brain(), mix = mix).apply { newVideo(order, adaptive); phone(Situation(0, 0, 0f, heat, 0.5f, 0.8f, false), Brain.Rules()) }

    @Test fun theHeaviestVideosStartOnTheChip() {
        val p = pilot()
        assertFalse("4K would keep most cores busy", p.accepts(ask(h264, 3840, 2160, 30f, 50_000_000))); assertFalse(p.accepts(ask(av1, 3840, 2160, 30f, 20_000_000)))
        assertFalse(p.accepts(ask(av1, 3840, 2160, 60f, 40_000_000)))
        assertFalse(p.accepts(ask(hevc, 3840, 2160, 60f, 40_000_000)))
        assertFalse(p.accepts(ask(h264, 3840, 2160, 60f, 100_000_000)))
        assertTrue(p.gaveToChip(3840, 2160, 60f))
    }

    @Test fun aidxKeepsWhatItCanDecodeInTime() {
        val p = pilot()
        assertTrue(p.accepts(ask(av1, 1920, 1080, 60f, 25_000_000)))
        assertTrue(p.accepts(ask(hevc, 1920, 1080, 60f, 20_000_000)))
        assertTrue(p.accepts(ask(h264, 2560, 1440, 30f, 20_000_000)))
        assertTrue(p.accepts(ask(AidxNative.CODEC_MPEG4, 1280, 720, 24f)))
        assertTrue("size unknown", p.accepts(ask(av1, -1, -1, -1f)))
        assertFalse(p.gaveToChip(1920, 1080, 60f))
    }

    @Test fun aFormatTheChipCannotDecodeStaysWithAidx() {
        val p = pilot()
        assertTrue(p.accepts(ask(h264, 3840, 2160, 60f, 100_000_000, chip = false)))
        assertFalse(p.lags(3840, 2160, 60f))
        val a = pilot(order = DecoderOrder.AUTOMATIC, heat = 4)
        assertTrue(a.accepts(ask(h264, 3840, 2160, 60f, chip = false)))
        for (t in 0L..700_000L step 1000L) assertFalse(a.step(t, Plan.CPU_ONLY, 3840, 2160, 60f, true, 1f, t / 33, 0).moveDecoder)
    }

    @Test fun lagHandsOverAndIsRememberedForThisKindOnly() {
        val m = Mix(); val p = pilot(m)
        val video = ask(h264, 1920, 1080, 60f, 20_000_000)
        assertTrue(p.accepts(video))
        assertTrue(p.lags(1920, 1080, 60f))
        assertFalse(p.accepts(video)); assertFalse("only once", p.lags(1920, 1080, 60f))
        assertTrue("a light one in the same list", p.accepts(ask(h264, 1280, 720, 30f)))
        val later = Mix().apply { load(m.save()) }
        assertFalse(pilot(later).accepts(video))
        repeat(Mix.SECOND_CHANCE) { later.newVideo() }
        assertTrue("tries again much later", pilot(later).accepts(video))
    }

    @Test fun lagFromHeatIsForgottenWithTheVideo() {
        val m = Mix(); val p = pilot(m, heat = 3)
        assertTrue(p.accepts(ask(h264, 1920, 1080, 60f))); assertTrue(p.lags(1920, 1080, 60f))
        assertTrue(pilot(m).accepts(ask(h264, 1920, 1080, 60f)))
    }

    @Test fun aVideoThatRanWellIsTrustedNextTime() {
        val m = Mix()
        m.learn(av1, 1920, 1080, 60f, true)
        assertTrue(pilot(m).accepts(ask(av1, 1920, 1080, 60f)))
        val measured = Mix()
        assertFalse(measured.aidxCan(h264, 1920, 1080, 30f, 0, 200f, 7)); assertTrue(measured.aidxCan(av1, 3840, 2160, 60f, 0, 20f, 7))
    }

    @Test fun adaptiveStreamsStayInOnePlace() {
        val p = pilot(adaptive = true)
        val sizes = listOf(ask(av1, 640, 360, 30f), ask(av1, 3840, 2160, 60f))
        assertTrue(sizes.all { p.accepts(it) })
        assertTrue(p.lags(3840, 2160, 60f))
        assertTrue(sizes.none { p.accepts(it) })
    }

    @Test fun otherSettingsAreNotTouched() {
        assertTrue(pilot(order = DecoderOrder.AIDX_FIRST).accepts(ask(av1, 3840, 2160, 60f)))
        assertFalse(pilot(order = DecoderOrder.ANDROID_FIRST).accepts(ask(h264, 640, 360, 25f, chip = false)))
        assertFalse(pilot(order = DecoderOrder.AIDX_FIRST).lags(3840, 2160, 60f))
    }

    @Test fun theBrainDoesNotMoveASharedVideo() {
        for (first in listOf(Plan.CHIP to 60f, Plan.CPU_GPU to 30f)) {
            val p = pilot(heat = 4); p.accepts(ask(h264, 3840, 2160, first.second, 60_000_000)); p.hurry()
            for (t in 0L..700_000L step 1000L) assertFalse(p.step(t, first.first, 3840, 2160, first.second, true, 1f, t / 33, 0).moveDecoder)
        }
    }

    @Test fun theProcessorTakesOverWhenTheChipFails() {
        val heavy = ask(hevc, 3840, 2160, 60f, 40_000_000); val light = ask(h264, 1920, 1080, 30f)
        val p = pilot(); assertFalse(p.accepts(heavy))
        assertFalse("late pictures are no reason to take what is far too heavy", p.chipFails(3840, 2160, 60f, broken = false))
        assertTrue("a broken chip is", p.chipFails(3840, 2160, 60f, broken = true)); assertTrue(p.accepts(heavy))
        assertFalse("no ping-pong", p.chipFails(3840, 2160, 60f, broken = true)); assertFalse(p.lags(3840, 2160, 60f)); assertFalse(p.gaveToChip(3840, 2160, 60f))
        val q = pilot(); q.useChip(); assertFalse(q.accepts(light)); assertTrue(q.chipFails(1920, 1080, 30f, broken = false)); assertTrue(q.accepts(light))
        assertFalse("a format AIDX does not know was never asked about", pilot().chipFails(1920, 1080, 30f, broken = true))
        q.newVideo(adaptive = false); q.accepts(heavy); assertTrue("the next video starts afresh", q.gaveToChip(3840, 2160, 60f))
    }

    @Test fun damagedMemoryIsIgnored() {
        for (bad in listOf("", "x", "a=1", "a=2,0", "a=1,-3", ";;=")) assertEquals("", Mix().apply { load(bad) }.save())
    }

    // ---- Noticing lag
    private fun LagWatch.run(seconds: Int, need: Float, ease: Int, ready: Int, dropEvery: Int, from: Int = 0): Int? {
        for (s in from until from + seconds) {
            val all = s * 60L; val d = if (dropEvery == 0) 0 else all / dropEvery
            if (lagging(s * 1000L, need, 7, ease, ready, all - d, d)) return s
        }
        return null
    }
    @Test fun lagIsNoticedWithinSeconds() {
        assertTrue("work does not fit", LagWatch().run(20, 9f, 0, 8, 0)!! <= 3)
        assertTrue("shortcuts did not help", LagWatch().run(20, 6f, 2, 0, 0)!! <= 3)
        assertTrue("late pictures", LagWatch().run(20, 6f, 1, 5, 4)!! <= 3)
    }
    @Test fun othersFaultsAreNotTheDecoders() {
        assertEquals("a slow network", null, LagWatch().run(60, 2f, 0, 0, 4))
        assertEquals("one short pause of breath", null, LagWatch().run(60, 5f, 1, 10, 100))
        val w = LagWatch()
        for (i in 0..20) { assertEquals(null, w.run(2, 9f, 0, 0, 2, from = i * 2)); w.reset() }
    }
    @Test fun smoothNeedsHalfAMinute() {
        val w = LagWatch()
        w.run(20, 3f, 0, 15, 0); assertFalse(w.smooth)
        w.run(20, 3f, 0, 15, 0, from = 20); assertTrue(w.smooth)
        w.reset(); assertFalse(w.smooth)
    }
}
