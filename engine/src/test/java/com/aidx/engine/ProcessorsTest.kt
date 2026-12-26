package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessorsTest {
    @Test fun threadsFollowTheWorkload() {
        fun t(w: Int, h: Int, fps: Float, cores: Int = 9) = Processors.decoderThreads(cores, w, h, fps)
        assertEquals(1, t(1280, 720, 30f))
        assertEquals(2, t(1920, 1080, 30f))
        assertEquals(3, t(1920, 1080, 60f))
        assertEquals(5, t(3840, 2160, 30f))
        assertEquals(6, t(3840, 2160, 60f))
        assertEquals(3, t(-1, -1, -1f))
    }

    @Test fun threadsLeaveRoomForTheRestOfThePhone() {
        assertEquals(1, Processors.decoderThreads(1, 3840, 2160, 60f))
        assertEquals(2, Processors.decoderThreads(4, 3840, 2160, 60f))
    }

    @Test fun autoPrefersNpuAndOffDisablesEverything() {
        assertEquals(EnhanceStage.NPU, Processors.stage(EnhanceMode.AUTO, true))
        assertEquals(EnhanceStage.GPU, Processors.stage(EnhanceMode.AUTO, false))
        assertEquals(EnhanceStage.GPU, Processors.stage(EnhanceMode.GPU, true))
        assertEquals(EnhanceStage.NONE, Processors.stage(EnhanceMode.OFF, true))
    }

    @Test fun frameTimeHandlesMissingRates() {
        assertEquals(40f, Processors.frameMs(-1f), 0f)
        assertEquals(40f, Processors.frameMs(Float.NaN), 0f)
        assertEquals(1000f / 60, Processors.frameMs(60f), 0.001f)
    }

    @Test fun governorIgnoresSlowStartUp() {
        val g = NpuGovernor()
        repeat(5) { assertTrue(g.record(500f, 40f)) }
        repeat(50) { assertTrue(g.record(8f, 40f)) }
        assertEquals(8f, g.averageMs, 0.001f)
    }

    @Test fun governorRejectsASlowNpuForGood() {
        val g = NpuGovernor()
        repeat(5) { g.record(1f, 40f) }
        repeat(9) { assertTrue(g.record(30f, 40f)) }
        assertFalse(g.record(30f, 40f))
        assertFalse(g.record(1f, 40f))
    }

    @Test fun governorRejectsAFailedRunAtOnce() {
        val g = NpuGovernor()
        assertFalse(g.record(-1f, 40f))
        assertTrue(g.rejected)
    }
}
