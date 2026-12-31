package com.aidx.engine

/** Which cores may run the decoder. Phones mix slow, medium and fast ones. */
enum class Placement(val label: String) {
    ANYWHERE("any core"), READERS_FAST("reading on fast cores"), ALL_FAST("fast cores only"),
}

/**
 * Finds out by trying which [Placement] finishes pictures soonest on this phone.
 *
 * More threads do not help when one of them sits on a slow core and the others wait for it. While a video needs
 * several threads, every placement is timed for a moment, the best one stays, and the runner-up gets another
 * chance now and then, because heat and other apps change the answer. Light videos leave the choice to Android.
 */
class CoreChooser(private val fastCores: Int) {
    var placement = Placement.ANYWHERE; private set
    var reason = ""; private set
    private val score = FloatArray(Placement.entries.size)
    private var seen = 0
    private var sum = 0f
    private var settled = 0
    private var testing = false
    private var busy = 0

    /** [paceMs]: real time the slowest stage needs per picture. [weight]: how heavy these pictures are, 1 is average. True when the placement changed. */
    fun update(heavy: Boolean, paceMs: Float, weight: Float, thermal: Int): Boolean {
        val before = placement
        // One second of need decides for the rest of the video: on fast cores it needs fewer threads, which must
        // not send it back to the slow ones.
        if (busy < PROOF) busy = if (heavy) busy + 1 else 0
        if (busy < PROOF || fastCores < 2 || thermal >= 3) {
            seen = 0; sum = 0f; testing = false
            placement = Placement.ANYWHERE
            if (before != placement) reason = if (thermal >= 3) "the phone is hot" else "the video is light"
            return before != placement
        }
        if (!testing && score.any { it == 0f }) {  // not measured yet: the most promising first
            begin(ORDER.first { score[it.ordinal] == 0f })
            reason = "trying what is fastest"
            return before != placement
        }
        if (paceMs <= 0f) return false
        if (++seen > SETTLE) sum += paceMs / weight.coerceIn(0.25f, 4f)
        if (seen < SETTLE + WINDOW) return false
        val measured = sum / WINDOW
        val old = score[placement.ordinal]
        score[placement.ordinal] = if (old == 0f) measured else old * 0.4f + measured * 0.6f
        seen = SETTLE; sum = 0f
        val untried = ORDER.firstOrNull { score[it.ordinal] == 0f }
        if (untried != null) { begin(untried); return true }
        val best = ORDER.minBy { score[it.ordinal] * if (it == placement) 1f - MARGIN else 1f }
        if (testing || best != placement) {
            testing = false; settled = 0
            if (best != placement) { placement = best; seen = 0 }
            reason = "%.0f ms a picture, others need %.0f".format(java.util.Locale.ROOT, score[best.ordinal], ORDER.filter { it != best }.minOf { score[it.ordinal] })
        } else if (++settled >= RETRY) {
            settled = 0
            begin(ORDER.filter { it != placement }.minBy { score[it.ordinal] })
            reason = "checking again"
        }
        return before != placement
    }

    private fun begin(p: Placement) { placement = p; testing = true; seen = 0; sum = 0f }

    companion object {
        private val ORDER = listOf(Placement.ALL_FAST, Placement.READERS_FAST, Placement.ANYWHERE)
        /** Measurements arrive four times a second. */
        const val SETTLE = 2
        const val WINDOW = 5
        const val RETRY = 30
        const val MARGIN = 0.05f
        const val PROOF = 4
        /** From this many threads on, the choice of cores matters. */
        const val HEAVY = 3
    }
}

/** How fast Android should run the decoder's cores. */
object Pace {
    /** The time a picture may take: short while few pictures are in store, relaxed when there are plenty. */
    fun targetMs(frameMs: Float, ready: Int, capacity: Int, thermal: Int): Float = frameMs * when {
        thermal >= 3 -> 0.95f
        ready * 3 < capacity -> 0.45f
        ready * 3 < capacity * 2 -> 0.65f
        else -> 0.85f
    }

    /** Finished pictures kept in store. More of them bridge heavier scenes, but large ones need a lot of memory. */
    fun store(width: Int, height: Int, deep: Boolean): Int {
        if (width <= 0 || height <= 0) return 10
        val bytes = width.toLong() * height * 3 / 2 * if (deep) 2 else 1
        return (STORE_BYTES / bytes).coerceIn(8, 20).toInt()
    }
    private const val STORE_BYTES = 80_000_000L
}

/** Remembers from video to video what a picture of each format costs on this phone, so the next one starts right. */
class CostBook {
    private val models = HashMap<Int, Learner>()
    private fun fresh() = Learner(floatArrayOf(0.2f, 1.5f, 0.5f), 1f, 0.05f, 1e-4f)
    private fun features(width: Int, height: Int, bytes: Float) = floatArrayOf(1f, width.toFloat() * height / 2_000_000f, bytes / 100_000f)

    /** Processor time per picture, or null while this format is new. */
    @Synchronized fun expect(codec: Int, width: Int, height: Int, bytes: Float): Float? {
        val m = models[codec]?.takeIf { it.samples >= ENOUGH } ?: return null
        if (width <= 0 || height <= 0 || !bytes.isFinite() || bytes < 0f) return null
        return (m.predict(features(width, height, bytes)) * SCALE).takeIf { it > 1f }
    }
    @Synchronized fun learn(codec: Int, width: Int, height: Int, bytes: Float, workMs: Float) {
        if (width <= 0 || height <= 0 || !workMs.isFinite() || workMs <= 0f || !bytes.isFinite() || bytes < 0f) return
        models.getOrPut(codec, ::fresh).learn(features(width, height, bytes), workMs / SCALE)
    }
    @Synchronized fun save(): String = models.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value.save()}" }
    @Synchronized fun load(text: String) {
        models.clear()
        text.split(';').forEach { part ->
            val codec = part.substringBefore('=', "").toIntOrNull() ?: return@forEach
            val m = fresh()
            if (m.load(part.substringAfter('='))) models[codec] = m
        }
    }

    companion object {
        const val ENOUGH = 3
        private const val SCALE = 25f
        /** Threads a new video should start with. */
        fun threads(workMs: Float, frameMs: Float, max: Int) = kotlin.math.ceil(workMs * Effort.SPARE / frameMs).toInt().coerceIn(2.coerceAtMost(max), max)
    }
}
