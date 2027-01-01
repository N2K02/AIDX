package com.aidx.engine

import kotlin.math.sqrt

/** Every way AIDX can divide the work of one video. */
enum class Plan(val label: String, val aidx: Boolean, val stage: EnhanceStage, internal val quality: Float, val chipWork: ChipWork? = null) {
    CPU_NPU("CPU decodes, NPU sharpens", true, EnhanceStage.NPU, 1.0f),
    CPU_DETAIL("CPU decodes, NPU adds detail", true, EnhanceStage.NPU, 1.3f),
    CPU_GPU("CPU decodes, GPU sharpens", true, EnhanceStage.GPU, 1.0f),
    CPU_ONLY("CPU decodes, no sharpening", true, EnhanceStage.NONE, 0.55f),
    CHIP("Chip direct", false, EnhanceStage.NONE, 0.35f, ChipWork.DIRECT),
    CHIP_LIGHT("Chip + light GPU", false, EnhanceStage.NONE, 0.65f, ChipWork.LIGHT),
    CHIP_FULL("Chip + full GPU", false, EnhanceStage.NONE, 0.85f, ChipWork.FULL),
}

enum class Goal(val label: String, internal val why: String, internal val power: Float, internal val quality: Float) {
    BATTERY("Longest battery", "uses the least battery", 6f, 0.25f), BALANCED("Balanced", "best balance of picture and battery", 1.2f, 1f), QUALITY("Best picture", "best picture", 0.4f, 1.4f),
}

/** What the phone is dealing with. [heat] is Android's level 0 to 6, [brightness] and [battery] are 0 to 1. */
data class Situation(val width: Int, val height: Int, val fps: Float, val heat: Int, val brightness: Float, val battery: Float, val charging: Boolean) {
    /** 1.0 is 1080p at 30 pictures a second. */
    val load: Float get() {
        val size = if (width > 0 && height > 0) width.toFloat() * height else 1920f * 1080
        return (size * (1000f / Processors.frameMs(fps)) / 62_208_000f).coerceIn(0.01f, 9f)
    }
}

/**
 * Online linear regression (a Kalman filter over the weights). Keeps a weight vector and an uncertainty
 * matrix and corrects both after every measurement, so it follows a phone whose behaviour drifts.
 */
class Learner(start: FloatArray, spread: Float, private val noise: Float, private val drift: Float = 1e-5f) {
    private val n = start.size.also { require(it in 1..LearnerMath.MAX && LearnerMath.valid(start,it)) }
    private val w = start.copyOf()
    private val p = FloatArray(n * n) { if (it % (n + 1) == 0) spread else 0f }
    var samples = 0; private set

    fun predict(x: FloatArray): Float {
        if (!LearnerMath.valid(x,n)) return w.first()
        var s=0.0
        for(i in 0 until n) s+=w[i].toDouble()*x[i]
        return s.coerceIn(-1_000_000.0,1_000_000.0).toFloat()
    }

    /** One standard deviation of doubt about [predict]. */
    fun doubt(x: FloatArray): Float {
        if (!LearnerMath.valid(x,n)) return 0f
        var s=0.0
        for(i in 0 until n) for(j in 0 until n) s+=x[i].toDouble()*p[i*n+j]*x[j]
        return sqrt(s.coerceAtLeast(0.0)).toFloat()
    }

    fun learn(x: FloatArray, y: Float) {
        val next = LearnerMath.update(w,p,x,y,noise,drift) ?: return
        next.copyInto(w,0,0,n); next.copyInto(p,0,n,next.size)
        if (samples < Int.MAX_VALUE) samples++
    }

    fun save(): String = (listOf(samples.toString()) + w.map { it.toString() } + p.map { it.toString() }).joinToString(",")

    /** False, and unchanged, when [text] does not fit. */
    fun load(text: String): Boolean {
        if (text.length > 4096) return false
        val f = text.split(',')
        val v = f.drop(1).map { it.toFloatOrNull() ?: return false }
        val count = f[0].toIntOrNull() ?: return false
        if (count < 0 || v.size != n + n*n ||
            !LearnerMath.valid(v.take(n).toFloatArray(),n) ||
            !LearnerMath.covariance(v.drop(n).toFloatArray(),n,psd=true)) return false
        for (i in 0 until n) w[i] = v[i]
        for (i in p.indices) p[i] = v[n + i]
        samples = count
        return true
    }
}

