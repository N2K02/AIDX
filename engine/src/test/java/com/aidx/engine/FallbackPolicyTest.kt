package com.aidx.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FallbackPolicyTest {
    @Test fun smoothPlaybackStaysOnAidx() {
        val p = FallbackPolicy()
        for (s in 0..20L) assertFalse(p.tooSlow(s * 1000, s * 24, s / 4))
    }

    @Test fun heavyDroppingSwitchesAfterOneWindow() {
        val p = FallbackPolicy()
        assertFalse(p.tooSlow(0, 0, 0))
        assertFalse(p.tooSlow(1000, 30, 30))
        assertTrue(p.tooSlow(3000, 90, 90))
    }

    @Test fun tooFewFramesProveNothing() {
        val p = FallbackPolicy()
        p.tooSlow(0, 0, 0)
        assertFalse(p.tooSlow(3000, 2, 10))
    }

    @Test fun resetAndCounterRestartBeginAgain() {
        val p = FallbackPolicy()
        p.tooSlow(0, 100, 100)
        assertFalse(p.tooSlow(3000, 5, 5))
        p.reset()
        assertFalse(p.tooSlow(9000, 10, 500))
    }

    @Test fun coverageListsOwnFormatsFirst() {
        val own = Coverage.entries.map { it.own }
        assertTrue(own.first())
        assertTrue(own == own.sortedDescending())
    }
}
