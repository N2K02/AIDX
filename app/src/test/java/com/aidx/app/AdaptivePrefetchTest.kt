package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
class AdaptivePrefetchTest {
    @Test fun boundedModePolicy() {
        assertEquals(15_000L,AdaptivePrefetch.limitMs(PlaybackNetworkMode.ECO,false))
        assertEquals(35_000L,AdaptivePrefetch.limitMs(PlaybackNetworkMode.INTELLIGENT,false))
        assertEquals(50_000L,AdaptivePrefetch.limitMs(PlaybackNetworkMode.TURBO,false))
        for(mode in PlaybackNetworkMode.entries)assertEquals(10_000L,AdaptivePrefetch.limitMs(mode,true))
    }
}
