package com.aidx.app

import dev.n2k02.networkcore.*

/** One progressive source. ARNE chooses; this bridge only enforces eligibility,
 * generation, and converts an advisory share into already-needed pieces. */
internal class SharedProgressiveRoutes(
    private val selector: Selector = NativeSelector(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    interface Selector {
        fun reset()
        fun choose(policy: AdaptivePolicy, now: Long): AdaptiveDecision
        fun observe(route: AdaptiveRoute, bytes: Long, elapsed: Long, header: Long, now: Long, outcome: AdaptiveOutcome): Boolean
    }
    private class NativeSelector: Selector {
        private val core = AdaptiveNetworkSelector()
        override fun reset() = core.reset()
        override fun choose(policy: AdaptivePolicy, now: Long) = core.choose(policy, now)
        override fun observe(route: AdaptiveRoute, bytes: Long, elapsed: Long, header: Long, now: Long, outcome: AdaptiveOutcome) =
            core.observe(route, bytes, elapsed, header, now, outcome)
    }
    companion object {
        /** Lexical public-host check is not a DNS/connected-address proof. No
         * redirected, identity-bearing or request-customized media is eligible. */
        fun sourceEligible(sameUri:Boolean,scheme:String?,host:String?,hasQuery:Boolean,
                           hasUserInfo:Boolean,hasFragment:Boolean,customRequest:Boolean):Boolean =
            sameUri&&scheme.equals("https",true)&&!hasUserInfo&&!hasFragment&&!customRequest&&
                AdaptiveWorkers.publicHost(host.orEmpty(),hasQuery)
    }
    data class Snapshot(
        val generation: Long?, val wifiEligible: Boolean, val cellEligible: Boolean,
        val knownNonRoaming: Boolean, val foreground: Boolean, val consent: Boolean,
        val remainingBytes: Long, val targetKbps: Long, val cellGeneration: Long? = null,
    )
    data class Choice(val generation: Long?, val epoch: Long, val route: AdaptiveRoute, val tryMobile: Boolean,
                      val warm: Boolean, val keepSecondary: Boolean, val reason: AdaptiveReason?)
    private var generation: Long? = null
    private var cellGeneration: Long? = null
    private var epoch = 0L
    private var observedWifi = 0
    private var credit = 0L
    @Synchronized fun reset() {
        selector.reset(); generation = null; cellGeneration = null; epoch++; observedWifi = 0; credit = 0L
    }
    /** Tiny no-network sanity check of the actual pinned native selector. This
     * tests only the safe OS-default decision, never actual dual-radio performance. */
    @Synchronized fun verifyDefaultNative():Boolean {
        return try {
            val d=selector.choose(AdaptivePolicy(mode=AdaptiveMode.SYSTEM_DEFAULT,
                defaultValidated=true,defaultMetered=false),clock())
            d.backend==AdaptiveBackend.RUST&&d.route==AdaptiveRoute.DEFAULT&&d.mobileSharePermille==0&&!d.warmSecondary
        } finally { reset() }
    }
    private fun update(snapshot: Snapshot) {
        val current = snapshot.generation.takeIf { snapshot.wifiEligible && snapshot.foreground && snapshot.consent }
        if (current != generation || (current != null && snapshot.cellGeneration != cellGeneration)) {
            reset(); generation = current; cellGeneration = snapshot.cellGeneration
        }
    }
    @Synchronized fun choose(snapshot: Snapshot, bytes: Int, laterPiece: Boolean): Choice {
        update(snapshot)
        val gen = generation
        if (gen == null || bytes <= 0) return Choice(null, epoch, AdaptiveRoute.DEFAULT, false, false, false, null)
        val quota = snapshot.remainingBytes >= bytes
        val measuredDemand = snapshot.targetKbps in 1..1_000_000
        val mobileAllowed = laterPiece && quota && measuredDemand && observedWifi >= 2 && snapshot.knownNonRoaming
        val p = AdaptivePolicy(mode = AdaptiveMode.AUTO,
            defaultValidated = true, defaultMetered = false, wifiValidated = true, wifiMetered = false,
            mobileValidated = snapshot.cellEligible, mobileRoaming = !snapshot.knownNonRoaming,
            foreground = snapshot.foreground, explicitRoutes = true, mobileConsent = mobileAllowed,
            dualConsent = mobileAllowed, parallelSupported = true, allowMetered = mobileAllowed,
            vpnOrProxy = false, dataSaver = false, powerSaver = false, thermalLimited = false,
            mobileMayReplace = false, secondaryMayAcquire = mobileAllowed,
            remainingMobileBytes = snapshot.remainingBytes.coerceAtLeast(0), requestedBytes = bytes.toLong(),
            targetKbps = snapshot.targetKbps.coerceIn(0, 1_000_000))
        val d = selector.choose(p, clock())
        val selected = d.route
        if (d.backend == AdaptiveBackend.CONSERVATIVE) { credit = 0L; return Choice(gen, epoch, AdaptiveRoute.DEFAULT, false, false, false, d.reason) }
        if (selected == AdaptiveRoute.DUAL && mobileAllowed && snapshot.cellEligible) {
            val cost=bytes.toLong()*1000
            credit=(credit + bytes.toLong()*d.mobileSharePermille.coerceIn(0,500)).coerceAtMost(2_097_152_000L)
            val mobile=credit>=cost
            if(mobile)credit-=cost
            return Choice(gen, epoch, if (mobile) AdaptiveRoute.MOBILE else AdaptiveRoute.WIFI, mobile, false, true, d.reason)
        }
        credit = 0L
        val warm = selected == AdaptiveRoute.WIFI && mobileAllowed && d.warmSecondary
        return Choice(gen, epoch, if (selected in setOf(AdaptiveRoute.WIFI, AdaptiveRoute.DUAL)) AdaptiveRoute.WIFI else AdaptiveRoute.DEFAULT,
            warm, warm, warm, d.reason)
    }
    /** Caller only passes real bound, fully validated payload, or typed transport failure.
     * Late results from an obsolete route cannot influence current selection. */
    @Synchronized fun observe(snapshot: Snapshot, choice: Choice, route: AdaptiveRoute, bytes: Long,
                              elapsedMs: Long, headerMs: Long, outcome: AdaptiveOutcome) {
        update(snapshot)
        if (generation == null || choice.generation != generation || choice.epoch != epoch || route !in setOf(AdaptiveRoute.WIFI, AdaptiveRoute.MOBILE)) return
        if (route == AdaptiveRoute.MOBILE && !snapshot.cellEligible) return
        if (selector.observe(route, bytes, elapsedMs, headerMs, clock(), outcome) &&
            route == AdaptiveRoute.WIFI && outcome == AdaptiveOutcome.COMPLETE) observedWifi = (observedWifi + 1).coerceAtMost(2)
    }
}

/** A source can be reopened while an interrupted old worker is returning from
 * platform IO. A late worker must never become active again for the new open. */
internal class ProgressiveLifetime {
    private val generation=java.util.concurrent.atomic.AtomicLong()
    fun begin():Long=generation.incrementAndGet()
    fun end(){generation.incrementAndGet()}
    fun active(token:Long):Boolean=generation.get()==token
}
