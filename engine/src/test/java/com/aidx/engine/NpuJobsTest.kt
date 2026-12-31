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
        assertEquals("the screen shows no more than the video has", NpuTask.SHARPEN, j.at(1920, 1080, 1792, 1008))
        assertEquals("Full HD on a sharper screen", NpuTask.DETAIL, j.at(1920, 1080, 2992, 1683))
        assertEquals("picture in picture", NpuTask.SHARPEN, j.at(1280, 720, 600, 338))
        assertEquals("not known yet", NpuTask.SHARPEN, j.at(1280, 720, 0, 0))
        assertEquals("too large for the NPU", NpuTask.SHARPEN, j.at(2560, 1440, 3840, 2160))
        assertEquals(NpuTask.SHARPEN, j.at(1280, 720, 1792, 1008, deep = true))
    }

    @Test fun noBackAndForthAtTheLimit() {
        val j = NpuJobs()
        assertEquals(NpuTask.SHARPEN, j.at(1000, 1000, 1200, 1200))
        assertEquals(NpuTask.DETAIL, j.at(1000, 1000, 1200, 1200, NpuTask.DETAIL))
        assertEquals(NpuTask.SHARPEN, j.at(1000, 1000, 1100, 1100, NpuTask.DETAIL))
    }

    /** A phone whose NPU needs [ms] at that moment; tests take a second. */
    private inner class Phone(val jobs: NpuJobs = NpuJobs(), val fps: Int = 30, var ms: Float) {
        val said = ArrayList<String>()
        val gate = UpscaleGate(NpuJobs.SHARE, jobs) { said += it }
        var now = 0L; var state = 0; var tests = 0; var shown = 0f; var ready = 0L; var used = 0; var tried = 0
        fun play(seconds: Int, w: Int = 1280, h: Int = 720, wanted: Boolean = true) {
            used = 0; tried = 0
            repeat(seconds * fps) {
                now += 1000 / fps
                if (state == 1 && now >= ready) { state = 2; tests++; shown = ms }
                when (gate.step(now, w, h, 1000f / fps, wanted, state, shown, tests)) {
                    UpscaleGate.Step.USE -> { used++; shown = ms; assertEquals(2, state) }
                    UpscaleGate.Step.TEST -> { tried++; assertTrue(state != 1); state = 1; ready = now + 1000 }
                    else -> {}
                }
            }
        }
    }

    @Test fun upscalingComesBackWhenTheNpuGetsFaster() {
        val p = Phone(ms = 45f)
        p.play(120); assertEquals("too slow: never in the way of the playback", 0, p.used); assertTrue("but timed again and again", p.tried in 4..8)
        assertEquals("told once", 1, p.said.size)
        p.ms = 12f; p.play(35); assertTrue("back within half a minute", p.used > 0)
        p.play(70); assertEquals("and it stays", 70 * 30, p.used)
        p.ms = 40f; p.play(3); assertTrue(p.used <= 1)
        p.ms = 12f; p.play(8); assertTrue("after good times the pause is short again", p.used > 0)
    }

    @Test fun latePicturesPauseLongerButNotForGood() {
        val p = Phone(ms = 10f)
        p.play(5); assertTrue(p.used > 0)
        p.gate.late(p.now); p.play(18); assertEquals(0, p.used)
        p.play(5); assertTrue(p.used > 0)
        repeat(9) { p.gate.late(p.now); p.play(122) }; assertTrue("never more than two minutes", p.used > 0)
    }

    @Test fun eachSizeAndSpeedCountsForItself() {
        val jobs = NpuJobs()
        val fast = Phone(jobs, 60, 15f); fast.play(10); assertEquals(0, fast.used)
        val calm = Phone(jobs, 30, 15f); calm.play(10); assertTrue(calm.used > 0)
        calm.play(1, 854, 480); assertEquals("a new size is timed first", 1, calm.tried)
        calm.play(5, 854, 480); assertTrue(calm.used > 0)
        calm.play(2, 854, 480, wanted = false); assertEquals(0, calm.used + calm.tried)
    }

    @Test fun aSizeTheNpuRefusesIsLeftAlone() {
        val p = Phone(ms = 10f); p.play(1); p.state = 3
        p.play(300); assertEquals(0, p.used + p.tried)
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

    @Test fun nonfiniteNpuTimingNeverEnablesEnhancement() {
        val p=Phone(ms=Float.NaN)
        p.play(10); assertEquals(0,p.used)
        p.ms=10f; p.play(60); assertTrue(p.used>0)
        p.ms=Float.POSITIVE_INFINITY; p.play(1); assertTrue(p.used<=1)
        val s=StageScheduler(40f)
        assertEquals(EnhanceStage.NPU,s.decide(0,EnhanceMode.AUTO,true,0,5))
        s.npuTook(Float.NaN,1)
        assertEquals(EnhanceStage.GPU,s.stage)
    }

    @Test fun latePicturesEndUpscalingBeforeAnythingElse() {
        val g = ChipGuard(ChipWork.FULL).apply { enlarging = true }
        var t = 0L; var changes = 0
        fun play(seconds: Int, late: Boolean) = repeat(seconds * 30) { t += 33; if (g.shown(t, late && it % 3 == 0)) changes++ }
        play(5, true); assertEquals(1, changes); assertFalse(g.enlarging); assertEquals(ChipWork.FULL, g.work)
        play(60, false); assertEquals(ChipWork.FULL, g.work)
        play(3, true); assertEquals(ChipWork.LIGHT, g.work)
    }
}
