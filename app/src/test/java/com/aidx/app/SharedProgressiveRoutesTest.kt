package com.aidx.app

import dev.n2k02.networkcore.*
import org.junit.Assert.*
import org.junit.Test

class SharedProgressiveRoutesTest {
    private class Fake: SharedProgressiveRoutes.Selector {
        var result=AdaptiveDecision(AdaptiveRoute.WIFI,AdaptiveReason.COLD_START,0,true,AdaptiveBackend.RUST)
        var policy:AdaptivePolicy?=null
        var samples=0
        override fun reset() { samples=0 }
        override fun choose(policy:AdaptivePolicy,now:Long):AdaptiveDecision { this.policy=policy; return result }
        override fun observe(route:AdaptiveRoute,bytes:Long,elapsed:Long,header:Long,now:Long,outcome:AdaptiveOutcome):Boolean {
            samples++; return bytes>=65536 && elapsed>=10 && outcome==AdaptiveOutcome.COMPLETE
        }
    }
    private val good=SharedProgressiveRoutes.Snapshot(1L,true,true,true,true,true,1_000_000L,1000L)
    private fun SharedProgressiveRoutes.sample(s:SharedProgressiveRoutes.Snapshot=good) {
        val c=choose(s,65536,true); observe(s,c,AdaptiveRoute.WIFI,65536,100,10,AdaptiveOutcome.COMPLETE)
    }
    @Test fun warmNeedsTwoActualWifiCompletionsAndLaterNeededPiece() {
        val f=Fake(); val host=SharedProgressiveRoutes(f)
        assertFalse(host.choose(good,65536,true).tryMobile)
        host.sample(); assertFalse(host.choose(good,65536,true).tryMobile)
        host.sample(); assertTrue(host.choose(good,65536,true).warm)
        assertFalse(host.choose(good,65536,false).tryMobile)
        assertFalse(f.policy!!.mobileMayReplace)
    }
    @Test fun noConsentForegroundOrEligibleWifiMeansOrdinaryDefaultAndNoSecondary() {
        val host=SharedProgressiveRoutes(Fake())
        for(s in listOf(good.copy(consent=false), good.copy(foreground=false),good.copy(wifiEligible=false))) {
            assertEquals(AdaptiveRoute.DEFAULT,host.choose(s,65536,true).route)
            assertFalse(host.choose(s,65536,true).tryMobile)
        }
    }
    @Test fun unknownRoamingDemandOrQuotaNeverWarms() {
        val host=SharedProgressiveRoutes(Fake()); host.sample(); host.sample()
        for(s in listOf(good.copy(remainingBytes=65535),good.copy(targetKbps=0),good.copy(knownNonRoaming=false))) {
            assertFalse(host.choose(s,65536,true).tryMobile)
        }
    }
    @Test fun defaultCacheAndLateRouteDoNotCountAsWifi() {
        val f=Fake(); val host=SharedProgressiveRoutes(f); val c=host.choose(good,65536,true)
        host.observe(good,c,AdaptiveRoute.DEFAULT,65536,100,10,AdaptiveOutcome.COMPLETE)
        assertEquals(0,f.samples)
        host.choose(good.copy(generation=2),65536,true)
        host.choose(good,65536,true) // A->B->A: old A completion still obsolete.
        host.observe(good,c,AdaptiveRoute.WIFI,65536,100,10,AdaptiveOutcome.COMPLETE)
        assertEquals(0,f.samples)
        assertFalse(host.choose(good,65536,true).tryMobile)
    }
    @Test fun shareIsBoundedAndClearedOnPolicyChange() {
        val f=Fake(); val host=SharedProgressiveRoutes(f);host.sample();host.sample()
        f.result=AdaptiveDecision(AdaptiveRoute.DUAL,AdaptiveReason.MEASURED_BENEFIT,500,false,AdaptiveBackend.RUST)
        assertEquals(5,(1..10).count { host.choose(good,65536,true).tryMobile })
        assertFalse(host.choose(good,65536,true).tryMobile)
        assertFalse(host.choose(good.copy(remainingBytes=0),65536,true).tryMobile)
        assertFalse(host.choose(good,65536,true).tryMobile)
    }
    @Test fun conservativeNativeFallbackDoesNotBindOrWarm() {
        val f=Fake(); val host=SharedProgressiveRoutes(f);host.sample();host.sample()
        f.result=AdaptiveDecision(AdaptiveRoute.WIFI,AdaptiveReason.NATIVE_UNAVAILABLE,0,false,AdaptiveBackend.CONSERVATIVE)
        assertEquals(AdaptiveRoute.DEFAULT,host.choose(good,65536,true).route)
        assertFalse(host.choose(good,65536,true).tryMobile)
    }
    @Test fun actualExactCoreHostFallbackMatchesDefault() {
        val host=SharedProgressiveRoutes()
        assertEquals(AdaptiveRoute.DEFAULT,host.choose(good,65536,true).route)
        assertFalse(host.choose(good,65536,true).tryMobile)
    }
    @Test fun mobileGenerationAndPartialObservationResetEligibility() {
        val f=Fake(); val host=SharedProgressiveRoutes(f)
        val first=good.copy(cellGeneration=18L); val next=good.copy(cellGeneration=19L)
        host.sample(first);host.sample(first)
        assertTrue(host.choose(first,65536,true).warm)
        assertFalse(host.choose(next,65536,true).warm)
        val c=host.choose(next,65536,true)
        host.observe(next,c,AdaptiveRoute.WIFI,32000,100,10,AdaptiveOutcome.IGNORED)
        host.sample(next)
        assertFalse(host.choose(next,65536,true).warm)
    }
    @Test fun shareUsesBytesAndKeepsAcquiredSecondaryForWifiPiece() {
        val f=Fake(); val host=SharedProgressiveRoutes(f);host.sample();host.sample()
        f.result=AdaptiveDecision(AdaptiveRoute.DUAL,AdaptiveReason.MEASURED_BENEFIT,500,false,AdaptiveBackend.RUST)
        val a=host.choose(good,100,true); val b=host.choose(good,1000,true); val c=host.choose(good,100,true)
        assertFalse(a.tryMobile);assertFalse(b.tryMobile);assertTrue(c.tryMobile)
        assertTrue(a.keepSecondary && b.keepSecondary && c.keepSecondary)
    }
    @Test fun quotaRemainingAndActualRouteLabels() {
        val record=BoostQuota.Record("2026-12-31","2026-12",100,200)
        assertEquals(BoostQuota.DAILY-100,BoostQuota.remaining(record,"2026-12-31"))
        assertEquals(BoostQuota.DAILY,BoostQuota.remaining(record,"2027-01-01"))
        assertEquals(0L,BoostQuota.remaining(record,"2026-12-30"))
        val meter=NetMeter();meter.pathBytes(10,false);meter.pathBytes(20,false,true);meter.pathBytes(30,true)
        assertEquals(Triple(10L,20L,30L),meter.routeBytes());meter.reset();assertEquals(Triple(0L,0L,0L),meter.routeBytes())
    }
    @Test fun selectorSanityCheckRequiresNativeSafeDefaultAndResetsEvidence() {
        val f=Fake();val host=SharedProgressiveRoutes(f);host.sample();host.sample()
        f.result=AdaptiveDecision(AdaptiveRoute.DEFAULT,AdaptiveReason.USER_DEFAULT,0,false,AdaptiveBackend.RUST)
        assertTrue(host.verifyDefaultNative());assertEquals(0,f.samples)
        f.result=f.result.copy(backend=AdaptiveBackend.CONSERVATIVE)
        assertFalse(host.verifyDefaultNative())
        f.result=AdaptiveDecision(AdaptiveRoute.DUAL,AdaptiveReason.MEASURED_BENEFIT,500,false,AdaptiveBackend.RUST)
        assertFalse(host.verifyDefaultNative())
    }
    @Test fun sourceEligibilityDoesNotExpandPrivacyOrRedirectSurface() {
        fun eligible(same:Boolean=true,scheme:String?="https",host:String?="media.example.org",query:Boolean=false,user:Boolean=false,fragment:Boolean=false,custom:Boolean=false)=
            SharedProgressiveRoutes.sourceEligible(same,scheme,host,query,user,fragment,custom)
        assertTrue(eligible())
        assertFalse(eligible(same=false));assertFalse(eligible(scheme="http"));assertFalse(eligible(host="192.168.1.5"))
        assertFalse(eligible(host="router.local"));assertFalse(eligible(query=true));assertFalse(eligible(user=true));assertFalse(eligible(fragment=true));assertFalse(eligible(custom=true))
    }
    @Test fun sourceCloseAndReopenCannotReactivateLateWorker() {
        val lifetime=ProgressiveLifetime();val first=lifetime.begin()
        assertTrue(lifetime.active(first));lifetime.end();assertFalse(lifetime.active(first))
        val second=lifetime.begin();assertTrue(lifetime.active(second));assertFalse(lifetime.active(first))
    }
}
