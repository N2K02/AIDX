package com.aidx.engine

/**
 * Shares videos between the two decoders of the AIDX engine: the processor takes what it does with ease, the video chip
 * takes the rest. The picture stage is the same for both, so nothing is lost either way. The first answer is an estimate,
 * afterwards it remembers how each kind of video really went.
 */
class Mix {
    private class Verdict(val smooth: Boolean, var videos: Int)
    private val book = LinkedHashMap<String, Verdict>()

    @Synchronized fun newVideo() { book.values.forEach { it.videos++ } }

    /**
     * Can AIDX take this video? [expectedMs] is the processor time per picture learned for this format, if any.
     * [threads] is how many AIDX may use.
     */
    @Synchronized fun aidxCan(codec: Int, width: Int, height: Int, fps: Float, bitrate: Int, expectedMs: Float?, threads: Int): Boolean {
        if (width <= 0 || height <= 0) return true // try it, [LagWatch] corrects a mistake
        book[key(codec, width, height, fps)]?.let { if (it.smooth || it.videos < SECOND_CHANCE) return it.smooth }
        val pixels = width.toFloat() * height
        val frameMs = Processors.frameMs(fps)
        val guess = pixels / 1e6f * perMegapixel(codec) + (if (bitrate > 0) bitrate / 8f * frameMs / 1000f / 1e6f * MS_PER_MEGABYTE else 0f)
        return (expectedMs ?: guess) * Effort.SPARE / frameMs <= threads * COMFORT
    }

    /** How a video of this kind went on AIDX. */
    @Synchronized fun learn(codec: Int, width: Int, height: Int, fps: Float, smooth: Boolean) {
        if (width <= 0 || height <= 0) return
        val k = key(codec, width, height, fps)
        book.remove(k); book[k] = Verdict(smooth, 0)
        while (book.size > MOST) book.remove(book.keys.first())
    }

    @Synchronized fun save() = book.entries.joinToString(";") { "${it.key}=${if (it.value.smooth) 1 else 0},${it.value.videos}" }
    @Synchronized fun load(text: String) {
        book.clear()
        text.split(';').forEach { row ->
            val n = row.substringAfter('=', "").split(',').map { it.toIntOrNull() ?: return@forEach }
            if (n.size == 2 && n[0] in 0..1 && n[1] >= 0) book[row.substringBefore('=')] = Verdict(n[0] == 1, n[1])
        }
    }

    private fun key(codec: Int, w: Int, h: Int, fps: Float) = "$codec:$w:$h:${Math.round(1000f / Processors.frameMs(fps))}"

    /** Milliseconds of processor time per million pixels on a Pixel 8 Pro, VP9 was measured there, 32 ms for 1080p; the others follow from their ratio to it. */
    private fun perMegapixel(codec: Int) = when (codec) {
        AidxNative.CODEC_AV1 -> 10f
        AidxNative.CODEC_HEVC, AidxNative.CODEC_VP9 -> 15f
        AidxNative.CODEC_H264 -> 6f
        else -> 5f
    }

    companion object {
        /** Not every core is fast, the phone must stay cool and subtitles need room: this share of the threads may be needed. */
        const val COMFORT = 0.42f
        const val MS_PER_MEGABYTE = 100f
        const val SECOND_CHANCE = 30
        const val MOST = 60
    }
}

/** Notices within seconds that the decoder itself cannot keep up. A slow network or a seek does not count. */
class LagWatch {
    private var since = Long.MIN_VALUE
    private var shown0 = 0L
    private var dropped0 = 0L
    private var short = 0
    private var fine = 0

    /** After a seek, a pause or a new video. */
    fun reset() { since = Long.MIN_VALUE; short = 0; fine = 0 }

    /**
     * Once a second during normal playback. [need] is how many threads the video asks for, [ease] what the decoder
     * already leaves out, [ready] how many pictures wait for the screen. True when the video is too heavy.
     */
    fun lagging(nowMs: Long, need: Float, threads: Int, ease: Int, ready: Int, shown: Long, dropped: Long): Boolean {
        if (since == Long.MIN_VALUE || shown < shown0 || dropped < dropped0) { since = nowMs; shown0 = shown; dropped0 = dropped; short = 0; return false }
        // Work that does not fit, or shortcuts that did not fill the store again
        short = if (need > threads || ease > 0 && ready <= 2) short + 1 else 0
        if (short >= SECONDS) return true
        if (nowMs - since < WINDOW_MS) return false
        val d = dropped - dropped0
        val all = shown - shown0 + d
        val late = all >= 20 && d > all * 0.05f
        since = nowMs; shown0 = shown; dropped0 = dropped
        fine = if (late || ease > 0) 0 else fine + 1
        return late && (ease > 0 || need > threads * 0.9f)
    }

    /** Half a minute without trouble. */
    val smooth get() = fine >= SMOOTH_WINDOWS

    private companion object { const val WINDOW_MS = 2_000L; const val SECONDS = 3; const val SMOOTH_WINDOWS = 15 }
}
