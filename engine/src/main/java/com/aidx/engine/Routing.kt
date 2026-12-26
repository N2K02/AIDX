package com.aidx.engine

/** Preferred decoder for a new video. */
enum class DecoderOrder { AUTOMATIC, AIDX_FIRST, ANDROID_FIRST }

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
        Entry("H.264 / AVC", "Baseline, Main, High and High 10; interlaced and black-and-white too", true),
        Entry("H.265 / HEVC", "Main and Main 10, with HDR10 and HLG shown on an ordinary screen", true),
        Entry("VP9", "Profiles 0 and 2 (8 to 12 bits per sample)", true),
        Entry("AV1", "Main; 8 to 12 bits per sample, with film grain", true),
        Entry("Motion JPEG", "4:2:0, 4:2:2 and 4:4:4", true),
        Entry("H.264 with 4:2:2 or 4:4:4 colour", "Android decoder", false),
        Entry("H.265 with tiles or 4:2:2 colour", "Android decoder", false),
        Entry("AV1 with 4:4:4 colour", "Android decoder", false),
        Entry("MPEG-2 and MPEG-4", "Android decoder", false),
        Entry("Protected video (DRM)", "Android decoder", false),
    )
}
