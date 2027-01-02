package com.aidx.engine

/** Android BatteryManager reports microamperes; normalize sign while unplugged. */
object BatteryReading {
    fun amps(raw: Int): Float? {
        if (raw == 0 || raw == Int.MIN_VALUE) return null
        val v = kotlin.math.abs(raw.toFloat())
        return (v / 1_000_000f).takeIf { it in 0.02f..6f }
    }
}

/**
 * Lets the [Brain] steer real playback: answers which decoder takes a video, feeds measurements back and
 * says when to move. Sharpening may move at any time. The decoder moves rarely, because that is visible.
 */
class Pilot(private val brain: Brain, private val sampler: PowerSampler = PowerSampler(), private val mix: Mix = Mix(), private val costs: CostBook = CostBook(), private val threads: Int = 7) {
    private data class Video(val width: Int, val height: Int, val fps: Int)
    data class Step(val stage: EnhanceStage?, val moveDecoder: Boolean, val text: String?, val why: String, val chipWork: ChipWork? = null, val sample: PowerSampler.Sample? = null)

    private val aidx = HashMap<Video, Boolean>()
    private var order = DecoderOrder.AUTOMATIC
    private var rules = Brain.Rules()
    private var now = Situation(0, 0, 0f, 0, 0.5f, 1f, false)
    private var adaptive = false
    private var chipOnly = false
    private var movedAt: Long? = null
    private var urgent = false
    private var lastText = ""
    private var chipRequested: ChipWork? = null
    private var chipChangedAt = Long.MIN_VALUE
    private var laggedAt: Long? = null

    /** [adaptive] streams offer one picture in many sizes, so all sizes must go to the same decoder. */
    @Synchronized fun newVideo(order: DecoderOrder = DecoderOrder.MIX, adaptive: Boolean) {
        this.order = order; this.adaptive = adaptive
        mix.newVideo(); asked.clear(); noChip.clear(); aidx.clear(); chipOnly = false; movedAt = null; urgent = false; lastText = ""; chipRequested = null; chipChangedAt = Long.MIN_VALUE; laggedAt = null
    }

    /** The latest state of the phone and the user's limits. Size and speed of the picture are ignored here. */
    @Synchronized fun phone(s: Situation, r: Brain.Rules) { now = s; rules = r }

    /** Cores that automatic subtitles need while a video plays. */
    @Volatile var reserved = 0

    /** For the rest of this video, for example because AIDX was too slow. */
    @Synchronized fun useChip() { chipOnly = true }

    /** The user changed something that depends on the decoder; do not wait for the next regular moment. */
    @Synchronized fun hurry() { urgent = true }

    private val asked = HashMap<Video, Tuning.Ask>()
    private val noChip = HashSet<Video>()

    /** Like the other [accepts], with everything the renderer knows. Without a chip for it, AIDX keeps the video. */
    @Synchronized fun accepts(a: Tuning.Ask): Boolean {
        if (order == DecoderOrder.AIDX_FIRST || order == DecoderOrder.ANDROID_FIRST) return accepts(a.width, a.height, a.fps)
        val k = key(a.width, a.height, a.fps)
        if (k in noChip || !a.chip) { noChip += k; return true }
        asked[k] = a
        if (order == DecoderOrder.AUTOMATIC || chipOnly) return accepts(a.width, a.height, a.fps)
        // All sizes of an adaptive stream stay together: AIDX starts, and the chip takes over if it lags.
        return aidx.getOrPut(k) {
            val frameMs = Processors.frameMs(a.fps)
            val bytes = if (a.bitrate > 0) a.bitrate / 8000f * frameMs else a.width * a.height * 0.0125f
            adaptive || mix.aidxCan(a.codec, a.width, a.height, a.fps, a.bitrate, costs.expect(a.codec, a.width, a.height, bytes), (if (a.codec == AidxNative.CODEC_AV1) threads + 1 else threads) - reserved)
        }
    }

    private fun feasible(a: Tuning.Ask): Boolean {
        val frameMs = Processors.frameMs(a.fps)
        val bytes = if (a.bitrate > 0) a.bitrate / 8000f * frameMs else a.width * a.height * 0.0125f
        return mix.aidxCan(a.codec, a.width, a.height, a.fps, a.bitrate, costs.expect(a.codec, a.width, a.height, bytes), (if (a.codec == AidxNative.CODEC_AV1) threads + 1 else threads) - reserved)
    }

    /** AIDX lags in this video. True when the chip can and should take over now; remembered for the next video of this kind. */
    @Synchronized fun lags(width: Int, height: Int, fps: Float, nowMs: Long = 0): Boolean {
        val k = key(width, height, fps)
        val a = asked[k] ?: return false
        if (order !in setOf(DecoderOrder.MIX, DecoderOrder.AUTOMATIC) || chipOnly || k in noChip || aidx[k] == false) return false
        laggedAt = nowMs; movedAt = nowMs
        // Heat passes, so it is no reason to avoid AIDX next time.
        if (now.heat < 3 && !adaptive) mix.learn(a.codec, a.width, a.height, a.fps, false)
        aidx[k] = false
        return true
    }
    /**
     * The other way round: the video chip fails or shows pictures late. True when AIDX's own decoder should take over.
     * [broken]: the chip gave up, so even a video that is heavy for the processor is better than none.
     */
    @Synchronized fun chipFails(width: Int, height: Int, fps: Float, broken: Boolean): Boolean {
        val k = key(width, height, fps)
        val a = asked[k] ?: asked.values.lastOrNull()?.takeIf { broken } ?: return false // never asked: AIDX cannot decode it
        if (k in noChip || aidx[k] == true) return false
        val bytes = if (a.bitrate > 0) a.bitrate / 8000f * Processors.frameMs(a.fps) else a.width * a.height * 0.0125f
        if (!broken && !mix.aidxCan(a.codec, a.width, a.height, a.fps, a.bitrate, costs.expect(a.codec, a.width, a.height, bytes), threads - reserved)) return false
        chipOnly = false
        noChip += asked.filterValues { it === a }.keys + k
        aidx[k] = true
        return true
    }
    /** The chip has this video because of the mix, not because AIDX cannot decode it. */
    @Synchronized fun gaveToChip(width: Int, height: Int, fps: Float) = order == DecoderOrder.MIX && aidx[key(width, height, fps)] == false
    @Synchronized fun runsWell(width: Int, height: Int, fps: Float) {
        val a = asked[key(width, height, fps)] ?: return
        if (order in setOf(DecoderOrder.MIX, DecoderOrder.AUTOMATIC) && !adaptive) mix.learn(a.codec, a.width, a.height, a.fps, true)
    }