/**
 * Learns on this phone what each [Plan] really costs and picks the best one for the moment.
 *
 * Starting values are rough estimates. Every measured stretch of playback replaces them bit by bit, so
 * two phones, or the same phone in summer and winter, end up with different choices. Nothing leaves the phone.
 */
class Brain {
    // Check actual native math parity once before the player's adaptive engine uses it.
    init { LearnerNative.ensureReady() }
    data class Rules(
        val goal: Goal = Goal.BALANCED,
        val aidxPossible: Boolean = true,
        val chipPossible: Boolean = true,
        val npuPossible: Boolean = true,
        /** The picture is enlarged on the screen and the NPU can predict the missing detail. */
        val detail: Boolean = false,
        val sharpen: Boolean = true,
        /** Colour tools only exist while AIDX decodes. */
        val needsColour: Boolean = false,
        /** Changing the decoder interrupts the picture briefly, so it is not always allowed. */
        val decoderFixed: Boolean = false,
        val chipEffectsPossible: Boolean = false,
        val maxChipWork: ChipWork = ChipWork.FULL,
        val qualityFirst: Boolean = false,
        val cpuFeasible: Boolean = true,
        val protectBattery: Boolean = false,
    )
    data class Decision(val plan: Plan, val reason: String, val changed: Boolean)

    private val power = Plan.entries.associateWith { Learner(firstGuess(it), 0.04f, 0.02f) }
    private val late = Plan.entries.associateWith { Learner(if (it.aidx) floatArrayOf(-0.02f, 0.01f, 0.02f, 0f, 0.02f) else FloatArray(5), 0.01f, 0.01f) }

    /** Amperes for: always, per load, per heat, per brightness, load and heat together. */
    private fun firstGuess(p: Plan): FloatArray {
        val perLoad = when (p) { Plan.CPU_NPU -> 0.47f; Plan.CPU_DETAIL -> 0.53f; Plan.CPU_GPU -> 0.455f; Plan.CPU_ONLY -> 0.42f; Plan.CHIP -> 0.045f; Plan.CHIP_LIGHT -> 0.10f; Plan.CHIP_FULL -> 0.20f }
        val always = when (p) { Plan.CPU_NPU -> 0.22f; Plan.CPU_DETAIL -> 0.23f; Plan.CPU_GPU -> 0.205f; Plan.CPU_ONLY -> 0.18f; Plan.CHIP -> 0.20f; Plan.CHIP_LIGHT -> 0.21f; Plan.CHIP_FULL -> 0.23f }
        return floatArrayOf(always, perLoad, 0.04f, 0.35f, if (p.aidx) 0.05f else 0f)
    }

    private fun features(s: Situation): FloatArray { val h = s.heat.coerceIn(0, 6) / 3f; return floatArrayOf(1f, s.load, h, s.brightness.takeIf(Float::isFinite)?.coerceIn(0f,1f) ?: 0.5f, s.load * h) }

    @Synchronized fun amps(plan: Plan, s: Situation): Float = power.getValue(plan).predict(features(s)).coerceAtLeast(0.02f)
    @Synchronized fun samples(plan: Plan): Int = power.getValue(plan).samples

    /** One steady stretch of playback. [amps] is null while charging, when the drain says nothing. */
    @Synchronized fun learn(plan: Plan, s: Situation, amps: Float?, dropShare: Float) {
        val x = features(s)
        if (amps != null && amps in 0.02f..6f) power.getValue(plan).learn(x, amps)
        late.getValue(plan).learn(x, dropShare.coerceIn(0f, 1f))
    }

