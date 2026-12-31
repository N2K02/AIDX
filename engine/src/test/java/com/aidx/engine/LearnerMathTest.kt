package com.aidx.engine

import org.junit.Assert.*
import org.junit.Test

class LearnerMathTest {
    @Test fun matchesSharedNativeReferenceVector() {
        val actual = LearnerMath.reference(floatArrayOf(0.3f,1.5f),floatArrayOf(1f,0f,0f,1f),
            floatArrayOf(1f,2f),2f,0.02f,0.0001f)!!
        assertArrayEquals(floatArrayOf(.041035857f,.9820717f,.8008968f,-.3984064f,-.3984064f,.2032872f),actual,1e-5f)
    }
    @Test fun malformedFeatureOrPersistedCovarianceDoesNotPoisonState() {
        val model = Learner(floatArrayOf(0.3f,1.5f),1f,0.02f)
        val before = model.save()
        for (features in listOf(floatArrayOf(1f),floatArrayOf(1f,Float.NaN),floatArrayOf(1f,1e9f))) {
            model.learn(features,1f)
            assertTrue(model.predict(features).isFinite())
            assertTrue(model.doubt(features).isFinite())
            assertEquals(before,model.save())
        }
        for (bad in listOf("-1,0.3,1.5,1,0,0,1","1,0.3,1.5,1,9,9,1",
            "1,0.3,1.5,1,1,0,1","1,0.3,1.5,11,0,0,1","1,10000000,1.5,1,0,0,1","0".repeat(4097))) {
            assertFalse(bad.take(50),model.load(bad))
            assertEquals(before,model.save())
        }
        repeat(1000) { val x=(it%17)/10f; model.learn(floatArrayOf(1f,x),0.4f+0.8f*x) }
        assertEquals(.4f,model.predict(floatArrayOf(1f,0f)),.04f)
        assertEquals(1.2f,model.predict(floatArrayOf(1f,1f)),.04f)
        val restored = Learner(floatArrayOf(0.3f,1.5f),1f,.02f)
        assertTrue(restored.load(model.save()))
        assertEquals(model.save(),restored.save())
    }
    @Test fun staleIdleAndInvalidBatterySamplesNeverBecomeTrainingData() {
        val s=PowerSampler(0,6000)
        var result:PowerSampler.Sample?=null
        for (i in 0..6) result=s.add(i*1000L,"plan",0.3f,0,0)
        assertNull(result)
        for (i in 7..12) result=s.add(i*1000L,"plan",Float.POSITIVE_INFINITY,(i-6)*30L,0)
        assertNotNull(result); assertNull(result!!.amps)
        assertNull(s.add(50_000,"plan",0.2f,300,0)) // long suspension cannot teach one stale window
        assertNull(s.add(51_000,"plan",0.2f,100,0)) // counters reset
    }
    @Test fun forecastOverflowDropsUnknownPrefixAndSkipsInvalidObservations() {
        val f=Forecast(40f)
        repeat(300) { f.fed(1000) }
        f.measured(44,80f) // lost prefix; never assign its cost to a different frame
        assertEquals(0f,f.trust,0f)
        repeat(16) { f.fed(30000); f.measured(1,Float.NaN) }
        assertEquals(0f,f.trust,0f)
        f.forget()
        repeat(120) { val bytes=20000+(it%7)*10000; f.fed(bytes); f.measured(1,20f+bytes/1000f) }
        assertTrue(f.next(List(8){Int.MAX_VALUE},40f).isFinite())
        assertTrue(f.next(listOf(-1),Float.NaN).isFinite())
    }
}
