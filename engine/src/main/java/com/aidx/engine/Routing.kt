package com.aidx.engine

/** Preferred decoder for a new video. MIX: AIDX, and the video chip where the processor cannot keep up. */
enum class DecoderOrder { MIX, AUTOMATIC, AIDX_FIRST, ANDROID_FIRST }

/** Watches playback and says when AIDX's decoder is too slow for a video on this phone. */
class FallbackPolicy(private val windowMs: Long = 3_000, private val maxDropShare: Float = 0.2f, private val minFrames: Int = 30) {
    private var startMs = -1L
    private var startShown = 0L
    private var startDropped = 0L

    fun reset() { startMs = -1L }

    fun tooSlow(nowMs: Long, shown: Long, dropped: Long): Boolean {
        if (startMs < 0 || shown < startShown || dropped < startDropped) return begin(nowMs, shown, dropped)
        if (nowMs - startMs < windowMs) return false
        val s = shown - startShown
        val d = dropped - startDropped
        begin(nowMs, shown, dropped)
        return s + d >= minFrames && d.toFloat() / (s + d) > maxDropShare
    }

    private fun begin(nowMs: Long, shown: Long, dropped: Long): Boolean {
        startMs = nowMs; startShown = shown; startDropped = dropped
        return false
    }
}

/** What AIDX decodes itself today. Everything else plays through Android's decoder. */
object Coverage {
    data class Entry(val format: String, val detail: String, val own: Boolean)

    val entries = listOf(
        Entry("H.264 / AVC", "Every profile up to High 4:4:4, 8 and 10 bits, interlaced, lossless and black-and-white", true),
        Entry("H.265 / HEVC", "4:2:0, 4:2:2 and 4:4:4 with 8 to 12 bits, tiles, HDR10 and HLG", true),
        Entry("VP9", "Profiles 0 and 2 (8 to 12 bits per sample)", true),
        Entry("AV1", "4:2:0, 4:2:2 and 4:4:4 with 8 to 12 bits, film grain", true),
        Entry("MPEG-4 (DivX, Xvid)", "Simple and Advanced Simple, with quarter samples, global motion and interlacing", true),
        Entry("MPEG-2 and MPEG-1", "DVD and TV recordings, 4:2:0 and 4:2:2, interlaced too", true),
        Entry("Motion JPEG", "4:2:0, 4:2:2 and 4:4:4", true),
        Entry("Dolby and DTS sound", "Dolby Digital, Digital Plus, TrueHD, DTS, MPEG layer 1 and 2, Apple Lossless", true),
        Entry("Rare studio formats", "H.265 screen content and 16-bit tools, VP9 with 4:2:2 or 4:4:4 colour: Android decoder", false),
        Entry("Protected video (DRM)", "Only Android may decode it", false),
    )
}
