package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
class SegmentWindowPolicyTest {
    @Test fun dataSaverAndUnknownPolicyNeverPrefetch() {
        assertTrue(SegmentWindowPolicy.backgroundDataAllowed(android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED))
        assertFalse(SegmentWindowPolicy.backgroundDataAllowed(android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED))
        assertFalse(SegmentWindowPolicy.backgroundDataAllowed(android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED))
        assertFalse(SegmentWindowPolicy.backgroundDataAllowed(-1))
    }
    @Test fun onlyOptInBoostModesHaveWindows(){
        assertEquals(12_000L,SegmentWindowPolicy.durationMs(PlaybackNetworkMode.INTELLIGENT))
        assertEquals(20_000L,SegmentWindowPolicy.durationMs(PlaybackNetworkMode.TURBO))
        for(mode in listOf(PlaybackNetworkMode.ECO,PlaybackNetworkMode.WIFI_ONLY,PlaybackNetworkMode.MOBILE_ONLY))
            assertEquals(0L,SegmentWindowPolicy.durationMs(mode))
        assertEquals(24L*1024*1024,SegmentWindowPolicy.MAX_BYTES)
    }
}