    @Synchronized fun decide(current: Plan?, s: Situation, rules: Rules): Decision {
        val open = Plan.entries.filter { p ->
            (if (p.aidx) rules.aidxPossible else rules.chipPossible &&
                (p.chipWork == ChipWork.DIRECT || rules.chipEffectsPossible && p.chipWork != null &&
                    p.chipWork.ordinal >= rules.maxChipWork.ordinal && s.heat < 4 &&
                    (s.heat < 3 || p.chipWork != ChipWork.FULL)) &&
                !(rules.needsColour && rules.aidxPossible && !rules.qualityFirst && !rules.protectBattery && !rules.chipEffectsPossible)) &&
                (p.stage != EnhanceStage.NPU || rules.npuPossible && (p == Plan.CPU_DETAIL) == rules.detail) && (p.stage == EnhanceStage.NONE || rules.sharpen && !rules.protectBattery && (!rules.qualityFirst || s.heat < 3)) &&
                (!rules.decoderFixed || current == null || p.aidx == current.aidx)
        }
        if (open.isEmpty()) return Decision(current ?: Plan.CHIP, "only one way is possible", false)
        val eligible = if (rules.qualityFirst) open.filter { p ->
            (!p.aidx || rules.cpuFeasible && s.heat < 3) &&
                (p.stage != EnhanceStage.NPU || s.heat < 2) &&
                late.getValue(p).predict(features(s)) < 0.05f
        }.ifEmpty { open.filter { !it.aidx }.ifEmpty { open } } else open
        // Above the threshold quality outranks power; use measured cost to break ties only.
        fun rank(p: Plan) = when (p) {
            Plan.CPU_NPU, Plan.CPU_DETAIL, Plan.CPU_GPU -> 4
            Plan.CHIP_FULL -> 3
            Plan.CHIP_LIGHT -> 2
            Plan.CPU_ONLY, Plan.CHIP -> 1
        }
        val candidates = if (rules.qualityFirst) eligible.filter { rank(it) == eligible.maxOf(::rank) } else eligible
        val cost = candidates.associateWith { cost(it, s, rules) }
        val best = cost.minBy { it.value }.key
        val now = current?.takeIf { it in cost }
        val margin = if (now != null && now.aidx != best.aidx) DECODER_MARGIN else if (now != null && !now.aidx) CHIP_MARGIN else STAGE_MARGIN
        val pick = if (now != null && cost.getValue(best) > cost.getValue(now) - margin) now else best
        return Decision(pick, reason(pick, s, rules), pick != current)
    }

    private fun cost(p: Plan, s: Situation, rules: Rules): Float {
        val x = features(s)
        val w = power.getValue(p)
        // A nearly empty battery and a hot phone make every ampere count more; a charger makes it count less.
        val weight = rules.goal.power * (if (s.charging) 0.3f else if (s.battery < 0.2f) 2.5f else if (s.battery < 0.4f) 1.5f else 1f) * (if (s.heat >= 3) 5f else if (s.heat == 2) 1.6f else 1f)
        val drops = late.getValue(p).predict(x).coerceIn(0f, 1f)
        // Curiosity: a plan that was never measured gets a small bonus until its real cost is known.
        val curiosity = if (rules.goal == Goal.BATTERY || s.heat >= 3) 0f else CURIOSITY * w.doubt(x)
        val quality = if (p == Plan.CPU_ONLY && !rules.sharpen) Plan.CPU_GPU.quality else p.quality
        return weight * (w.predict(x).coerceAtLeast(0.02f) - curiosity) - rules.goal.quality * quality + drops * 8f
    }

    private fun reason(p: Plan, s: Situation, rules: Rules): String {
        val ma = "device drain about %.0f mA".format(java.util.Locale.ROOT, amps(p, s) * 1000) + if (samples(p) == 0) " expected" else " learned estimate"
        val why = when {
            rules.qualityFirst && s.heat < 3 -> "quality first"
            rules.needsColour && p.aidx -> "your colour settings need AIDX"
            s.heat >= 2 -> "the phone is warm"
            s.charging -> "the phone is charging"
            s.battery < 0.2f -> "the battery is low"
            !p.aidx && s.load > 1.5f -> "this video is heavy"
            else -> rules.goal.why
        }
        return "$why, $ma"
    }

    @Synchronized fun save(): String = "$VERSION\n" + Plan.entries.joinToString("\n") { "${it.name};${power.getValue(it).save()};${late.getValue(it).save()}" }

