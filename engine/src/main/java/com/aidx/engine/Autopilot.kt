package com.aidx.engine

import kotlin.math.abs

/**
 * Remembers which kinds of decisions really helped on this phone.
 *
 * A decision that keeps failing is not made any more. After ten more videos it gets another chance,
 * because phones, videos and habits change. Nothing leaves the phone.
 */
class Experience {
    private class Record(var helped: Int = 0, var tried: Int = 0, var videos: Int = 0)
    private val book = HashMap<String, Record>()

    @Synchronized fun newVideo() { book.values.forEach { it.videos = (it.videos + 1).coerceAtMost(SECOND_CHANCE) } }
    @Synchronized fun worthTrying(what: String): Boolean {
        val r = book[what] ?: return true
        return (r.helped + 1f) / (r.tried + 2) >= 0.25f || r.videos >= SECOND_CHANCE
    }
    @Synchronized fun learn(what: String, helped: Boolean) {
        if (what.isBlank() || what.length > 64 || (what !in book && book.size >= 64)) return
        val r = book.getOrPut(what, ::Record)
        if (r.tried >= 20) { r.tried /= 2; r.helped /= 2 } // recent lessons count more
        r.tried++; if (helped) r.helped++
        r.videos = 0
    }
    /** What was tried, how often it helped, and out of how many times. */
    @Synchronized fun lessons(): List<Triple<String, Int, Int>> = book.entries.sortedBy { it.key }.map { Triple(it.key, it.value.helped, it.value.tried) }

    @Synchronized fun save(): String = book.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value.helped},${it.value.tried},${it.value.videos}" }
    @Synchronized fun load(text: String) {
        book.clear()
        if (text.length > 8192) return
        text.split(';').take(64).forEach { row ->
            val n = row.substringAfter('=', "").split(',').map { it.toIntOrNull() ?: return@forEach }
            val key = row.substringBefore('=')
            if (key.isNotBlank() && key.length <= 64 && n.size == 3 && n[1] in 0..20 &&
                n[0] in 0..n[1] && n[2]>=0) book[key] = Record(n[0], n[1], n[2].coerceAtMost(SECOND_CHANCE))
        }
    }
    private companion object { const val SECOND_CHANCE = 10 }
}

/** The part of a video that is cut off on each side, as shares of its size. */
data class Crop(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    /** Shape of what remains, for a video of the shape [full]. */
    fun shape(full: Float) = full * (1 - left - right) / (1 - top - bottom)
}

/**
 * Finds black bars that are part of the video and decides when cutting them off is safe.
 *
 * They must stay the same for a while and the picture must really get larger on the screen. As soon as something
 * appears inside a bar, such as subtitles, the whole picture returns, and the next attempt waits longer.
 */
class BarWatch {
    private class Sample(val atMs: Long, val sides: Float, val ends: Float)
    private val seen = ArrayDeque<Sample>()
    private var waitMs = FIRST_WAIT_MS
    private var restUntil = Long.MIN_VALUE
    private var outside = 0
    private var invalid = 0
    var crop: Crop? = null; private set
    /** The last crop ended because something appeared in the bars. */
    var broken = false; private set

