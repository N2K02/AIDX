package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
class AdaptivePrefetchTest {
    @Test fun speculativeWorkOnlyWhenUseful(){
        assertEquals(0L,SegmentWindowPolicy.usefulWindowMs(PlaybackNetworkMode.INTELLIGENT,7999))
        assertEquals(12_000L,SegmentWindowPolicy.usefulWindowMs(PlaybackNetworkMode.INTELLIGENT,10_000))
        assertEquals(5_000L,SegmentWindowPolicy.usefulWindowMs(PlaybackNetworkMode.INTELLIGENT,30_000))
        assertEquals(0L,SegmentWindowPolicy.usefulWindowMs(PlaybackNetworkMode.INTELLIGENT,34_000))
        assertEquals(0L,SegmentWindowPolicy.usefulWindowMs(PlaybackNetworkMode.TURBO,50_000))
        assertEquals(0L,SegmentWindowPolicy.usefulWindowMs(PlaybackNetworkMode.ECO,10_000))
    }
    @Test fun boundedModePolicy() {
        assertEquals(15_000L,AdaptivePrefetch.limitMs(PlaybackNetworkMode.ECO,false))
        assertEquals(35_000L,AdaptivePrefetch.limitMs(PlaybackNetworkMode.INTELLIGENT,false))
        assertEquals(50_000L,AdaptivePrefetch.limitMs(PlaybackNetworkMode.TURBO,false))
        for(mode in PlaybackNetworkMode.entries)assertEquals(10_000L,AdaptivePrefetch.limitMs(mode,true))
    }
}
