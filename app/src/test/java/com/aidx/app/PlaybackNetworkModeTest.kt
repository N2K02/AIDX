package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
class PlaybackNetworkModeTest {
    @Test fun modesBoundConcurrency(){
        assertEquals(1,PlaybackNetworkMode.ECO.workers)
        assertEquals(4,PlaybackNetworkMode.INTELLIGENT.workers)
        assertEquals(6,PlaybackNetworkMode.TURBO.workers)
    }
    @Test fun adaptiveDemandAndThermal(){
        assertEquals(3,AdaptiveWorkers.next(2,4,100,200,false))
        assertEquals(1,AdaptiveWorkers.next(2,4,500,200,false))
        assertEquals(1,AdaptiveWorkers.next(4,6,100,200,true))
        assertEquals(4,AdaptiveWorkers.next(4,4,0,0,false))
        assertTrue(AdaptiveWorkers.publicHost("media.example.org",false))
        assertFalse(AdaptiveWorkers.publicHost("192.168.1.5",false))
        assertFalse(AdaptiveWorkers.publicHost("nas.local",false))
        assertFalse(AdaptiveWorkers.publicHost("media.example.org",true))
        val m=NetMeter();m.pathBytes(10,false);m.pathBytes(20,true)
        assertEquals(10L to 20L,m.paths());m.reset();assertEquals(0L to 0L,m.paths())
    }
    @Test fun quotaPersistsAndResets(){
        val start=BoostQuota.Record("2026-12-30","2026-12",0,0)
        val full=BoostQuota.reserve(start,"2026-12-30",BoostQuota.DAILY)!!
        assertNull(BoostQuota.reserve(full,"2026-12-30",1))
        assertNull(BoostQuota.reserve(full,"2026-12-29",1))
        val next=BoostQuota.reserve(full,"2026-12-31",1)!!
        assertEquals(1L,next.daily)
        assertEquals(BoostQuota.DAILY+1,next.monthly)
        assertEquals(1L,BoostQuota.reserve(next,"2027-01-01",1)!!.monthly)
        assertNull(BoostQuota.reserve(start.copy(monthly=BoostQuota.MONTHLY),"2026-12-31",1))
        assertNull(BoostQuota.reserve(start,"2026-12-30",Long.MAX_VALUE))
    }
}
