package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrainTest {
    private val hd = Situation(1920, 1080, 30f, 0, 0.5f, 0.8f, false)
    private val rules = Brain.Rules()
    private fun Brain.pick(s: Situation = hd, r: Brain.Rules = rules, now: Plan? = null) = decide(now, s, r).plan

    /** A pretend phone with its own true costs; the brain only sees noisy measurements. */
    private fun live(b: Brain, rounds: Int, s: Situation = hd, r: Brain.Rules = rules.copy(decoderFixed = true), start: Plan = Plan.CPU_GPU, truth: (Plan) -> Float): Plan {
        val dice = java.util.Random(7)
        var now = start
        repeat(rounds) {
            b.learn(now, s, truth(now) + (dice.nextGaussian() * 0.04).toFloat(), 0f)
            now = b.decide(now, s, r).plan
        }
        return now
    }

    @Test fun sensibleBeforeAnythingIsLearned() {
        assertTrue("light video keeps AIDX's picture", Brain().pick(hd.copy(width = 1280, height = 720)).aidx)
        assertEquals("heavy video goes to the chip", Plan.CHIP, Brain().pick(hd.copy(width = 3840, height = 2160, fps = 60f)))
        assertEquals("battery goal goes to the chip", Plan.CHIP, Brain().pick(r = rules.copy(goal = Goal.BATTERY)))
        assertTrue(Brain().pick(r = rules.copy(goal = Goal.QUALITY)).aidx)
    }

    @Test fun learnsWhichProcessorIsCheaperOnThisPhone() {
        assertEquals(Plan.CPU_NPU, live(Brain(), 60) { if (it == Plan.CPU_NPU) 0.60f else 0.90f })
        assertEquals(Plan.CPU_GPU, live(Brain(), 60, start = Plan.CPU_NPU) { if (it == Plan.CPU_NPU) 0.95f else 0.65f })
    }

    @Test fun changesItsMindWhenThePhoneChanges() {
        val b = Brain()
        assertEquals(Plan.CPU_NPU, live(b, 60) { if (it == Plan.CPU_NPU) 0.60f else 0.90f })
        assertEquals(Plan.CPU_GPU, live(b, 200, start = Plan.CPU_NPU) { if (it == Plan.CPU_NPU) 1.40f else 0.70f })
    }

    @Test fun predictionsApproachTheMeasurements() {
        val b = Brain()
        repeat(40) { b.learn(Plan.CPU_GPU, hd, 1.1f, 0f); b.learn(Plan.CPU_GPU, hd.copy(width = 1280, height = 720), 0.7f, 0f) }
        assertEquals(1.1f, b.amps(Plan.CPU_GPU, hd), 0.05f)
        assertEquals(0.7f, b.amps(Plan.CPU_GPU, hd.copy(width = 1280, height = 720)), 0.05f)
        assertTrue("size in between lands in between", b.amps(Plan.CPU_GPU, hd.copy(width = 1600, height = 900)) in 0.75f..1.05f)
    }

    @Test fun droppedPicturesCountMoreThanPower() {
        val b = Brain()
        repeat(10) { b.learn(Plan.CPU_NPU, hd, 0.5f, 0.3f); b.learn(Plan.CPU_GPU, hd, 0.5f, 0.3f); b.learn(Plan.CPU_ONLY, hd, 0.5f, 0.3f) }
        assertEquals(Plan.CHIP, b.pick(now = Plan.CPU_GPU))
    }

    @Test fun heatAndLowBatteryMoveWorkToTheChip() {
        val light = hd.copy(width = 1280, height = 720)
        assertTrue(Brain().pick(light).aidx)
        assertEquals(Plan.CHIP, Brain().pick(light.copy(heat = 3), now = Plan.CPU_GPU))
        assertEquals(Plan.CHIP, Brain().pick(hd.copy(battery = 0.1f), now = Plan.CPU_GPU))
        assertTrue("a charger relaxes it", Brain().pick(hd.copy(battery = 0.1f, charging = true)).aidx)
    }

    @Test fun theNpuWorksWhenItOffersSomethingTheGpuCannot() {
        val small = hd.copy(width = 1280, height = 720)
        val r = rules.copy(detail = true, decoderFixed = true)
        assertEquals(Plan.CPU_DETAIL, Brain().pick(small, r, Plan.CPU_GPU))
        assertEquals(Plan.CPU_DETAIL, Brain().pick(small.copy(charging = true), r, Plan.CPU_GPU))
        assertTrue("but not to save battery", Brain().pick(small, r.copy(goal = Goal.BATTERY), Plan.CPU_GPU) != Plan.CPU_DETAIL)
        assertTrue("nor on a hot phone", Brain().pick(small.copy(heat = 3), r, Plan.CPU_GPU) != Plan.CPU_DETAIL)
    }

    @Test fun rulesAreNeverBroken() {
        val b = Brain()
        for (g in Goal.entries) for (heat in 0..6) {
            val s = hd.copy(heat = heat)
            assertTrue("colour tools need AIDX", b.pick(s, Brain.Rules(g, needsColour = true)).aidx)
            assertEquals(Plan.CHIP, b.pick(s, Brain.Rules(g, aidxPossible = false, needsColour = true)))
            assertTrue(b.pick(s, Brain.Rules(g, chipPossible = false)).aidx)
            assertTrue(b.pick(s, Brain.Rules(g, npuPossible = false, detail = true)).stage != EnhanceStage.NPU)
            assertTrue(b.pick(s, Brain.Rules(g, detail = false)) != Plan.CPU_DETAIL)
            assertTrue(b.pick(s, Brain.Rules(g, detail = true)) != Plan.CPU_NPU)
            assertEquals(EnhanceStage.NONE, b.pick(s, Brain.Rules(g, sharpen = false)).stage)
            assertTrue(b.pick(s, Brain.Rules(g, decoderFixed = true), Plan.CPU_GPU).aidx)
            assertEquals(Plan.CHIP, b.pick(s, Brain.Rules(g, decoderFixed = true), Plan.CHIP))
        }
    }

    @Test fun nearlyEqualPlansDoNotFlicker() {
        val b = Brain()
        val dice = java.util.Random(3)
        var now = Plan.CPU_GPU
        var changes = 0
        repeat(300) {
            b.learn(now, hd, 0.8f + (dice.nextGaussian() * 0.05).toFloat(), 0f)
            val next = b.decide(now, hd, rules.copy(decoderFixed = true)).plan
            if (next != now) changes++
            now = next
        }
        assertTrue("changed $changes times", changes <= 12)
    }

    @Test fun knowledgeSurvivesARestart() {
        val a = Brain()
        repeat(30) { a.learn(Plan.CPU_NPU, hd, 0.4f, 0f) }
        val b = Brain().apply { load(a.save()) }
        assertEquals(a.amps(Plan.CPU_NPU, hd), b.amps(Plan.CPU_NPU, hd), 1e-4f)
        assertEquals(30, b.samples(Plan.CPU_NPU))
        assertEquals(a.save(), b.save())
    }

    @Test fun damagedKnowledgeIsIgnored() {
        val fresh = Brain().save()
        for (bad in listOf("", "x", "aidx-brain-1\nCPU_NPU;1,2;3", fresh.replace("0.04", "NaN"), "aidx-brain-0\n" + fresh.substringAfter('\n'))) {
            val b = Brain().apply { load(bad) }
            assertTrue(b.amps(Plan.CPU_NPU, hd).isFinite())
            assertEquals(Brain().amps(Plan.CHIP, hd), b.amps(Plan.CHIP, hd), 0f)
        }
    }

    @Test fun nonsenseReadingsAreNotLearned() {
        val b = Brain()
        for (a in listOf(Float.NaN, Float.POSITIVE_INFINITY, -1f, 0f, 50f)) b.learn(Plan.CHIP, hd, a, 0f)
        assertEquals(0, b.samples(Plan.CHIP))
    }

    @Test fun samplerWaitsForSteadyPlayback() {
        val p = PowerSampler(2_000, 5_000)
        var r: PowerSampler.Sample? = null
        for (t in 0..7) { r = p.add(t * 1000L, "a", if (t < 2) 9f else 0.5f, t * 30L, if (t >= 2) (t - 2) * 3L else 0); if (t < 7) assertNull(r) }
        assertEquals(0.5f, r!!.amps!!, 0.001f) // the start-up peak is not included
        assertTrue(r!!.dropShare in 0.05f..0.15f)
        assertNull(p.add(8000, "b", 0.5f, 240, 18)) // another plan starts over
        assertNull(p.add(9000, null, 0.5f, 270, 18))
        assertFalse((10..13).any { p.add(it * 1000L, "b", 0.5f, 300, 18) != null })
    }

    @Test fun chargingStretchesOnlyTeachSmoothness() {
        val p = PowerSampler(0, 3_000)
        var r: PowerSampler.Sample? = null
        for (t in 0..3) r = p.add(t * 1000L, "a", null, t * 30L, 0)
        assertNull(r!!.amps)
    }
}
