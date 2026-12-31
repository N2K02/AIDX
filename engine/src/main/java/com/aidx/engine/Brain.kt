package com.aidx.engine

import kotlin.math.sqrt

/** Every way AIDX can divide the work of one video. */
enum class Plan(val label: String, val aidx: Boolean, val stage: EnhanceStage, internal val quality: Float) {
    CPU_NPU("CPU decodes, NPU sharpens", true, EnhanceStage.NPU, 1.0f),
    CPU_DETAIL("CPU decodes, NPU adds detail", true, EnhanceStage.NPU, 1.3f),
    CPU_GPU("CPU decodes, GPU sharpens", true, EnhanceStage.GPU, 1.0f),
    CPU_ONLY("CPU decodes, no sharpening", true, EnhanceStage.NONE, 0.55f),
    CHIP("Video chip decodes", false, EnhanceStage.NONE, 0.35f),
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
    private val n = start.size
    private val w = start.copyOf()
    private val p = FloatArray(n * n) { if (it % (n + 1) == 0) spread else 0f }
    var samples = 0; private set

    fun predict(x: FloatArray): Float { var s = 0f; for (i in 0 until n) s += w[i] * x[i]; return s }

    /** One standard deviation of doubt about [predict]. */
    fun doubt(x: FloatArray): Float { val px = times(x); var s = 0f; for (i in 0 until n) s += x[i] * px[i]; return sqrt(s.coerceAtLeast(0f)) }

    fun learn(x: FloatArray, y: Float) {
        if (!y.isFinite() || x.any { !it.isFinite() }) return
        val px = times(x)
        var s = noise
        for (i in 0 until n) s += x[i] * px[i]
        val error = y - predict(x)
        for (i in 0 until n) w[i] += px[i] / s * error
        for (i in 0 until n) for (j in 0 until n) p[i * n + j] -= px[i] * px[j] / s
        for (i in 0 until n) p[i * n + i] = (p[i * n + i] + drift).coerceIn(1e-6f, 10f)
        samples++
    }

    private fun times(x: FloatArray) = FloatArray(n) { i -> var s = 0f; for (j in 0 until n) s += p[i * n + j] * x[j]; s }

    fun save(): String = (listOf(samples.toString()) + w.map { it.toString() } + p.map { it.toString() }).joinToString(",")

    /** False, and unchanged, when [text] does not fit. */
    fun load(text: String): Boolean {
        val f = text.split(',')
        val v = f.drop(1).map { it.toFloatOrNull() ?: return false }
        val count = f[0].toIntOrNull() ?: return false
        if (v.size != n + n * n || v.any { !it.isFinite() } || (0 until n).any { v[n + it * n + it] < 0 }) return false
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
    )
    data class Decision(val plan: Plan, val reason: String, val changed: Boolean)

    private val power = Plan.entries.associateWith { Learner(firstGuess(it), 0.04f, 0.02f) }
    private val late = Plan.entries.associateWith { Learner(if (it.aidx) floatArrayOf(-0.02f, 0.01f, 0.02f, 0f, 0.02f) else FloatArray(5), 0.01f, 0.01f) }

    /** Amperes for: always, per load, per heat, per brightness, load and heat together. */
    private fun firstGuess(p: Plan): FloatArray {
        val perLoad = when (p) { Plan.CPU_NPU -> 0.47f; Plan.CPU_DETAIL -> 0.53f; Plan.CPU_GPU -> 0.455f; Plan.CPU_ONLY -> 0.42f; Plan.CHIP -> 0.045f }
        val always = when (p) { Plan.CPU_NPU -> 0.22f; Plan.CPU_DETAIL -> 0.23f; Plan.CPU_GPU -> 0.205f; Plan.CPU_ONLY -> 0.18f; Plan.CHIP -> 0.20f }
        return floatArrayOf(always, perLoad, 0.04f, 0.35f, if (p.aidx) 0.05f else 0f)
    }

    private fun features(s: Situation): FloatArray { val h = s.heat.coerceIn(0, 6) / 3f; return floatArrayOf(1f, s.load, h, s.brightness.coerceIn(0f, 1f), s.load * h) }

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
            (if (p.aidx) rules.aidxPossible else rules.chipPossible && !(rules.needsColour && rules.aidxPossible)) &&
                (p.stage != EnhanceStage.NPU || rules.npuPossible && (p == Plan.CPU_DETAIL) == rules.detail) && (p.stage == EnhanceStage.NONE || rules.sharpen) &&
                (!rules.decoderFixed || current == null || p.aidx == current.aidx)
        }
        if (open.isEmpty()) return Decision(current ?: Plan.CHIP, "only one way is possible", false)
        val cost = open.associateWith { cost(it, s, rules) }
        val best = cost.minBy { it.value }.key
        val now = current?.takeIf { it in cost }
        val margin = if (now != null && now.aidx != best.aidx) DECODER_MARGIN else STAGE_MARGIN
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
        val curiosity = CURIOSITY * w.doubt(x)
        val quality = if (p == Plan.CPU_ONLY && !rules.sharpen) Plan.CPU_GPU.quality else p.quality
        return weight * (w.predict(x).coerceAtLeast(0.02f) - curiosity) - rules.goal.quality * quality + drops * 8f
    }

    private fun reason(p: Plan, s: Situation, rules: Rules): String {
        val ma = "about %.0f mA".format(java.util.Locale.ROOT, amps(p, s) * 1000) + if (samples(p) == 0) " expected" else " measured"
        val why = when {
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
        val rows = text.split('\n')
        if (rows.first() != VERSION) return
        rows.drop(1).forEach { r ->
            val f = r.split(';')
            val p = Plan.entries.firstOrNull { it.name == f[0] } ?: return@forEach
            if (f.size == 3) { power.getValue(p).load(f[1]); late.getValue(p).load(f[2]) }
        }
    }

    companion object {
        private const val VERSION = "aidx-brain-1"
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
    private var sum = 0f
    private var count = 0
    private var shown0 = 0L
    private var dropped0 = 0L

    /** [key] describes everything that must stay the same; any change starts over. Null means "not measurable now". */
    fun add(nowMs: Long, key: Any?, amps: Float?, shown: Long, dropped: Long): Sample? {
        if (key == null || key != this.key || shown < shown0 || dropped < dropped0) { this.key = key; begin(nowMs, shown, dropped); return null }
        val age = nowMs - startMs
        if (age < settleMs) { shown0 = shown; dropped0 = dropped; return null }
        if (amps != null && amps > 0f) { sum += amps; count++ }
        if (age < settleMs + lengthMs) return null
        val s = shown - shown0
        val d = dropped - dropped0
        val r = Sample(if (count >= 5) sum / count else null, if (s + d > 0) d.toFloat() / (s + d) else 0f)
        begin(nowMs - settleMs, shown, dropped) // conditions are already steady
        return r
    }
    private fun begin(nowMs: Long, shown: Long, dropped: Long) { startMs = nowMs; sum = 0f; count = 0; shown0 = shown; dropped0 = dropped }
}
