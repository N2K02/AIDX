package com.aidx.app

/** Actual default-route payload samples, not a claim that Android bound those bytes to Wi-Fi.
 * Parallel primary requests share busy wall time rather than double-counting their durations.
 * This meter belongs to one progressive source, never a persistent profile. */
internal class PrimaryRouteMeter(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    data class Sample(val sequence: Long, val atMs: Long, val kbps: Long)
    private var active = 0
    private var since = clock()
    private var busyMs = 0L
    private var bytes = 0L
    private var sequence = 0L
    private var latest: Sample? = null

    @Synchronized fun begin() { settle(); active++ }
    @Synchronized fun read(n: Int) {
        if (n <= 0 || active == 0) return
        settle(); bytes = (bytes + n).coerceAtMost(16L * 1024 * 1024)
        publish()
    }
    @Synchronized fun end() { settle(); active = (active - 1).coerceAtLeast(0); publish() }
    @Synchronized fun sample(): Sample? { settle(); publish(); return latest }
    private fun settle() {
        val now = clock()
        if (active > 0) busyMs = (busyMs + (now - since).coerceIn(0, 10_000)).coerceAtMost(10_000)
        since = now
    }
    private fun publish() {
        if (busyMs >= 500 && bytes >= 64 * 1024) {
            latest = Sample(++sequence, since, bytes * 8 / busyMs)
            bytes = 0; busyMs = 0
        } else if (busyMs >= 4_000) {
            // No measurable payload while an actual primary request was in flight.
            // It is a real low-throughput sample, not a zero when there was no request.
            latest = Sample(++sequence, since, bytes * 8 / busyMs)
            bytes = 0; busyMs = 0
        }
    }
}

/** Intelligent mode never buys mobile payload merely because there is another worker.
 * Two distinct recent primary samples below demand permit a bounded boost; two with
 * headroom turn it off. Strict modes and Eco are never allowed. All actual mobile
 * eligibility/permissions/quotas are independently rechecked by PlaybackBoost. */
internal class IntelligentRoutePolicy(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    enum class Reason { MODE, UNKNOWN, OBSERVE, PRIMARY_LIMITED, PRIMARY_ENOUGH, HYSTERESIS, TURBO }
    data class Choice(val mobile: Boolean, val reason: Reason, val changed: Boolean)
    private var active = false
    private var low = 0
    private var high = 0
    private var lastSequence = 0L
    private var changedAt = Long.MIN_VALUE

    @Synchronized fun choose(mode: PlaybackNetworkMode, demandKbps: Long, sample: PrimaryRouteMeter.Sample?): Choice {
        val before = active
        val now = clock()
        fun result(reason: Reason): Choice {
            if (before != active) changedAt = now
            return Choice(active, reason, before != active)
        }
        if (!mode.permitsBoost) { active = false; low = 0; high = 0; return result(Reason.MODE) }
        if (mode == PlaybackNetworkMode.TURBO) { active = true; low = 0; high = 0; return result(Reason.TURBO) }
        if (demandKbps !in 1..1_000_000 || sample == null || now - sample.atMs !in 0..8_000) {
            active = false; low = 0; high = 0
            lastSequence = sample?.sequence ?: 0L
            return result(Reason.UNKNOWN)
        }
        if (sample.sequence <= lastSequence) return result(Reason.OBSERVE)
        lastSequence = sample.sequence
        when {
            sample.kbps < demandKbps -> { low = (low + 1).coerceAtMost(2); high = 0 }
            sample.kbps >= demandKbps + demandKbps / 2 -> { high = (high + 1).coerceAtMost(2); low = 0 }
            else -> { low = 0; high = 0 }
        }
        val dwell = changedAt == Long.MIN_VALUE || now - changedAt >= 3_000
        if (!active && low == 2 && dwell) { active = true; return result(Reason.PRIMARY_LIMITED) }
        if (active && high == 2 && dwell) { active = false; return result(Reason.PRIMARY_ENOUGH) }
        return result(if (active || low > 0) Reason.HYSTERESIS else Reason.OBSERVE)
    }
}