    /** Called for every track of a video AIDX could decode. The answer stays the same until [step] says otherwise. */
    @Synchronized fun accepts(width: Int, height: Int, fps: Float): Boolean = when {
        chipOnly || order == DecoderOrder.ANDROID_FIRST -> false
        order == DecoderOrder.AIDX_FIRST || order == DecoderOrder.MIX -> true
        else -> aidx.getOrPut(key(width, height, fps)) {
            val s = if (adaptive) now.copy(width = 0, height = 0, fps = 30f) else now.copy(width = width, height = height, fps = fps)
            brain.decide(null, s, rules.copy(cpuFeasible = asked[key(width,height,fps)]?.let(::feasible) ?: true)).plan.aidx
        }
    }

    /**
     * Once a second while a picture is shown. [actual] is what really runs, whatever was planned.
     * [fps] is what the file says, [realFps] what was measured. [steady] is false when speed-ups, subtitles recognition and the like would falsify a measurement.
     */
    @Synchronized fun step(nowMs: Long, actual: Plan, width: Int, height: Int, fps: Float, steady: Boolean, amps: Float?, shown: Long, dropped: Long, realFps: Float = fps, samplingContext: Any? = null, chargeUah: Int? = null): Step {
        val s = now.copy(width = width, height = height, fps = realFps)
        val k = key(width, height, fps)
        val conditions = if (steady) listOf(actual, k, s.heat, Math.round(s.brightness * 20), s.charging, samplingContext) else null
        val sample = sampler.add(nowMs, conditions, amps.takeIf { !s.charging }, shown, dropped, chargeUah.takeIf { !s.charging })
        sample?.let { brain.learn(actual, s, it.amps, it.dropShare) }

        val since = nowMs - (movedAt ?: nowMs.also { movedAt = it })
        val covered = actual.aidx || k in aidx
        val free = order == DecoderOrder.AUTOMATIC && !chipOnly && covered && k !in noChip
        val mayMove = free && (urgent || since >= MOVE_MS || (actual.aidx && (s.heat >= 3 || rules.protectBattery || rules.goal == Goal.BATTERY) && since >= HOT_MOVE_MS) ||
            (rules.qualityFirst && !actual.aidx && since >= QUALITY_RECOVERY_MS))
        urgent = false
        val cpuFeasible = (asked[k]?.let(::feasible) ?: true) && (laggedAt?.let { nowMs-it >= MOVE_MS } ?: true)
        val d = brain.decide(actual, s, rules.copy(aidxPossible = actual.aidx || covered && !chipOnly, chipPossible = !actual.aidx || free,
            decoderFixed = !mayMove, cpuFeasible = cpuFeasible))
        val move = mayMove && d.plan.aidx != actual.aidx
        if (move) { aidx[k] = d.plan.aidx; movedAt = nowMs }
        val wanted = d.plan.chipWork
        if (wanted == null) chipRequested = null
        else if (chipRequested == null || wanted.ordinal > chipRequested!!.ordinal ||
            wanted != chipRequested && nowMs - chipChangedAt >= CHIP_UPGRADE_MS) {
            chipRequested = wanted; chipChangedAt = nowMs
        }
        val text = "Brain: ${d.plan.label}, ${d.reason}"
        // A new sentence only for a new plan; the numbers in it change all the time.
        val fresh = d.plan.label != lastText
        lastText = d.plan.label
        return Step(if (d.plan.aidx) d.plan.stage else null, move, text.takeIf { fresh }, d.reason, chipRequested, sample)
    }

    private fun key(w: Int, h: Int, fps: Float) = if (adaptive) Video(0, 0, 0) else Video(w, h, Math.round(1000f / Processors.frameMs(fps)))

    companion object {
        const val MOVE_MS = 300_000L
        const val HOT_MOVE_MS = 30_000L
        const val QUALITY_RECOVERY_MS = 90_000L
        const val CHIP_UPGRADE_MS = 30_000L
        fun plan(aidx: Boolean, stage: EnhanceStage, task: NpuTask = NpuTask.SHARPEN, chip: ChipWork? = null) = when {
            !aidx -> when (chip) { ChipWork.FULL -> Plan.CHIP_FULL; ChipWork.LIGHT -> Plan.CHIP_LIGHT; else -> Plan.CHIP }
            stage == EnhanceStage.NPU -> if (task == NpuTask.DETAIL) Plan.CPU_DETAIL else Plan.CPU_NPU
            stage == EnhanceStage.GPU -> Plan.CPU_GPU
            else -> Plan.CPU_ONLY
        }
    }
}
