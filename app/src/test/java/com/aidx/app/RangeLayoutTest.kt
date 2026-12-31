package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
class RangeLayoutTest {
    @Test fun warmupAndSeekAlignToOfflinePieces(){
        val piece=OfflinePieces.PIECE
        val first=RangeLayout.length(0,10_000_000,true,piece)
        assertEquals(SwiftReader.FIRST,first)
        assertEquals(piece-first,RangeLayout.length(first.toLong(),10_000_000,false,piece))
        assertEquals(piece,RangeLayout.length(piece.toLong(),10_000_000,false,piece))
        assertEquals(100,RangeLayout.length(piece.toLong()-100,10_000_000,true,piece))
        assertEquals(12,RangeLayout.length(piece.toLong(),piece+12L,false,piece))
    }
    @Test(timeout=5000) fun flightSerializesSameRange(){
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val second=AtomicBoolean()
        val a=Thread{RangeFlights.use("key",-1){entered.countDown();release.await()}}
        val b=Thread{RangeFlights.use("key",-1){second.set(true)}}
        try{
            a.start();assertTrue(entered.await(1,TimeUnit.SECONDS))
            b.start();Thread.sleep(50);assertFalse(second.get())
            release.countDown();b.join(1000);assertTrue(second.get())
        }finally{release.countDown();a.join(1000);b.join(1000)}
    }
}
