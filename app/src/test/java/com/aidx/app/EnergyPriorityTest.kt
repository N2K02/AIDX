package com.aidx.app

import org.junit.Assert.*
import org.junit.Test

class EnergyPriorityTest {
    @Test fun qualityAtThirtyPercentOrCharging() {
        assertTrue(EnergyPriority.qualityFirst(.30f,false))
        assertTrue(EnergyPriority.qualityFirst(.9f,false))
        assertFalse(EnergyPriority.qualityFirst(.299f,false))
        assertTrue(EnergyPriority.qualityFirst(.05f,true))
    }
    @Test fun resetBatteryProtectionForNewMedia() {
        val p=BatteryPlanner()
        repeat(8){p.update(it*5000L,false,100000,500000,7200000)}
        assertNotEquals(BatteryPlanner.Step.FULL,p.step)
        p.reset()
        assertEquals(BatteryPlanner.Step.FULL,p.step)
        assertNull(p.hoursLeft)
    }
}
