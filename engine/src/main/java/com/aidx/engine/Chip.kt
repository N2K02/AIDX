package com.aidx.engine

/**
 * What AIDX adds to a video the phone's video chip decodes. FULL: colour, haze removal, clean-up and sharpening on the
 * GPU. LIGHT: colour only. DIRECT: the chip writes to the screen itself.
 */
enum class ChipWork { FULL, LIGHT, DIRECT }

/** When the chip's pictures should pass through AIDX's GPU stage at all. */
object ChipRoute {
    /**
     * [hdr] pictures look best the way Android shows them, on a screen that can really get that bright. [locked]: copy
     * protection forbids touching them. [wanted]: the brain is on, or the user changed the colours.
     */
    fun work(level: ChipWork, hdr: Boolean, locked: Boolean, wanted: Boolean, saving: Boolean, heat: Int): ChipWork = when {
        hdr || locked || !wanted || saving || heat >= 4 -> ChipWork.DIRECT
        heat >= 3 && level == ChipWork.FULL -> ChipWork.LIGHT
        else -> level
    }
    fun hdr(transfer: Int) = FileColour.transfer(transfer) != 0
}

/** Remembers what this phone's GPU manages for each size and speed of video. */
class ChipBook {
    private class Verdict(val work: ChipWork, var videos: Int)
    private val book = LinkedHashMap<String, Verdict>()

    @Synchronized fun newVideo() { book.values.forEach { it.videos++ } }
    /** Unknown kinds start with everything; a bad experience gets a second chance after some videos. */
    @Synchronized fun start(width: Int, height: Int, fps: Float): ChipWork = book[key(width, height, fps)]?.takeIf { it.videos < SECOND_CHANCE }?.work ?: ChipWork.FULL
    @Synchronized fun learn(width: Int, height: Int, fps: Float, work: ChipWork) {
        if (width <= 0 || height <= 0) return
        val k = key(width, height, fps)
        book.remove(k); book[k] = Verdict(work, 0)
        while (book.size > MOST) book.remove(book.keys.first())
    }
    @Synchronized fun save() = book.entries.joinToString(";") { "${it.key}=${it.value.work.ordinal},${it.value.videos}" }
    @Synchronized fun load(text: String) {
        book.clear()
        text.split(';').forEach { row ->
            val n = row.substringAfter('=', "").split(',').map { it.toIntOrNull() ?: return@forEach }
            if (n.size == 2 && n[0] in ChipWork.entries.indices && n[1] >= 0) book[row.substringBefore('=')] = Verdict(ChipWork.entries[n[0]], n[1])
        }
    }
    private fun key(w: Int, h: Int, fps: Float) = "${maxOf(w, h)}:${minOf(w, h)}:${Math.round(1000f / Processors.frameMs(fps))}"
    companion object { const val SECOND_CHANCE = 20; const val MOST = 40 }
}

/** Takes work away from the GPU stage as soon as pictures reach the screen late, before anyone sees it stutter for long. */
class ChipGuard(start: ChipWork) {
    @Volatile var work = start; private set
    private var since = Long.MIN_VALUE
    private var all = 0
    private var late = 0
    /** The NPU enlarges as well. That is the first thing to go when pictures run late. */
    @Volatile var enlarging = false

    /** After a seek, a pause or a new screen the first moments say nothing. */
    fun settle() { since = Long.MIN_VALUE }

    /** For every picture. True when [work] changed. */
    fun shown(nowMs: Long, wasLate: Boolean): Boolean {
        if (since == Long.MIN_VALUE || nowMs - since > 4 * WINDOW_MS) { since = nowMs + SETTLE_MS; all = 0; late = 0; return false }
        if (nowMs < since) return false
        all++; if (wasLate) late++
        if (nowMs - since < WINDOW_MS) return false
        val bad = all >= ENOUGH && late > all * SHARE
        since = nowMs; all = 0; late = 0
        if (!bad || work == ChipWork.DIRECT) return false
        if (enlarging) { enlarging = false; since = Long.MIN_VALUE; return true }
        work = ChipWork.entries[work.ordinal + 1]
        since = Long.MIN_VALUE
        return true
    }
    /** The GPU refused altogether. */
    fun giveUp() { work = ChipWork.DIRECT }

    private companion object { const val SETTLE_MS = 1_500L; const val WINDOW_MS = 2_000L; const val ENOUGH = 20; const val SHARE = 0.1f }
}
