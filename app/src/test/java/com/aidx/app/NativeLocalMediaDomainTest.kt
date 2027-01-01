package com.aidx.app

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class NativeLocalMediaDomainTest {
    @Test fun scenesAreExactAndMalformedFallsBack(){
        val r=Random(71)
        for(w in 1..17)for(h in 1..13){
            val pixels=IntArray(w*h){r.nextInt()}
            assertArrayEquals(SceneRules.describeReference(pixels,w,h),SceneRules.describe(pixels,w,h),0f)
        }
        repeat(24){ trial->
            val pictures=(0..239).map{i->
                i*5000L to FloatArray(70){j->if(j==(i/60+trial)%64)1f else r.nextInt(3)*0.005f}
            }
            assertEquals(SceneRules.startsReference(pictures,1_200_000),SceneRules.starts(pictures,1_200_000))
        }
        assertNull(SceneNative.starts(listOf(0L to FloatArray(69)),10))
        assertNull(SceneNative.describe(IntArray(4),8,8))
    }
    @Test fun hashesAndRankingMatchReference(){
        val r=Random(39)
        repeat(24){
            val first=r.nextBytes(65536);val last=r.nextBytes(65536)
            val size=r.nextLong(131072,Long.MAX_VALUE)
            assertEquals(SubtitleRules.hashReference(size,first,last),SubtitleRules.hash(size,first,last))
        }
        val list=(0..255).map{FoundSubtitle(it.toLong(),"en","fixture-$it",r.nextInt(-2,12),r.nextBoolean(),r.nextBoolean(),false)}
        assertEquals(SubtitleRules.orderReference(list),SubtitleRules.order(list))
        assertNull(LocalMediaNative.hash(1,ByteArray(1),ByteArray(1)))
    }
    @Test fun episodeSelectionAndTimingRemainIdentical(){
        val r=Random(54)
        val episodes=(1..60).map{i->Episode("Fixture",1,i) to LibraryVideo("local-$i","Fixture $i","folder",1000,1,0,0)}
        val s=Series("Fixture",episodes)
        repeat(100){
            val watched=episodes.filter{r.nextBoolean()}.map{it.second.uri}.toSet()
            val recent=episodes.shuffled(r).take(r.nextInt(30)).map{RecentVideo(it.second.uri,it.second.title,r.nextLong(0,1000),1000)}
            assertEquals(SeriesRules.nextReference(s,watched,recent),SeriesRules.next(s,watched,recent))
        }
        val reconnect=Reconnect()
        assertEquals(listOf(500L,2000L,4000L,8000L,15000L,30000L,30000L,30000L,60000L,60000L,null),List(11){reconnect.next()})
        reconnect.worked();assertEquals(500L,reconnect.next(false));assertNull(reconnect.next(false))
        val ab=AbRepeat();ab.press(1000);ab.press(1499);assertEquals(1499L,ab.a);ab.press(1999)
        assertNull(ab.jump(1800));assertEquals(1499L,ab.jump(1999));ab.press(2000);assertNull(ab.a)
        val timer=SleepTimer();timer.start(1000,2);assertEquals(2,timer.minutesLeft(1000));assertFalse(timer.fired(120999));assertTrue(timer.fired(121000));assertNull(timer.deadlineMs)
        assertNull(LocalMediaNative.rule(3,Long.MAX_VALUE,2))
    }
    @Test fun requiredHostSymbols(){
        if(System.getProperty("requireAidxDomainNative")=="true"){
            assertTrue(SceneNative.verified());assertTrue(LocalMediaNative.verified())
        }
    }
}
