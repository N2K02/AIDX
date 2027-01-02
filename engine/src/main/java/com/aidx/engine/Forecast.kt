package com.aidx.engine

/**
 * Learns, for the video that is playing, how much processor time a picture costs from its compressed size.
 *
 * The next few pictures always wait in memory before they are decoded, so their cost can be predicted and
 * [Effort] can give a heavy scene more threads before it arrives instead of after pictures ran late.
 */
class Forecast(frameMs: Float) {
    private val frameMs = frameMs.takeIf { it.isFinite() && it in 1f..1000f } ?: 40f
    // Work in units of one frame's time, size in units of 100 kB: both stay near 1, which suits the model.
    private val model = Learner(floatArrayOf(0.3f, 1.5f), 1f, 0.02f, 1e-4f)
    private val fed = ArrayDeque<Int>()
    private var error = 0f
    private var unknown = 0
    var trust = 0f; private set

    private fun features(bytes: Float) = floatArrayOf(1f, bytes / 100_000f)

    /** A picture of [bytes] was handed to the decoder. */
    fun fed(bytes: Int) {
        fed.addLast(bytes)
        if (fed.size > 256) { fed.removeFirst(); if (unknown < Int.MAX_VALUE) unknown++ }
    }

    /** After a seek the pictures in between never finish. */
    fun forget() { fed.clear(); unknown = 0 }

    /** The next [pictures] in order took [workMs] each, on average. */
    fun measured(pictures: Int, workMs: Float) {
        if (pictures <= 0) return
        if (unknown > 0) {
            // Overflow dropped old feed records; consume that unknown prefix and
            // skip its mixed batch rather than train against later frames.
            val lost = minOf(unknown,pictures); unknown -= lost
            val known = pictures-lost
            if (known > fed.size) { forget(); return }
            repeat(known) { fed.removeFirst() }; return
        }
        if (fed.size < pictures) { forget(); return }
        var sum = 0L
        var valid = true
        repeat(pictures) { val next=fed.removeFirst(); if (next<0) valid=false else sum += next }
        if (!valid || !workMs.isFinite() || workMs <= 0f) return
        val x = features((sum.toDouble()/pictures).toFloat())
        val y = workMs / frameMs
        if (!y.isFinite() || y <= 0f || y > 1_000_000f) return
        val miss = kotlin.math.abs(model.predict(x) - y) / y
        error = if (model.samples == 0) 1f else error * 0.8f + miss.coerceAtMost(2f) * 0.2f
        model.learn(x, y)
        trust = if (model.samples < 4) 0f else (1f - 2f * error).coerceIn(0f, 1f)
    }

    /**
     * Expected work per picture for the [waiting] sizes. Starts from the [average] so far and moves towards
     * the prediction as far as the model has earned it. Never below the average: saving can wait, delays cannot.
     */
    fun next(waiting: List<Int>, average: Float): Float {
        val baseline = average.takeIf { it.isFinite() && it >= 0f } ?: frameMs
        if (waiting.isEmpty() || waiting.size > 256 || waiting.any { it<0 } || trust == 0f) return baseline
        val mean = waiting.sumOf(Int::toLong).toDouble()/waiting.size
        val guess = model.predict(features(mean.toFloat())) * frameMs
        return maxOf(baseline, baseline + (guess - baseline) * trust)
    }
}
