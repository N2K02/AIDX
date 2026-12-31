package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PilotTest {
    private val cool = Situation(0, 0, 0f, 0, 0.5f, 0.8f, false)
    private fun pilot(order: DecoderOrder = DecoderOrder.AUTOMATIC, s: Situation = cool, r: Brain.Rules = Brain.Rules(), adaptive: Boolean = false, brain: Brain = Brain()) =
        Pilot(brain).apply { newVideo(order, adaptive); phone(s, r) }
    private fun Pilot.at(ms: Long, plan: Plan, w: Int = 1280, h: Int = 720, amps: Float? = 0.5f) = step(ms, plan, w, h, 30f, true, amps, ms / 33, 0)

    @Test fun theUsersChoiceOfDecoderIsRespected() {
        assertFalse(pilot(DecoderOrder.ANDROID_FIRST).accepts(640, 360, 25f))
        assertTrue(pilot(DecoderOrder.AIDX_FIRST).accepts(3840, 2160, 60f))
        val p = pilot(DecoderOrder.AIDX_FIRST, cool.copy(heat = 4))
        for (t in 0L..900_000L step 1000L) assertFalse(p.at(t, Plan.CPU_GPU).moveDecoder)
    }

    @Test fun automaticPicksTheDecoderBeforeTheFirstPicture() {
        val p = pilot()
        assertTrue(p.accepts(1280, 720, 30f))
        assertFalse("too heavy for the battery", p.accepts(3840, 2160, 60f))
        assertFalse(pilot(s = cool.copy(heat = 3)).accepts(1920, 1080, 60f))
    }

    @Test fun theAnswerDoesNotChangeWhenTracksAreSelectedAgain() {
        val p = pilot()
        assertTrue(p.accepts(1280, 720, 30f))
        p.phone(cool.copy(heat = 4, battery = 0.05f), Brain.Rules(Goal.BATTERY))
        assertTrue("choosing another sound track must not move the decoder", p.accepts(1280, 720, 30f))
    }

    @Test fun allSizesOfAStreamGoToOneDecoder() {
        val p = pilot(adaptive = true)
        val sizes = listOf(426 to 240, 1280 to 720, 3840 to 2160)
        assertEquals(1, sizes.map { (w, h) -> p.accepts(w, h, 60f) }.toSet().size)
    }

    @Test fun heatMovesTheDecoderOnceAndNotStraightBack() {
        val p = pilot()
        p.accepts(1280, 720, 30f)
        assertFalse(p.at(0, Plan.CPU_GPU).moveDecoder)
        p.phone(cool.copy(heat = 3), Brain.Rules())
        assertFalse("not in the first seconds", p.at(5_000, Plan.CPU_GPU).moveDecoder)
        assertTrue(p.at(31_000, Plan.CPU_GPU).moveDecoder)
        assertFalse("the new answer holds", p.accepts(1280, 720, 30f))
        p.phone(cool, Brain.Rules())
        for (t in 32_000L..330_000L step 1000L) assertFalse(p.at(t, Plan.CHIP, amps = null).moveDecoder)
        assertTrue("cool again and enough time passed", p.at(332_000, Plan.CHIP, amps = null).moveDecoder)
        assertTrue(p.accepts(1280, 720, 30f))
    }

    @Test fun tooSlowMeansTheChipForTheWholeVideo() {
        val p = pilot()
        p.accepts(1280, 720, 30f)
        p.useChip()
        assertFalse(p.accepts(1280, 720, 30f))
        for (t in 0L..900_000L step 5000L) assertFalse(p.at(t, Plan.CHIP).moveDecoder)
        p.newVideo(DecoderOrder.AUTOMATIC, false)
        assertTrue(p.accepts(1280, 720, 30f))
    }

    @Test fun choosingAColourBringsAidxBackAtOnce() {
        val p = pilot()
        assertFalse(p.accepts(3840, 2160, 30f))
        assertFalse(p.at(1000, Plan.CHIP, 3840, 2160).moveDecoder)
        p.phone(cool, Brain.Rules(needsColour = true))
        p.hurry()
        assertTrue(p.at(2000, Plan.CHIP, 3840, 2160).moveDecoder)
        assertTrue(p.accepts(3840, 2160, 30f))
    }

    @Test fun formatsAidxCannotDecodeStayOnTheChip() {
        val p = pilot() // accepts() was never asked: the format is not covered
        p.phone(cool, Brain.Rules(needsColour = true))
        p.hurry()
        for (t in 0L..900_000L step 5000L) p.at(t, Plan.CHIP).let { assertFalse(it.moveDecoder); assertNull(it.stage) }
    }

    @Test fun learnsFromWhatReallyRan() {
        val b = Brain()
        val p = pilot(brain = b)
        p.accepts(1280, 720, 30f)
        for (t in 0L..60_000L step 1000L) p.at(t, Plan.CPU_GPU)
        assertTrue(b.samples(Plan.CPU_GPU) >= 2)
        assertEquals(0, b.samples(Plan.CPU_NPU))
        p.phone(cool.copy(charging = true), Brain.Rules())
        val before = b.samples(Plan.CPU_GPU)
        for (t in 61_000L..120_000L step 1000L) p.at(t, Plan.CPU_GPU)
        assertEquals("charging says nothing about drain", before, b.samples(Plan.CPU_GPU))
    }

    @Test fun decisionsAreReportedOncePerPlan() {
        val p = pilot()
        p.accepts(1280, 720, 30f)
        val said = (0L..20_000L step 1000L).mapNotNull { p.at(it, Plan.CPU_GPU).text }
        assertTrue(said.size in 1..2)
        assertTrue(said.first().startsWith("Brain: "))
    }

    @Test fun batteryUnits() {
        assertEquals(0.65f, BatteryReading.amps(-650_000)!!, 0.001f)
        assertEquals(0.65f, BatteryReading.amps(650)!!, 0.001f)
        assertNull(BatteryReading.amps(0))
        assertNull(BatteryReading.amps(Int.MIN_VALUE))
    }

    @Test fun settingsLimitThePlan() {
        assertEquals(EnhanceMode.OFF, StageScheduler.mode(EnhanceMode.OFF, false, EnhanceStage.NPU))
        assertEquals(EnhanceMode.OFF, StageScheduler.mode(EnhanceMode.AUTO, true, EnhanceStage.NPU))
        assertEquals(EnhanceMode.GPU, StageScheduler.mode(EnhanceMode.GPU, false, EnhanceStage.NPU))
        assertEquals(EnhanceMode.GPU, StageScheduler.mode(EnhanceMode.AUTO, false, EnhanceStage.GPU))
        assertEquals(EnhanceMode.AUTO, StageScheduler.mode(EnhanceMode.AUTO, false, EnhanceStage.NPU))
        assertEquals(EnhanceMode.AUTO, StageScheduler.mode(EnhanceMode.AUTO, false, null))
    }
}
