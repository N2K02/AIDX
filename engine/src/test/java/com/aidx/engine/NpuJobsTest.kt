package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NpuJobsTest {
    private fun NpuJobs.at(w: Int, h: Int, sw: Int, sh: Int, now: NpuTask = NpuTask.SHARPEN, deep: Boolean = false) = pick(w, h, deep, sw, sh, now)

    @Test fun detailOnlyWhereThePictureIsEnlarged() {
        val j = NpuJobs()
        assertEquals(NpuTask.DETAIL, j.at(1280, 720, 1792, 1008))
        assertEquals("a turned video counts the same", NpuTask.DETAIL, j.at(1280, 720, 1008, 1792))
        assertEquals(NpuTask.SHARPEN, j.at(1920, 1080, 1792, 1008))
        assertEquals("picture in picture", NpuTask.SHARPEN, j.at(1280, 720, 600, 338))
        assertEquals("not known yet", NpuTask.SHARPEN, j.at(1280, 720, 0, 0))
        assertEquals("too large for the NPU", NpuTask.SHARPEN, j.at(1920, 1080, 3840, 2160))
        assertEquals(NpuTask.SHARPEN, j.at(1280, 720, 1792, 1008, deep = true))
    }

    @Test fun noBackAndForthAtTheLimit() {
        val j = NpuJobs()
        assertEquals(NpuTask.SHARPEN, j.at(1000, 1000, 1200, 1200))
        assertEquals(NpuTask.DETAIL, j.at(1000, 1000, 1200, 1200, NpuTask.DETAIL))
        assertEquals(NpuTask.SHARPEN, j.at(1000, 1000, 1100, 1100, NpuTask.DETAIL))
    }

    @Test fun aSizeThatIsTooSlowIsNotTriedAgain() {
        val j = NpuJobs()
        j.tooSlow(1280, 720)
        assertEquals(NpuTask.SHARPEN, j.at(1280, 720, 1792, 1008, NpuTask.DETAIL))
        assertEquals(NpuTask.DETAIL, j.at(854, 480, 1792, 1008))
    }

    @Test fun aLighterJobStartsWithoutThePause() {
        val s = StageScheduler(40f)
        var now = 0L
        var slow = false
        repeat(40) { now += 40; if (s.decide(now, EnhanceMode.AUTO, true, 0, 5) == EnhanceStage.NPU) slow = s.npuTook(60f, now) || slow }
        assertTrue(slow)
        assertEquals(EnhanceStage.GPU, s.stage)
        s.newJob()
        assertEquals(EnhanceStage.NPU, s.decide(now + 40, EnhanceMode.AUTO, true, 0, 5))
        assertFalse(s.npuTook(9f, now + 50))
    }
}
