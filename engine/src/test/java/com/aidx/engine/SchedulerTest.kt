package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SchedulerTest {
    private val s = StageScheduler(40f)
    private var now = 0L

    /** Plays [seconds] at 25 fps with a given NPU speed and returns the stages used. */
    private fun play(seconds: Int, npuMs: Float, thermal: Int = 0, ready: Int = 6, mode: EnhanceMode = EnhanceMode.AUTO, npu: Boolean = true) =
        (1..seconds * 25).map {
            now += 40
            s.decide(now, mode, npu, thermal, ready).also { if (it == EnhanceStage.NPU) s.npuTook(npuMs, now) }
        }.toSet()

    @Test fun aHealthyNpuKeepsTheWork() {
        assertEquals(setOf(EnhanceStage.NPU), play(300, 21f)) // the speed seen on a warm Pixel 8 Pro
        assertEquals(0, s.switches)
    }

    @Test fun aSlowNpuHandsOverAndIsTriedAgain() {
        play(2, 60f)
        assertEquals(EnhanceStage.GPU, s.stage)
        assertTrue(s.reason.contains("60 ms"))
        play(10, 9f)
        assertEquals(EnhanceStage.GPU, s.stage) // still resting
        play(10, 9f)
        assertEquals(EnhanceStage.NPU, s.stage) // back without reopening the video
        assertEquals(2, s.switches)
    }

    @Test fun retriesGetRarerWhileTheNpuStaysSlow() {
        play(600, 60f)
        val early = s.switches
        play(600, 60f)
        assertTrue(s.switches - early < early)
        assertTrue("still trying", s.switches > early)
    }

    @Test fun heatMovesWorkAndCoolingBringsItBack() {
        play(5, 9f)
        play(1, 9f, thermal = 3); assertEquals(EnhanceStage.GPU, s.stage)
        play(1, 9f, thermal = 4); assertEquals(EnhanceStage.NONE, s.stage)
        play(1, 9f); assertEquals(EnhanceStage.NPU, s.stage)
    }

    @Test fun anEmptyPictureBufferHandsOverQuickly() {
        play(5, 9f)
        play(1, 9f, ready = 0)
        assertEquals(EnhanceStage.GPU, s.stage)
        assertEquals("pictures were arriving late", s.reason)
    }

    @Test fun aBrokenNpuIsNotUsedAgain() {
        play(1, 9f); s.npuTook(-1f, now)
        assertEquals(setOf(EnhanceStage.GPU), play(300, 9f))
        assertEquals("the NPU stopped responding", s.reason)
    }

    @Test fun choicesAreObeyedAtTheNextFrame() {
        play(1, 9f)
        assertEquals(setOf(EnhanceStage.NONE), play(1, 9f, mode = EnhanceMode.OFF))
        assertEquals(setOf(EnhanceStage.GPU), play(1, 9f, mode = EnhanceMode.GPU))
        assertEquals(setOf(EnhanceStage.NPU), play(1, 9f))
        assertEquals(setOf(EnhanceStage.GPU), play(1, 9f, npu = false))
    }

    @Test fun threadsRiseWhenLateAndFallWhenIdle() {
        val t = ThreadGovernor(2, 4)
        assertFalse(t.update(0, 10, 0)); assertTrue(t.update(0, 10, 0)); assertEquals(3, t.threads)
        repeat(10) { t.update(0, 10, 0) }; assertEquals(4, t.threads)
        repeat(60) { t.update(10, 10, 0) }; assertEquals(2, t.threads)
        repeat(20) { t.update(10, 10, 2) }; assertEquals(1, t.threads)
        repeat(20) { t.update(5, 10, 0) }; assertEquals(1, t.threads)
    }
}
