package com.aidx.engine

enum class NpuTask(val label: String) { SHARPEN("sharpening"), DETAIL("upscaling") }

/**
 * Gives the NPU the job that is worth it. Sharpening is something the GPU does just as well. Predicting the
 * detail that is missing when a small video fills a large screen is not, so that comes first where it helps.
 */
class NpuJobs {
    private class Pause(var untilMs: Long, var lengthMs: Long)
    private val pauses = HashMap<Triple<Int, Int, Int>, Pause>()
    private val refused = HashSet<Pair<Int, Int>>()

    /** Screen sizes are those of the picture on the screen; 0 means nothing was shown yet. */
    @Synchronized fun pick(width: Int, height: Int, deep: Boolean, screenWidth: Int, screenHeight: Int, now: NpuTask): NpuTask {
        val pixels = width.toLong() * height
        if (deep || pixels <= 0 || pixels > MOST) return NpuTask.SHARPEN
        val scale = kotlin.math.sqrt(screenWidth.toDouble() * screenHeight / pixels)
        return if (scale >= (if (now == NpuTask.DETAIL) STAY else START)) NpuTask.DETAIL else NpuTask.SHARPEN
    }

    private fun key(width: Int, height: Int, frameMs: Float) = Triple(width, height, Math.round(1000 / frameMs))
    @Synchronized fun paused(width: Int, height: Int, frameMs: Float, nowMs: Long) =
        (width to height) in refused || pauses[key(width, height, frameMs)].let { it != null && nowMs < it.untilMs }

    /** Too slow at the moment. That can change, so it is only a pause; it doubles while nothing gets better. Returns its length. */
    @Synchronized fun pause(width: Int, height: Int, frameMs: Float, nowMs: Long, late: Boolean): Long {
        val p = pauses.getOrPut(key(width, height, frameMs)) { Pause(0, 0) }
        // A test costs the playback nothing. Late pictures were seen, so those get more time.
        p.lengthMs = (p.lengthMs * 2).coerceIn(if (late) 20_000L else 5_000L, if (late) 120_000L else 30_000L)
        p.untilMs = nowMs + p.lengthMs
        return p.lengthMs
    }
    @Synchronized fun good(width: Int, height: Int, frameMs: Float) { pauses.remove(key(width, height, frameMs)) }
    /** The NPU does not take this size at all, which stays so. */
    @Synchronized fun refuse(width: Int, height: Int) { refused.add(width to height) }

    companion object {
        const val START = 1.25
        const val STAY = 1.15
        const val MOST = 2_100_000L // up to Full HD
        /** One for the whole app: what is too slow for one decoder is too slow for the other. */
        internal val shared = NpuJobs()
        /** Share of the time between two pictures that upscaling may take, so the screen stage has the rest. */
        const val SHARE = 0.6f
    }
}

/**
 * Decides picture by picture whether the NPU upscales. Before it may touch the playback it is timed beside it, and
 * when it gets too slow it pauses and is timed again, so it comes back as soon as it is fast enough.
 */
class UpscaleGate(private val share: Float, private val jobs: NpuJobs = NpuJobs.shared, private val tell: (String) -> Unit = {}) {
    enum class Step { NOTHING, TEST, USE }
    private var width = 0
    private var height = 0
    private var frameMs = 0f
    private var asked = false
    private var seen = 0
    private var since = 0L
    private var told = false
    var using = false; private set

    /** [state], [ms] and [tests] come from the native upscaler. */
    fun step(nowMs: Long, width: Int, height: Int, frameMs: Float, wanted: Boolean, state: Int, ms: Float, tests: Int): Step {
        if (width != this.width || height != this.height) { this.width = width; this.height = height; stop(); told = false }
        this.frameMs = frameMs
        if (!wanted || width<=0 || height<=0 || !frameMs.isFinite() || frameMs<=0f ||
            jobs.paused(width, height, frameMs, nowMs)) { stop(); return Step.NOTHING }
        if ((using || asked) && state == 3) { jobs.refuse(width, height); stop(); tell("NPU: does not take ${width}x$height"); return Step.NOTHING }
        if (using) {
            if (!ms.isFinite() || ms<=0f) { rest(nowMs,false,"invalid timing"); return Step.NOTHING }
            if (ms > frameMs * share) { slow(nowMs, ms); return Step.NOTHING }
            if (nowMs - since > PROVEN_MS) jobs.good(width, height, frameMs)
            return Step.USE
        }
        if (asked && tests != seen) {
            if (!ms.isFinite() || ms<=0f) { rest(nowMs,false,"invalid timing"); return Step.NOTHING }
            if (ms > frameMs * share) { slow(nowMs, ms); return Step.NOTHING }
            asked = false; using = true; since = nowMs; told = false
            tell("Brain: NPU upscales ${width}x$height to twice the size, %.0f ms".format(java.util.Locale.ROOT, ms))
            return Step.USE
        }
        if (asked && state == 1) return Step.NOTHING
        if (!asked) { asked = true; seen = tests }
        return Step.TEST
    }

    fun slow(nowMs: Long, ms: Float) = rest(nowMs, false, "needs %.0f ms of %.0f".format(java.util.Locale.ROOT, ms, frameMs))
    /** Pictures ran late while the NPU upscaled. */
    fun late(nowMs: Long) = rest(nowMs, true, "pictures ran late")

    private fun rest(nowMs: Long, late: Boolean, why: String) {
        val length = jobs.pause(width, height, frameMs, nowMs, late)
        if (using || !told) tell("NPU: upscaling pauses, $why, next try in ${length / 1000} s")
        told = true
        stop()
    }
    private fun stop() { asked = false; using = false }
    private companion object { const val PROVEN_MS = 60_000L }
}