    /** [bars] is left, top, right, bottom and 1 when known. Returns true when [crop] changed. */
    fun update(nowMs: Long, bars: FloatArray?, video: Float, screen: Float): Boolean {
        if (bars == null || bars.size < 5 || !bars[4].isFinite() || bars[4] < 1f ||
            (0..3).any { !bars[it].isFinite() || bars[it] !in 0f..0.48f } ||
            !video.isFinite() || !screen.isFinite() || video <= 0f || screen <= 0f) {
            // Never keep hiding picture behind an untrusted detector indefinitely.
            // Two unknown samples restore the full frame, but are not a bad lesson.
            if (crop != null && ++invalid >= 2) {
                crop=null; broken=false; outside=0; invalid=0; seen.clear()
                restUntil=nowMs+STEADY_MS; return true
            }
            if (crop==null) seen.clear()
            return false
        }
        invalid=0
        // Equal on both sides, so the picture stays in the middle.
        val s = Sample(nowMs, minOf(bars[0], bars[2]), minOf(bars[1], bars[3]))
        val now = crop
        if (now != null) {
            outside = if (s.sides < now.left - SLACK || s.ends < now.top - SLACK) outside + 1 else 0
            broken = outside >= 2
            if (!broken && gain(now, video, screen) >= LEAST_GAIN) return false
            crop = null; outside = 0; seen.clear()
            if (!broken) return true // the phone was turned, nothing is wrong with the bars
            restUntil = nowMs + waitMs; waitMs = (waitMs * 4).coerceAtMost(LONGEST_WAIT_MS)
            return true
        }
        if (seen.lastOrNull()?.let { nowMs <= it.atMs || nowMs - it.atMs > 5000 } == true) seen.clear()
        seen.addLast(s)
        while (seen.size > 64) seen.removeFirst()
        while (seen.size > 1 && seen[1].atMs <= nowMs - STEADY_MS) seen.removeFirst()
        if (nowMs < restUntil || seen.size < 6 || nowMs - seen.first().atMs < STEADY_MS) return false
        val sides = seen.minOf { it.sides }
        val ends = seen.minOf { it.ends }
        if (seen.maxOf { it.sides } - sides > SLACK || seen.maxOf { it.ends } - ends > SLACK) return false
        val x = if (sides < LEAST) 0f else sides + EDGE
        val y = if (ends < LEAST) 0f else ends + EDGE
        val next = Crop(x, y, x, y)
        if (x + y == 0f || gain(next, video, screen) < LEAST_GAIN) return false
        crop = next
        return true
    }

    /** How much larger the picture gets on a [screen] of that shape. */
    private fun gain(c: Crop, video: Float, screen: Float): Float {
        val before = minOf(1f, video / screen) // share of the screen's width the video covers
        val after = minOf(1f, c.shape(video) / screen) / (1 - c.left - c.right)
        return after / before
    }

    fun reset() { seen.clear(); crop = null; waitMs = FIRST_WAIT_MS; restUntil = Long.MIN_VALUE; outside = 0; invalid=0; broken=false }

    companion object {
        const val STEADY_MS = 8_000L
        const val FIRST_WAIT_MS = 60_000L
        const val LONGEST_WAIT_MS = 3_600_000L
        const val LEAST = 0.025f
        const val SLACK = 0.012f
        const val EDGE = 0.003f
        const val LEAST_GAIN = 1.04f
    }
}

/**
 * Runs the player by itself: watches, looks ahead, decides, checks whether a decision helped and takes it back when
 * it did not. What the user changes by hand is left alone for the rest of the video.
 *
 * Threads, cores and the NPU have their own quick controllers ([Effort], [CoreChooser], [StageScheduler]) and the
 * [Brain] compares whole plans. This class makes the slower decisions around them, once a second.
 */
class Autopilot(private val experience: Experience = Experience()) {
    enum class Part { SHARPNESS, BARS, SOUND, EXTRAS, SUBTITLES }
    enum class Outcome(val label: String) { WATCHING("checking"), HELPED("helped"), UNDONE("taken back"), DONE("") }
    data class Note(val atMs: Long, val text: String, val outcome: Outcome)

    /** What is known in this second. [drawn]: AIDX's GPU stage shows the picture, whoever decodes it. [headroom] is Android's forecast of the heat: 1 means it will slow the phone down. */
    data class Moment(
        val nowMs: Long, val drawn: Boolean, val width: Int, val height: Int, val fps: Float, val bitrate: Int = 0,
        val screenWidth: Int = 0, val screenHeight: Int = 0, val heat: Int = 0, val headroom: Float? = null, val extrasOn: Boolean = false,
        val shown: Long = 0, val dropped: Long = 0, val hour: Int = 12, val volume: Float = 0.6f,
        val bars: FloatArray? = null, val turned: Boolean = false, val pixelRatio: Float = 1f, val screenShape: Float = 0f,
    )
    data class Orders(val sharpness: Float = NORMAL_SHARPNESS, val crop: Crop? = null, val loudness: Float = 0f, val rest: Boolean = false, val why: String = "")

