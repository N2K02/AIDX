package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
class PlaybackNetworkModeTest {
    @Test fun modesBoundConcurrency(){
        assertEquals(1,PlaybackNetworkMode.ECO.workers)
        assertEquals(4,PlaybackNetworkMode.INTELLIGENT.workers)
        assertEquals(6,PlaybackNetworkMode.TURBO.workers)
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
