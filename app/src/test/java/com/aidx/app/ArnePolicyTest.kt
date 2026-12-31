package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
class ArnePolicyTest {
    @Test fun explicitModesNeverBoost() {
        assertTrue(PlaybackNetworkMode.WIFI_ONLY.strict)
        assertTrue(PlaybackNetworkMode.MOBILE_ONLY.strict)
        assertFalse(PlaybackNetworkMode.WIFI_ONLY.permitsBoost)
        assertFalse(PlaybackNetworkMode.MOBILE_ONLY.permitsBoost)
        assertTrue(PlaybackNetworkMode.INTELLIGENT.permitsBoost)
        assertFalse(PlaybackNetworkMode.ECO.permitsBoost)
    }
}
