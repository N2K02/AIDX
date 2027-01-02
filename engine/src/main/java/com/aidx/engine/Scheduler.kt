package com.aidx.engine

/**
 * Chooses where the picture is enhanced, again and again while the video plays.
 *
 * The NPU works beside the decoder on its own thread, so it may use most of a frame's time. When it
 * falls behind, the phone is hot or the picture buffer runs dry, the GPU takes over at the next frame.
 * The NPU is then tried again after a pause that doubles with every failed try.
 */
class StageScheduler(@Volatile var frameMs: Float) {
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

    /** Reports one NPU run; negative means it failed. True when the NPU turned out to be too slow for its job. */
    fun npuTook(ms: Float, nowMs: Long): Boolean {
        if (!ms.isFinite() || ms < 0f) { dead = "the NPU stopped responding"; to(EnhanceStage.GPU, nowMs, dead); return false }
        if (++runs <= WARM_UP) return false // includes the chip waking up
        recent.addLast(ms)
        if (recent.size > WINDOW) recent.removeFirst()
        npuAverageMs = recent.sum() / recent.size
        if (recent.size >= WINDOW / 2 && npuAverageMs > frameMs * MAX_SHARE) {
            val text = "NPU needs %.0f ms, a frame lasts %.0f ms".format(java.util.Locale.ROOT, npuAverageMs, frameMs)
            rest(nowMs)
            to(EnhanceStage.GPU, nowMs, text)
            return true
        }
        return false
    }

    /** The NPU got a lighter job, so it may start again without the pause. */
    fun newJob() { restUntil = Long.MIN_VALUE; restMs = FIRST_REST_MS; recent.clear(); runs = 0; starving = 0 }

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

/**
 * Keeps AIDX's decoder on time with as little power as possible, several times a second.
 *
 * It measures how much processor time a picture really costs and gives the video that many threads.
 * If pictures still run late it uses every allowed thread at once, and only then saves work: first the
 * smoothing of pictures nothing refers to, then those pictures themselves. Quality returns when there is
 * time to spare, after a pause that doubles whenever returning turned out to be too early.
 */
class Effort(start: Int, private val max: Int, var frameMs: Float) {
    var threads = start.coerceIn(1, max); private set
    /** 0 everything, 1 no smoothing on side pictures, 2 side pictures left out. */
    var ease = 0; private set
    var reason = ""; private set
    private var late = 0
    private var full = 0
    private var easy = 0
    private var patience = CALM_EASE
    private var sinceReturn = Int.MAX_VALUE
    var catching = false; private set

    /**
     * After a seek everything since the last full picture has to be decoded before the first one can be shown.
     * All threads help with that, but it says nothing about whether the video is too heavy.
     */
    fun catchUp(): Boolean {
        late = 0; full = 0; easy = 0
        catching = true
        if (threads == max) return false
        threads = max
        reason = "catching up after a seek"
        return true
    }

    /**
     * [ready] of [capacity] pictures wait for the screen, [waiting] pieces of video wait for the decoder,
     * [workMs] is the expected processor time per picture (0: not known yet). [stuck]: reading the data alone takes
     * longer than a picture lasts, which more threads cannot change. True when something changed.
     */
    fun update(ready: Int, capacity: Int, waiting: Int, workMs: Float, thermal: Int, stuck: Boolean = false): Boolean {
        val beforeThreads = threads
        val beforeEase = ease
        if (sinceReturn < Int.MAX_VALUE) sinceReturn++
        // Without waiting input the file or network is slow, not the decoder.
        val behind = ready <= 1 && waiting >= 2 && !(catching && ready == 0 && late == 0)
        val need = if (workMs > 0f) kotlin.math.ceil(workMs * SPARE / frameMs).toInt().coerceIn(1, max) else threads
        if (catching && ready >= 3) {  // done: back to what the video needs, at once
            catching = false
            if (need < threads) { threads = need; easy = 0; reason = "caught up"; return true }
        }
        if (behind) {
            late++; easy = 0
            if (threads < max && thermal < 5 && !(stuck && threads >= need)) {
                threads = if (late == 1) maxOf(threads + 1, need).coerceAtMost(max) else max
                reason = "pictures were arriving late"
            } else if (++full >= FULL_BEFORE_EASE && ease < 2) {
                full = 0
                ease++
                if (sinceReturn < SOON) patience = (patience * 2).coerceAtMost(CALM_LONGEST)
                reason = if (stuck) "the data takes too long to read" else "all threads are busy"
            }
        } else {
            late = 0; full = 0
            easy = if (ready >= capacity - 3) easy + 1 else 0
            if (need > threads) { threads = need; easy = 0; reason = "the next pictures take about %.0f ms of work each".format(java.util.Locale.ROOT, workMs) }
            if (ease > 0) {
                if (easy >= patience) { ease--; easy = 0; sinceReturn = 0; reason = "there is time to spare" }
            } else if (easy >= CALM_THREADS && need < threads) {
                threads = need; easy = 0; reason = "there is time to spare"
            }
        }
        return threads != beforeThreads || ease != beforeEase
    }

    companion object {
        /** Threads wait for each other now and then, so they need more than the bare work. */
        const val SPARE = 1.4f
        const val PER_SECOND = 4
        const val FULL_BEFORE_EASE = PER_SECOND
        const val CALM_THREADS = 2 * PER_SECOND
        const val CALM_EASE = 5 * PER_SECOND
        const val CALM_LONGEST = 60 * PER_SECOND
        const val SOON = 10 * PER_SECOND
    }
}
