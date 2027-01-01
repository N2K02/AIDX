package com.aidx.app

import com.aidx.engine.SpokenLine

/** Keeps a film within the battery: predicts the outcome and picks how much work to give up. */
internal class BatteryPlanner {
    enum class Step(val label: String) {
        FULL("Full quality"), LEAN("Extras paused"), SAVER("Video chip in charge")
    }

    var step = Step.FULL; private set
    var hoursLeft: Float? = null; private set
    private var average = 0f
    private var samples = 0
    private var lastChangeMs = Long.MIN_VALUE

    fun reset() { step = Step.FULL; hoursLeft = null; average = 0f; samples = 0; lastChangeMs = Long.MIN_VALUE }

    /**
     * [chargeUah] left in the battery, [drainUa] now flowing out (positive), [remainingMs] of film to go in real time.
     * Returns true when [step] changed.
     */
    fun update(nowMs: Long, charging: Boolean, chargeUah: Int, drainUa: Int, remainingMs: Long): Boolean {
        if (charging) { average = 0f; samples = 0; hoursLeft = null; return change(Step.FULL, nowMs, urgent = true) }
        if (chargeUah <= 0 || drainUa <= 0) {
            // Stale current cannot justify an optimistic remaining runtime estimate.
            average=0f;samples=0;hoursLeft=null;return false
        }
        average = if (average == 0f) drainUa.toFloat() else average * 0.9f + drainUa * 0.1f
        samples=(samples+1).coerceAtMost(ENOUGH)
        if (samples < ENOUGH) return false // starting a video costs more than playing it
        val hours = chargeUah * USABLE / average
        hoursLeft = hours
        val need = remainingMs / 3_600_000f
        if (need < 0.05f) return false
        val margin = hours / need
        return when {
            margin < 0.8f -> change(Step.SAVER, nowMs)
            margin < 1.05f -> change(if (step == Step.FULL) Step.LEAN else Step.SAVER, nowMs)
            // The video chip keeps the film, but its pictures get their colours, clean-up and upscaling back.
            margin > 1.4f && step != Step.FULL -> change(if (step == Step.SAVER) Step.LEAN else Step.FULL, nowMs)
            else -> false
        }
    }

    private fun change(next: Step, nowMs: Long, urgent: Boolean = false): Boolean {
        if (next == step || (!urgent && lastChangeMs != Long.MIN_VALUE && nowMs - lastChangeMs < SETTLE_MS)) return false
        step = next
        lastChangeMs = nowMs
        return true
    }

    companion object { const val USABLE = 0.93f; const val SETTLE_MS = 90_000L; const val ENOUGH = 6 }
}

/** Speeds for reaching the end at a chosen time. Dialogue stays natural as long as that is possible. */
internal object FinishPlanner {
    data class Plan(val dialogue: Float, val gaps: Float, val reachable: Boolean)
    private const val MAX_GAP = 3f
    private const val MAX_DIALOGUE = 2f

    /** [dialogueShare] is the part of the remaining film in which someone speaks, or null when unknown. */
    fun plan(remainingMs: Long, availableMs: Long, dialogueShare: Float?): Plan {
        if (remainingMs <= 0) return Plan(1f, 1f, true)
        if (availableMs <= 0) return Plan(MAX_DIALOGUE, MAX_GAP, false)
        if (availableMs >= remainingMs) return Plan(1f, 1f, true)
        if (dialogueShare == null || !dialogueShare.isFinite()) {
            val s = remainingMs.toFloat() / availableMs
            return Plan(s.coerceAtMost(MAX_DIALOGUE), s.coerceAtMost(MAX_DIALOGUE), s <= MAX_DIALOGUE)
        }
        val talk = remainingMs * dialogueShare.coerceIn(0f, 1f)
        val quiet = remainingMs - talk
        val left = availableMs - talk
        if (left > 0 && quiet / left <= MAX_GAP) return Plan(1f, quiet / left, true)
        // Even fast gaps are not enough: speed the dialogue up only as much as still needed.
        val forTalk = availableMs - quiet / MAX_GAP
        val d = if (forTalk > 0) talk / forTalk else Float.MAX_VALUE
        return Plan(d.coerceIn(1f, MAX_DIALOGUE), MAX_GAP, d <= MAX_DIALOGUE)
    }

    /** Next [hour]:[minute] after [now], all in local milliseconds since midnight of day zero. */
    fun nextTime(now: Long, hour: Int, minute: Int): Long {
        val day = 86_400_000L
        val at = Math.floorDiv(now, day) * day + (hour * 60L + minute) * 60_000L
        return if (at > now) at else at + day
    }
}

/** Automatic subtitles of one video, filled while it plays. Safe to use from several threads. */
internal class SpokenTrack {
    private val lines = ArrayList<SpokenLine>()
    private val heard = ArrayList<LongRange>() // parts already listened to, merged and sorted

