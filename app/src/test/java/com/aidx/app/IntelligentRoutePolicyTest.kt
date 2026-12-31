package com.aidx.app

import org.junit.Assert.*
import org.junit.Test

class IntelligentRoutePolicyTest {
    private var now = 0L
    private fun sample(sequence: Long, kbps: Long) = PrimaryRouteMeter.Sample(sequence, now, kbps)
    @Test fun twoFreshDeficitsBeforeMobileAndNoDuplicateSampleCount() {
        val p = IntelligentRoutePolicy { now }
        val m = PlaybackNetworkMode.INTELLIGENT
        assertFalse(p.choose(m, 1000, null).mobile)
        now = 500; val low = sample(1, 700)
        assertFalse(p.choose(m, 1000, low).mobile)
        repeat(20) { assertFalse(p.choose(m, 1000, low).mobile) }
        now = 1000
        assertTrue(p.choose(m, 1000, sample(2, 500)).mobile)
        now = 1500; assertTrue(p.choose(m, 1000, sample(3, 1800)).mobile)
        now = 2000; assertTrue(p.choose(m, 1000, sample(4, 1800)).mobile) // dwell
        now = 4500
        val recovered = p.choose(m, 1000, sample(5, 2000))
        assertFalse(recovered.mobile); assertEquals(IntelligentRoutePolicy.Reason.PRIMARY_ENOUGH, recovered.reason)
    }
    @Test fun unknownStaleAndStrictModesNeverRequestABoost() {
        val p = IntelligentRoutePolicy { now }
        assertTrue(p.choose(PlaybackNetworkMode.TURBO, 0, null).mobile)
        for (mode in listOf(PlaybackNetworkMode.ECO, PlaybackNetworkMode.WIFI_ONLY, PlaybackNetworkMode.MOBILE_ONLY))
            assertFalse(p.choose(mode, 1000, sample(1, 0)).mobile)
        assertTrue(p.choose(PlaybackNetworkMode.TURBO, 0, null).mobile)
        assertFalse(p.choose(PlaybackNetworkMode.INTELLIGENT, 0, sample(2, 0)).mobile)
        now = 9000
        assertFalse(p.choose(PlaybackNetworkMode.INTELLIGENT, 1000,
            PrimaryRouteMeter.Sample(3, 0, 0)).mobile)
    }
    @Test fun samplesOverlapOnlyOnceAndIdleIsNotNetworkEvidence() {
        val meter = PrimaryRouteMeter { now }
        now = 10000; assertNull(meter.sample())
        meter.begin(); meter.begin()
        now += 600; meter.read(60000); meter.read(60000)
        val one = meter.sample()!!
        assertEquals(1600L, one.kbps)
        meter.end(); meter.end()
        now += 10000
        assertEquals(one, meter.sample())
        meter.begin()
        now += 4000
        val blocked = meter.sample()!!
        assertEquals(0L, blocked.kbps)
        assertTrue(blocked.sequence > one.sequence)
        meter.end()
    }
}