    private class Trial(val key: String, val note: String, val startMs: Long, val before: Float, val judgeAtMs: Long)

    private val byHand = HashSet<Part>()
    private val notes = ArrayDeque<Note>()
    private val bars = BarWatch()
    private var trial: Trial? = null
    private var resting = false
    private var why = ""
    private var calmSince: Long? = null
    private var croppedAt = 0L
    private var night: Boolean? = null
    private class Count(val atMs: Long, val shown: Long, val dropped: Long)
    private val counts = ArrayDeque<Count>()
    private var warmth = 0f
    private var subtitled = false
    private var quietUntil = Long.MIN_VALUE

    /** Newest first. */
    @Synchronized fun notes(): List<Note> = notes.toList()

    /** Something another part of AIDX decided. */
    @Synchronized fun tell(nowMs: Long, text: String) = note(nowMs, text, Outcome.DONE)

    @Synchronized fun newVideo() {
        if (subtitled) experience.learn(SUBTITLES, true) // nobody switched them off
        subtitled = false
        experience.newVideo()
        byHand.clear(); bars.reset(); trial = null; resting = false; why = ""; calmSince = null; counts.clear(); night = null; warmth = 0f; quietUntil = Long.MIN_VALUE
    }

    /** The user decided this. Undoing something the autopilot just did is also a lesson. */
    @Synchronized fun byHand(part: Part, nowMs: Long, undoes: Boolean = false) {
        if (!byHand.add(part)) return
        when (part) {
            Part.BARS -> { if (undoes && bars.crop != null) { experience.learn(BARS, false); outcome(CUT, Outcome.UNDONE) }; bars.reset() }
            Part.EXTRAS -> { resting = false; trial = null }
            Part.SUBTITLES -> if (undoes && subtitled) { subtitled = false; experience.learn(SUBTITLES, false); outcome(SHOWN, Outcome.UNDONE) }
            else -> Unit
        }
    }

    @Synchronized fun step(m: Moment): Orders {
        count(m)
        return Orders(
            if (Part.SHARPNESS in byHand) NORMAL_SHARPNESS else sharpness(m), crop(m), loudness(m), rest(m), why,
        )
    }

    /** Subtitles for a video in a language the user does not read. Null: leave them as they are. */
    @Synchronized fun subtitles(nowMs: Long, audio: String?, texts: List<Pair<String?, String?>>, mine: List<String>): Int? {
        if (Part.SUBTITLES in byHand || !experience.worthTrying(SUBTITLES)) return null
        fun short(l: String?) = l?.lowercase()?.substringBefore('-')?.takeIf { it.isNotEmpty() && it != "und" }
        val known = mine.mapNotNull(::short)
        val spoken = short(audio) ?: return null
        if (spoken in known) return null
        // Forced tracks only translate signs.
        return known.firstNotNullOfOrNull { l -> texts.indices.firstOrNull { short(texts[it].first) == l && texts[it].second?.contains("forced", true) != true } }
            ?.also { note(nowMs, SHOWN, Outcome.DONE); subtitled = true }
    }

    // ---- Sharpness: as much as enlarging takes away, less where it would only bring out compression
    private fun sharpness(m: Moment): Float {
        if (m.width <= 0 || m.height <= 0 || m.screenWidth <= 0 || m.screenHeight <= 0) return NORMAL_SHARPNESS
        val larger = maxOf(m.screenWidth, m.screenHeight).toFloat() / maxOf(m.width, m.height)
        val need = (0.2f + 0.38f * (larger - 0.75f)).coerceIn(0.1f, 0.7f)
        val bits = if (m.bitrate > 0 && m.fps > 0f) m.bitrate / (m.width.toFloat() * m.height * m.fps) else GOOD_BITS
        val clean = (bits / GOOD_BITS).coerceIn(0.75f, 1f) // the GPU removes compression damage first
        return Math.round(need * clean * 20) / 20f
    }