    @Synchronized fun add(range: LongRange, more: List<SpokenLine>) {
        if(range.isEmpty()||range.first<0||range.last>MAX_POSITION)return
        lines.removeAll { it.startMs in range }
        lines.addAll(more.filter { it.startMs in range && it.endMs>it.startMs &&
            it.endMs<=range.last+1 && it.text.length<=4096 }.take(50_000-lines.size.coerceAtMost(50_000)))
        lines.sortBy { it.startMs }
        heard += range
        heard.sortBy { it.first }
        var i = 0
        while (i + 1 < heard.size) {
            if (heard[i + 1].first <= heard[i].last + 1) { heard[i] = heard[i].first..maxOf(heard[i].last, heard[i + 1].last); heard.removeAt(i + 1) } else i++
        }
    }

    /** First moment at or after [fromMs] that has not been listened to. */
    @Synchronized fun nextGap(fromMs: Long): Long = heard.firstOrNull { fromMs in it }?.let { it.last + 1 } ?: fromMs
    /** Where the unheard stretch starting at [fromMs] ends. */
    @Synchronized fun gapEnd(fromMs: Long, durationMs: Long): Long = heard.firstOrNull { it.first > fromMs }?.first ?: durationMs
    @Synchronized fun at(ms: Long): SpokenLine? = lines.lastOrNull { it.startMs <= ms }?.takeIf { ms < it.endMs }
    @Synchronized fun previous(ms: Long): SpokenLine? = lines.lastOrNull { it.startMs < ms - 700 }
    @Synchronized fun all(): List<SpokenLine> = lines.toList()

    @Synchronized fun search(words: String): List<SpokenLine> {
        val w = words.lowercase().split(' ').filter { it.isNotBlank() }
        return if (w.isEmpty()) emptyList() else lines.filter { l -> val t = l.text.lowercase(); w.all { it in t } }
    }

    /** Null until at least three minutes are known. */
    @Synchronized fun dialogueShare(): Float? {
        val known = heard.sumOf { it.last - it.first + 1 }
        return if (known < 180_000) null else (lines.sumOf { it.endMs - it.startMs + PAD_MS }.toFloat() / known).coerceIn(0f, 1f)
    }

    /** True while someone speaks, with a little room so words are never clipped. Unheard parts count as speech. */
    @Synchronized fun speaking(ms: Long): Boolean =
        heard.none { ms in it } || lines.any { ms >= it.startMs - PAD_MS && ms <= it.endMs + PAD_MS / 2 }

    @Synchronized fun complete(durationMs: Long): Boolean = durationMs > 0 && heard.size == 1 && heard[0].first <= 0 && heard[0].last >= durationMs - 1_500

    fun toSrt(): String = all().mapIndexed { i, l -> "${i + 1}\n${stamp(l.startMs)} --> ${stamp(l.endMs)}\n${l.text}\n" }.joinToString("\n")

    private fun stamp(ms: Long) = "%02d:%02d:%02d,%03d".format(java.util.Locale.ROOT, ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

    /** Saved form: listened ranges first, then the lines. */
    @Synchronized fun save(): String = heard.joinToString(",") { "${it.first}-${it.last}" } + "\n" +
        lines.joinToString("\n") { "${it.startMs}\t${it.endMs}\t${it.text.replace('\n', ' ')}" }

    companion object {
        const val PAD_MS = 400L
        private const val MAX_POSITION = 30L*24*60*60*1000
        fun load(text: String): SpokenTrack = SpokenTrack().apply {
            if(text.length>2*1024*1024)return@apply
            val rows = text.lineSequence().take(50_001).toList()
            val spoken = rows.drop(1).mapNotNull { r ->
                val f = r.split('\t', limit = 3)
                val a = f[0].toLongOrNull(); val b = f.getOrNull(1)?.toLongOrNull()
                if (f.size == 3 && a != null && b != null && a in 0..MAX_POSITION && b>a &&
                    b<=MAX_POSITION+1 && f[2].length<=4096) SpokenLine(a,b,f[2]) else null
            }
            val loaded=rows.firstOrNull().orEmpty().split(',',limit=4097).take(4096).mapNotNull { r ->
                val a=r.substringBefore('-').toLongOrNull();val b=r.substringAfter('-', "").toLongOrNull()
                if(a!=null&&b!=null&&a in 0..MAX_POSITION&&b in a..MAX_POSITION)a..b else null
            }.sortedBy { it.first }
            for (range in loaded) {
                val last=heard.lastOrNull()
                if(last!=null&&range.first<=last.last+1)heard[heard.lastIndex]=last.first..maxOf(last.last,range.last)
                else heard+=range
            }
            var rangeIndex=0
            for(line in spoken.sortedBy { it.startMs }) {
                while(rangeIndex<heard.size&&heard[rangeIndex].last<line.startMs)rangeIndex++
                if(rangeIndex==heard.size)break
                val range=heard[rangeIndex]
                if(line.startMs in range&&line.endMs<=range.last+1)lines+=line
            }
            lines.sortBy { it.startMs }
        }
    }
}

/** Which threads of this app keep the processor busy. Fed with the lines Android keeps per thread. */
internal class ThreadLoad {
    private var before = emptyMap<Int, Long>()
    private var beforeMs = 0L