    /** Ignores anything that does not fit, so a damaged file only means starting to learn again. */
    @Synchronized fun load(text: String) {
        if (text.length > 65536) return
        val rows = text.split('\n')
        if (rows.first() != VERSION) return
        rows.drop(1).forEach { r ->
            val f = r.split(';')
            val p = Plan.entries.firstOrNull { it.name == f[0] } ?: return@forEach
            if (f.size == 3) { power.getValue(p).load(f[1]); late.getValue(p).load(f[2]) }
        }
    }

    companion object {
        private const val VERSION = "aidx-brain-2"
        const val CHIP_MARGIN = 0.08f
        const val STAGE_MARGIN = 0.03f
        const val DECODER_MARGIN = 0.15f
        const val CURIOSITY = 0.25f
    }
}

/** Turns once-a-second battery readings into one trustworthy measurement of a steady stretch. */
class PowerSampler(private val settleMs: Long = 6_000, private val lengthMs: Long = 20_000) {
    data class Sample(val amps: Float?, val dropShare: Float)
    private var key: Any? = null
    private var startMs = 0L
    private val currents = ArrayList<Float>()
    private var charge0: Int? = null
    private var chargeAt = 0L
    private var shown0 = 0L
    private var dropped0 = 0L
    private var lastShown = 0L
    private var lastDropped = 0L
    private var lastMs = Long.MIN_VALUE

    /** [key] describes everything that must stay the same; any change starts over. Null means "not measurable now". */
    fun add(nowMs: Long, key: Any?, amps: Float?, shown: Long, dropped: Long, chargeUah: Int? = null): Sample? {
        val discontinuity = lastMs != Long.MIN_VALUE && (nowMs <= lastMs || nowMs-lastMs > 5000 ||
            shown < lastShown || dropped < lastDropped)
        lastShown=shown; lastDropped=dropped; lastMs=nowMs
        if (key == null || key != this.key || discontinuity || shown < 0L || dropped < 0L ||
            shown < shown0 || dropped < dropped0) { this.key = key; begin(nowMs, shown, dropped); return null }
        val age = nowMs - startMs
        if (age < settleMs) { shown0 = shown; dropped0 = dropped; return null }
        if (charge0 == null && chargeUah != null && chargeUah > 0) { charge0 = chargeUah; chargeAt = nowMs }
        if (amps != null && amps.isFinite() && amps in 0.02f..6f && currents.size < 120) currents += amps
        if (age < settleMs + lengthMs) return null
        val s = shown - shown0
        val d = dropped - dropped0
        // Do not teach a quiet/stalled/paused session as a successful low-power plan.
        val frames=s.toDouble()+d.toDouble()
        val r = if (s > 0L && frames > 0.0) Sample(DrainEvidence.estimate(currents, charge0, chargeUah, nowMs - chargeAt), (d/frames).toFloat()) else null
        begin(nowMs - settleMs, shown, dropped) // conditions are already steady
        return r
    }
    private fun begin(nowMs: Long, shown: Long, dropped: Long) { startMs = nowMs; currents.clear(); charge0 = null; chargeAt = 0L; shown0 = shown; dropped0 = dropped }
}

/** Whole-phone current is a noisy proxy, not attributed app energy. */
internal object DrainEvidence {
    fun estimate(values: List<Float>, initialUah: Int?, finalUah: Int?, durationMs: Long): Float? {
        val sorted = values.filter { it.isFinite() && it in 0.02f..6f }.sorted()
        if (sorted.size < 5) return null
        val median = sorted[sorted.size/2]
        val deviations = sorted.map { kotlin.math.abs(it - median) }.sorted()
        if (deviations[deviations.size/2] > maxOf(0.06f, median * 0.15f)) return null
        val trim = sorted.size / 5
        val central = sorted.subList(trim, sorted.size-trim)
        if (central.last() - central.first() > maxOf(0.12f, median * 0.30f)) return null
        val estimate = central.average().toFloat()
        if (initialUah != null && finalUah != null && initialUah > 0 && finalUah > 0 && durationMs >= 10_000) {
            val delta = initialUah.toLong() - finalUah
            if (delta < -500) return null
            if (delta >= 500) {
                val measured = delta * 3.6f / durationMs
                if (kotlin.math.abs(measured - estimate) > maxOf(0.15f, estimate * 0.35f)) return null
            }
        }
        return estimate
    }
}