    // ---- Black bars inside the video
    private fun crop(m: Moment): Crop? {
        if (Part.BARS in byHand || !m.drawn || m.turned || m.width <= 0 || m.height <= 0) return null
        if (bars.crop == null && !experience.worthTrying(BARS)) return null
        val had = bars.crop
        if (bars.update(m.nowMs, m.bars, m.width * m.pixelRatio / m.height, m.screenShape)) {
            if (bars.crop != null) { croppedAt = m.nowMs; note(m.nowMs, CUT, Outcome.WATCHING) }
            else {
                outcome(CUT, if (bars.broken) Outcome.UNDONE else Outcome.DONE)
                if (bars.broken && croppedAt >= 0 && m.nowMs - croppedAt < PROVEN_MS) experience.learn(BARS, false)
            }
        } else if (had != null && croppedAt >= 0 && m.nowMs - croppedAt >= PROVEN_MS) {
            croppedAt = Long.MIN_VALUE / 2
            if (outcome(CUT, Outcome.HELPED)) experience.learn(BARS, true)
        }
        return bars.crop
    }

    // ---- Sound: quiet speech up, sudden noise down; more of it at night or when the volume is low
    private fun loudness(m: Moment): Float {
        if (Part.SOUND in byHand) return 0f
        val quiet = m.hour >= 22 || m.hour < 7 || m.volume < if (night == true) 0.4f else 0.3f
        if (quiet != night) { if (night != null || quiet) note(m.nowMs, if (quiet) "Speech louder, sudden noise softer" else "Normal sound again", Outcome.DONE); night = quiet }
        return if (quiet) 1f else 0.35f
    }

    // ---- Sharpening and added detail pause before the phone gets hot or while pictures run late
    private fun rest(m: Moment): Boolean {
        // Severe Android thermal status overrides any learned preference/manual
        // enhancement trial, even if the optional forecast is unavailable.
        if (m.heat >= 4) {
            if (!resting || trial!=null) {
                trial=null; resting=true; why="the phone is very hot"; calmSince=null
                note(m.nowMs,"Picture extras paused for severe heat",Outcome.DONE)
            }
            return true
        }
        if (Part.EXTRAS in byHand) { resting=false; why=""; return false }
        val late = lateness()
        val forecast = m.headroom?.takeIf { it.isFinite() && it >= 0f }?.coerceAtMost(2f)
        val room = forecast ?: 0f
        trial?.let { t ->
            if (m.nowMs < t.judgeAtMs) return true
            trial = null
            // Heat: it is enough that the rise stopped. Late pictures: at least half of them must be gone.
            if(t.key==HEAT && forecast==null) {
                outcome(t.note,Outcome.DONE)
                return resting
            }
            val helped = if (t.key == HEAT) room < t.before + 0.01f else late <= t.before / 2
            experience.learn(t.key, helped)
            outcome(t.note, if (helped) Outcome.HELPED else Outcome.UNDONE)
            if (!helped) { resting = false; why = ""; counts.clear(); calmSince = null; quietUntil = m.nowMs + PROVEN_MS }
            return resting
        }
        if (resting) {
            val calm = room < 0.8f && m.heat < 2 && late == 0f
            if (!calm) calmSince = null else if (calmSince == null) calmSince = m.nowMs
            if (calm && m.nowMs - (calmSince ?: m.nowMs) >= CALM_MS) { resting = false; why = ""; note(m.nowMs, "Picture extras back on", Outcome.DONE) }
            return resting
        }
        if (!m.drawn || !m.extrasOn || m.nowMs < quietUntil) { warmth = room; return false }
        val rising = room > warmth
        warmth += (room - warmth) * 0.05f
        when {
            room >= 0.92f && rising && experience.worthTrying(HEAT) -> begin(m, HEAT, "Extras paused before the phone gets hot", room, 60_000, "the phone would get hot")
            late > 0.03f && experience.worthTrying(LATE) -> begin(m, LATE, "Extras paused, pictures ran late", late, WINDOW_MS + 5_000, "pictures ran late")
        }
        return resting
    }

