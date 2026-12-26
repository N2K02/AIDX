package com.aidx.engine

/**
 * Chooses where the picture is enhanced, again and again while the video plays.
 *
 * The NPU works beside the decoder on its own thread, so it may use most of a frame's time. When it
 * falls behind, the phone is hot or the picture buffer runs dry, the GPU takes over at the next frame.
 * The NPU is then tried again after a pause that doubles with every failed try.
 */
class StageScheduler(private val frameMs: Float) {
    var stage = EnhanceStage.NONE; private set
    var reason = ""; private set
    var switches = 0; private set
    var npuAverageMs = 0f; private set

    private val recent = ArrayDeque<Float>()
    private var runs = 0
    private var starving = 0
    private var restUntil = Long.MIN_VALUE
    private var restMs = FIRST_REST_MS
    private var npuSince = 0L
    private var dead = ""
    private var started = false

    /** Called for every frame. [ready] is how many finished pictures are waiting for the screen. */
    fun decide(nowMs: Long, mode: EnhanceMode, npuReady: Boolean, thermal: Int, ready: Int, why: String = ""): EnhanceStage {
        if (stage == EnhanceStage.NPU) {
            starving = if (ready == 0 && runs > WARM_UP) starving + 1 else 0
            if (starving >= STARVED) { starving = 0; rest(nowMs); return to(EnhanceStage.GPU, nowMs, "pictures were arriving late") }
            if (nowMs - npuSince > PROVEN_MS) restMs = FIRST_REST_MS
        }
        val (next, cause) = when {
            mode == EnhanceMode.OFF -> EnhanceStage.NONE to why.ifEmpty { "switched off" }
            thermal >= 4 -> EnhanceStage.NONE to "the phone is very hot"
            mode == EnhanceMode.GPU -> EnhanceStage.GPU to why.ifEmpty { "GPU chosen in settings" }
            dead.isNotEmpty() -> EnhanceStage.GPU to dead
            !npuReady -> EnhanceStage.GPU to "NPU not available"
            thermal == 3 -> EnhanceStage.GPU to "the phone is hot"
            nowMs < restUntil -> EnhanceStage.GPU to reason
            else -> EnhanceStage.NPU to if (switches == 0) "NPU ready" else "trying the NPU again"
        }
        return to(next, nowMs, cause)
    }

    /** Reports one NPU run; negative means it failed. */
    fun npuTook(ms: Float, nowMs: Long) {
        if (ms < 0f) { dead = "the NPU stopped responding"; to(EnhanceStage.GPU, nowMs, dead); return }
        if (++runs <= WARM_UP) return // includes the chip waking up
        recent.addLast(ms)
        if (recent.size > WINDOW) recent.removeFirst()
        npuAverageMs = recent.sum() / recent.size
        if (recent.size >= WINDOW / 2 && npuAverageMs > frameMs * MAX_SHARE) {
            val text = "NPU needs %.0f ms, a frame lasts %.0f ms".format(java.util.Locale.ROOT, npuAverageMs, frameMs)
            rest(nowMs)
            to(EnhanceStage.GPU, nowMs, text)
        }
    }

    private fun rest(nowMs: Long) { restUntil = nowMs + restMs; restMs = (restMs * 2).coerceAtMost(LONGEST_REST_MS) }

    private fun to(next: EnhanceStage, nowMs: Long, why: String): EnhanceStage {
        if (next == stage && started) return stage
        if (started) switches++
        started = true
        stage = next
        reason = why
        if (next == EnhanceStage.NPU) { recent.clear(); runs = 0; starving = 0; npuSince = nowMs }
        return next
    }

    companion object {
        /** The user's setting is the limit; inside it the brain's plan decides. */
        fun mode(setting: EnhanceMode, saving: Boolean, planned: EnhanceStage?): EnhanceMode = when {
            saving || setting == EnhanceMode.OFF || planned == EnhanceStage.NONE -> EnhanceMode.OFF
            setting == EnhanceMode.GPU || planned == EnhanceStage.GPU -> EnhanceMode.GPU
            else -> EnhanceMode.AUTO
        }

        const val MAX_SHARE = 0.8f
        const val WARM_UP = 5
        const val WINDOW = 20
        const val STARVED = 8
        const val FIRST_REST_MS = 15_000L
        const val LONGEST_REST_MS = 120_000L
        const val PROVEN_MS = 60_000L
    }
}

/** Adds decoder threads when pictures arrive late and removes them when there is time to spare. */
class ThreadGovernor(start: Int, private val max: Int) {
    var threads = start.coerceIn(1, max); private set
    private val floor = threads
    private var late = 0
    private var easy = 0

    /** Once a second. True when [threads] changed. */
    fun update(ready: Int, capacity: Int, thermal: Int): Boolean {
        late = if (ready <= 1) late + 1 else 0
        easy = if (ready >= capacity - 2) easy + 1 else 0
        val before = threads
        if (late >= 2 && thermal < 4) { threads = (threads + 1).coerceAtMost(max); late = 0 }
        // Heat justifies going below the planned count; otherwise only extra threads are given back.
        if (easy >= 6) { threads = (threads - 1).coerceAtLeast(if (thermal >= 2) 1 else floor); easy = 0 }
        return threads != before
    }
}
