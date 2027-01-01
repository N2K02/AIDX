package com.aidx.engine

import org.junit.Assert.*
import org.junit.Test

class AdaptiveEnergyTest {
    private val s=Situation(1920,1080,30f,0,0.5f,0.30f,false)
    private val q=Brain.Rules(goal=Goal.QUALITY,qualityFirst=true,chipEffectsPossible=true)
    @Test fun qualityPriorityAndSafety() {
        val b=Brain()
        assertTrue(b.decide(null,s,q).plan.aidx)
        assertEquals(Plan.CHIP_FULL,b.decide(null,s,q.copy(cpuFeasible=false)).plan)
        assertEquals(Plan.CHIP_LIGHT,b.decide(null,s.copy(heat=3),q).plan)
        assertEquals(Plan.CHIP,b.decide(null,s.copy(heat=4),q).plan)
        assertEquals(Plan.CHIP,b.decide(null,s,q.copy(aidxPossible=false,chipEffectsPossible=false)).plan)
        assertEquals(Plan.CHIP_LIGHT,b.decide(null,s,q.copy(aidxPossible=false,maxChipWork=ChipWork.LIGHT)).plan)
        assertEquals(Plan.CHIP,b.decide(null,s.copy(battery=0.29f),q.copy(qualityFirst=false,goal=Goal.BATTERY)).plan)
    }
    @Test fun separateProfilesAndActualModes() {
        val b=Brain()
        repeat(25) { b.learn(Plan.CHIP,s,.25f,0f); b.learn(Plan.CHIP_LIGHT,s,.4f,0f); b.learn(Plan.CHIP_FULL,s,.65f,0f) }
        assertTrue(b.amps(Plan.CHIP,s)<b.amps(Plan.CHIP_LIGHT,s))
        assertTrue(b.amps(Plan.CHIP_LIGHT,s)<b.amps(Plan.CHIP_FULL,s))
        assertEquals(25,b.samples(Plan.CHIP_FULL))
        assertEquals(Plan.CHIP_LIGHT,Pilot.plan(false,EnhanceStage.NONE,chip=ChipWork.LIGHT))
        assertEquals(Plan.CHIP_FULL,Pilot.plan(false,EnhanceStage.NONE,chip=ChipWork.FULL))
        assertEquals(Plan.CHIP,Pilot.plan(false,EnhanceStage.NONE))
        val restored=Brain().apply { load(b.save()) }
        assertEquals(25,restored.samples(Plan.CHIP_FULL))
    }
    @Test fun rejectsContaminatedDrainWindows() {
        assertEquals(.5f,DrainEvidence.estimate(List(20){.5f},1000000,997222,20000)!!,.001f)
        assertNull(DrainEvidence.estimate(List(10){if(it%2==0) .2f else 1.5f},null,null,20000))
        assertNull(DrainEvidence.estimate(List(20){.5f},1000000,990000,20000))
        assertNull(DrainEvidence.estimate(listOf(.5f,.5f),null,null,20000))
    }
    @Test fun plannerCannotOverrideRendererSafety() {
        assertEquals(ChipWork.LIGHT,ChipRoute.work(ChipWork.FULL,false,false,true,false,0,ChipWork.LIGHT))
        assertEquals(ChipWork.DIRECT,ChipRoute.work(ChipWork.DIRECT,false,false,true,false,0,ChipWork.FULL))
        assertEquals(ChipWork.DIRECT,ChipRoute.work(ChipWork.FULL,true,false,true,false,0,ChipWork.FULL))
    }
}