    private fun begin(m: Moment, key: String, text: String, before: Float, judgeMs: Long, reason: String) {
        resting = true; why = reason; calmSince = null
        trial = Trial(key, text, m.nowMs, before, m.nowMs + judgeMs)
        note(m.nowMs, text, Outcome.WATCHING)
    }

    private fun count(m: Moment) {
        counts.lastOrNull()?.let { if (m.shown < it.shown || m.dropped < it.dropped ||
            m.nowMs <= it.atMs || m.nowMs - it.atMs > 5_000) counts.clear() }
        counts.addLast(Count(m.nowMs, m.shown, m.dropped))
        while(counts.size > 64) counts.removeFirst()
        while (counts.size > 2 && counts[1].atMs <= m.nowMs - WINDOW_MS) counts.removeFirst()
    }
    /** Share of pictures dropped lately; 0 while too little is known. */
    private fun lateness(): Float {
        val a = counts.firstOrNull() ?: return 0f
        val b = counts.last()
        val all = b.shown - a.shown + b.dropped - a.dropped
        return if (b.atMs - a.atMs < WINDOW_MS / 2 || all < 30) 0f else (b.dropped - a.dropped).toFloat() / all
    }

    private fun note(nowMs: Long, text: String, o: Outcome) { notes.addFirst(Note(nowMs, text, o)); while (notes.size > 12) notes.removeLast() }
    /** Marks the latest open note; false when there is none. */
    private fun outcome(text: String, o: Outcome): Boolean {
        val i = notes.indexOfFirst { it.text == text }
        if (i < 0) return false
        notes[i] = notes[i].copy(outcome = o)
        return true
    }

    companion object {
        const val NORMAL_SHARPNESS = 0.5f
        /** Bits per pixel from which a video hardly shows compression. */
        const val GOOD_BITS = 0.06f
        const val WINDOW_MS = 10_000L
        const val CALM_MS = 60_000L
        const val PROVEN_MS = 120_000L
        const val CUT = "Black bars cut off"
        const val SHOWN = "Subtitles switched on for a foreign language"
        const val BARS = "Cutting off black bars"
        const val SUBTITLES = "Subtitles for foreign languages"
        const val HEAT = "Pausing extras against heat"
        const val LATE = "Pausing extras against late pictures"
    }
}

/**
 * Time between pictures as they really come. Some files, WebM above all, do not say how many pictures a second
 * they have, and a wrong guess would mislead every decision about threads and speed.
 */
class FrameClock(declared: Float) {
    var frameMs = Processors.frameMs(declared); private set
    private val steps = ArrayDeque<Float>()
    private var last = Long.MIN_VALUE

    /** Call for every picture in display order. True when [frameMs] changed. */
    fun picture(timeUs: Long): Boolean {
        val step = if (last == Long.MIN_VALUE) 0f else (timeUs - last) / 1000f
        last = timeUs
        if (step < 2f || step > 250f) return false // a seek, a pause or the first picture
        steps.addLast(step)
        if (steps.size > WINDOW) steps.removeFirst()
        if (steps.size < ENOUGH) return false
        val usual = steps.sorted()[steps.size / 2]
        if (abs(usual - frameMs) < frameMs * 0.08f) return false
        frameMs = usual
        return true
    }
    /** Pictures are being left out, so the gaps say nothing. */
    fun pause() { last = Long.MIN_VALUE; steps.clear() }

    private companion object { const val WINDOW = 24; const val ENOUGH = 9 }
}
