package com.aidx.engine

/** Battery current as Android reports it: microamperes on most phones, milliamperes on some; the sign varies. */
object BatteryReading {
    fun amps(raw: Int): Float? {
        if (raw == 0 || raw == Int.MIN_VALUE) return null
        val v = kotlin.math.abs(raw.toFloat())
        return if (v < 10_000f) v / 1_000f else v / 1_000_000f
    }
}

/**
 * Lets the [Brain] steer real playback: answers which decoder takes a video, feeds measurements back and
 * says when to move. Sharpening may move at any time. The decoder moves rarely, because that is visible.
 */
class Pilot(private val brain: Brain, private val sampler: PowerSampler = PowerSampler()) {
    private data class Video(val width: Int, val height: Int, val fps: Int)
    data class Step(val stage: EnhanceStage?, val moveDecoder: Boolean, val text: String?, val why: String)

    private val aidx = HashMap<Video, Boolean>()
    private var order = DecoderOrder.AUTOMATIC
    private var rules = Brain.Rules()
    private var now = Situation(0, 0, 0f, 0, 0.5f, 1f, false)
    private var adaptive = false
    private var chipOnly = false
    private var movedAt: Long? = null
    private var urgent = false
    private var lastText = ""

    /** [adaptive] streams offer one picture in many sizes, so all sizes must go to the same decoder. */
    @Synchronized fun newVideo(order: DecoderOrder, adaptive: Boolean) {
        this.order = order; this.adaptive = adaptive
        aidx.clear(); chipOnly = false; movedAt = null; urgent = false; lastText = ""
    }

    /** The latest state of the phone and the user's limits. Size and speed of the picture are ignored here. */
    @Synchronized fun phone(s: Situation, r: Brain.Rules) { now = s; rules = r }

    /** For the rest of this video, for example because AIDX was too slow. */
    @Synchronized fun useChip() { chipOnly = true }

    /** The user changed something that depends on the decoder; do not wait for the next regular moment. */
    @Synchronized fun hurry() { urgent = true }

    /** Called for every track of a video AIDX could decode. The answer stays the same until [step] says otherwise. */
    @Synchronized fun accepts(width: Int, height: Int, fps: Float): Boolean = when {
        chipOnly || order == DecoderOrder.ANDROID_FIRST -> false
        order == DecoderOrder.AIDX_FIRST -> true
        else -> aidx.getOrPut(key(width, height, fps)) {
            val s = if (adaptive) now.copy(width = 0, height = 0, fps = 30f) else now.copy(width = width, height = height, fps = fps)
            brain.decide(null, s, rules).plan.aidx
        }
    }

    /**
     * Once a second while a picture is shown. [actual] is what really runs, whatever was planned.
     * [fps] is what the file says, [realFps] what was measured. [steady] is false when speed-ups, subtitles recognition and the like would falsify a measurement.
     */
    @Synchronized fun step(nowMs: Long, actual: Plan, width: Int, height: Int, fps: Float, steady: Boolean, amps: Float?, shown: Long, dropped: Long, realFps: Float = fps): Step {
        val s = now.copy(width = width, height = height, fps = realFps)
        val k = key(width, height, fps)
        val conditions = if (steady) listOf(actual, k, s.heat, Math.round(s.brightness * 20), s.charging) else null
        sampler.add(nowMs, conditions, amps.takeIf { !s.charging }, shown, dropped)?.let { brain.learn(actual, s, it.amps, it.dropShare) }

        val since = nowMs - (movedAt ?: nowMs.also { movedAt = it })
        val covered = actual.aidx || k in aidx
        val free = order == DecoderOrder.AUTOMATIC && !chipOnly && covered
        val mayMove = free && (urgent || since >= MOVE_MS || (actual.aidx && s.heat >= 3 && since >= HOT_MOVE_MS))
        urgent = false
        val d = brain.decide(actual, s, rules.copy(aidxPossible = covered && !chipOnly, chipPossible = free, decoderFixed = !mayMove))
        val move = mayMove && d.plan.aidx != actual.aidx
        if (move) { aidx[k] = d.plan.aidx; movedAt = nowMs }
        val text = "Brain: ${d.plan.label}, ${d.reason}"
        // A new sentence only for a new plan; the numbers in it change all the time.
        val fresh = d.plan.label != lastText
        lastText = d.plan.label
        return Step(if (d.plan.aidx) d.plan.stage else null, move, text.takeIf { fresh }, d.reason)
    }

    private fun key(w: Int, h: Int, fps: Float) = if (adaptive) Video(0, 0, 0) else Video(w, h, Math.round(1000f / Processors.frameMs(fps)))

    companion object {
        const val MOVE_MS = 300_000L
        const val HOT_MOVE_MS = 30_000L
        fun plan(aidx: Boolean, stage: EnhanceStage, task: NpuTask = NpuTask.SHARPEN) = when {
            !aidx -> Plan.CHIP
            stage == EnhanceStage.NPU -> if (task == NpuTask.DETAIL) Plan.CPU_DETAIL else Plan.CPU_NPU
            stage == EnhanceStage.GPU -> Plan.CPU_GPU
            else -> Plan.CPU_ONLY
        }
    }
}
