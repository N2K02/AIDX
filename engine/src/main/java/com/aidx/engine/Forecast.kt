package com.aidx.engine

/**
 * Learns, for the video that is playing, how much processor time a picture costs from its compressed size.
 *
 * The next few pictures always wait in memory before they are decoded, so their cost can be predicted and
 * [Effort] can give a heavy scene more threads before it arrives instead of after pictures ran late.
 */
class Forecast(private val frameMs: Float) {
    // Work in units of one frame's time, size in units of 100 kB: both stay near 1, which suits the model.
    private val model = Learner(floatArrayOf(0.3f, 1.5f), 1f, 0.02f, 1e-4f)
    private val fed = ArrayDeque<Int>()
    private var error = 0f
    var trust = 0f; private set

    private fun features(bytes: Float) = floatArrayOf(1f, bytes / 100_000f)

    /** A picture of [bytes] was handed to the decoder. */
    fun fed(bytes: Int) { fed.addLast(bytes); if (fed.size > 256) fed.removeFirst() }

    /** After a seek the pictures in between never finish. */
    fun forget() { fed.clear() }

    /** The next [pictures] in order took [workMs] each, on average. */
    fun measured(pictures: Int, workMs: Float) {
        if (pictures <= 0 || workMs <= 0f || fed.size < pictures) return
        var sum = 0f
        repeat(pictures) { sum += fed.removeFirst() }
        val x = features(sum / pictures)
        val y = workMs / frameMs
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
        if (waiting.isEmpty() || trust == 0f) return average
        val guess = model.predict(features(waiting.sum().toFloat() / waiting.size)) * frameMs
        return maxOf(average, average + (guess - average) * trust)
    }
}
