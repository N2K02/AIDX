package com.aidx.engine

import kotlin.math.abs

/**
 * Says exactly when a picture has to appear. The player hands pictures over up to 30 ms early and in steps of about
 * 10 ms. Showing them at once makes slow pans judder, so the screen gets the right moment with each of them.
 *
 * The sound's clock, which everything follows, is read in small jumps. Pictures come evenly, so an even step from the
 * last one is trusted more than the clock, which only corrects it slowly.
 */
class Pacer {
    private var lastNs = 0L
    private var lastUs = Long.MIN_VALUE

    fun forget() { lastUs = Long.MIN_VALUE }

    /** At [sampledNs] the film was at [positionUs]; the picture belongs to [timeUs]. 0: show it at once. */
    fun due(nowNs: Long, sampledNs: Long, positionUs: Long, timeUs: Long, speed: Float): Long {
        val pace = speed.coerceIn(0.1f, 8f).toDouble()
        val raw = sampledNs + ((timeUs - positionUs) * 1000 / pace).toLong()
        val step = if (lastUs == Long.MIN_VALUE) 0 else timeUs - lastUs
        val even = lastNs + (step * 1000 / pace).toLong()
        val due = if (step in 1..250_000 && abs(raw - even) < TRUST_NS) even + (raw - even) / 10 else raw
        lastNs = due; lastUs = timeUs
        // Late, or a picture that is shown out of turn, such as the first one after a seek.
        return if (due <= nowNs || due > nowNs + FAR_NS) 0 else due
    }

    private companion object { const val TRUST_NS = 12_000_000L; const val FAR_NS = 60_000_000L }
}