    /** [stats] are the contents of /proc/self/task/N/stat. Names with their share of one core, busiest first. */
    fun update(nowMs: Long, stats: List<String>, ticksPerSecond: Long = 100): String {
        val now = HashMap<Int, Pair<String, Long>>()
        for (s in stats) {
            val open = s.indexOf('('); val close = s.lastIndexOf(')')
            if (open < 1 || close < open) continue
            val f = s.substring(close + 1).trim().split(' ')
            val id = s.substring(0, open).trim().toIntOrNull() ?: continue
            val used = (f.getOrNull(11)?.toLongOrNull() ?: continue) + (f.getOrNull(12)?.toLongOrNull() ?: continue)
            now[id] = s.substring(open + 1, close) to used
        }
        val span = (nowMs - beforeMs) * ticksPerSecond / 1000f
        val old = before
        before = now.mapValues { it.value.second }; beforeMs = nowMs
        if (old.isEmpty() || span <= 0) return ""
        val shares = HashMap<String, Float>()
        now.forEach { (id, v) -> shares.merge(v.first, (v.second - (old[id] ?: 0)) * 100 / span, Float::plus) }
        val top = shares.entries.sortedByDescending { it.value }.filter { it.value >= 1f }.take(8)
        return "all %.0f %%: ".format(java.util.Locale.ROOT, shares.values.sum()) + top.joinToString { "%s %.0f".format(java.util.Locale.ROOT, it.key, it.value) }
    }
}

/** Letterbox glow: average colours of two opposite picture edges, darkened. Pixels are ARGB. */
internal object AmbientRules {
    const val EVERY_MS = 3_000L
    const val STEPS = 8

    /** Small differences are invisible in the dark bars. Going to black always finishes. */
    fun worthChanging(from: Pair<Int, Int>, to: Pair<Int, Int>): Boolean {
        if (from == to) return false
        if (to.first and 0xFFFFFF == 0 && to.second and 0xFFFFFF == 0) return true
        fun far(a: Int, b: Int) = listOf(16, 8, 0).any { kotlin.math.abs((a shr it and 255) - (b shr it and 255)) >= 6 }
        return far(from.first, to.first) || far(from.second, to.second)
    }

    fun edges(px: IntArray, w: Int, h: Int, sides: Boolean): Pair<Int, Int> {
        fun mean(xs: IntRange, ys: IntRange): Int {
            var r = 0; var g = 0; var b = 0; var n = 0
            for (y in ys) for (x in xs) { val p = px[y * w + x]; r += p shr 16 and 255; g += p shr 8 and 255; b += p and 255; n++ }
            fun d(v: Int) = v / n * 45 / 100
            return (255 shl 24) or (d(r) shl 16) or (d(g) shl 8) or d(b)
        }
        val a = (w / 5).coerceAtLeast(1)
        val c = (h / 5).coerceAtLeast(1)
        return if (sides) mean(0 until a, 0 until h) to mean(w - a until w, 0 until h) else mean(0 until w, 0 until c) to mean(0 until w, h - c until h)
    }

    /** Where the empty bars are: true left and right, false top and bottom, null when the picture fills the screen. */
    fun bars(viewW: Int, viewH: Int, videoW: Int, videoH: Int): Boolean? {
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return null
        val view = viewW.toFloat() / viewH
        val video = videoW.toFloat() / videoH
        return if (kotlin.math.abs(view / video - 1) < 0.03f) null else view > video
    }

    /** A stable, pleasant colour for a video without a picture. Hue in degrees. */
    fun hue(title: String): Float = Math.floorMod(title.hashCode(), 360).toFloat()
}

internal object TrackText {
    fun audio(language: String?, label: String?, channels: Int, index: Int): String {
        val name = label?.takeIf { it.isNotBlank() } ?: language(language) ?: "Track ${index + 1}"
        val sound = when { channels >= 8 -> "7.1"; channels >= 6 -> "5.1"; channels == 2 -> "stereo"; channels == 1 -> "mono"; else -> null }
        return listOfNotNull(name, sound).joinToString(" · ")
    }
    fun text(language: String?, label: String?, index: Int): String = label?.takeIf { it.isNotBlank() } ?: language(language) ?: "Subtitles ${index + 1}"
    private fun language(code: String?): String? =
        code?.takeIf { it.isNotBlank() && it != "und" }?.let { c -> java.util.Locale.forLanguageTag(c).getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { c } }
}

/** The battery-saving policy is opt-in by charge state; 30% itself is quality-first. */
internal object EnergyPriority {
    fun qualityFirst(charge: Float, charging: Boolean): Boolean = charging || !charge.isFinite() || charge >= 0.30f
}
