package com.aidx.engine

/** What a clip from the internet needs and what AIDX's decoder manages on this phone. */
data class SpeedResult(val width: Int, val height: Int, val wanted: Float, val free: Float, val fast: Float, val damaged: Int) {
    val best get() = maxOf(free, fast)
    enum class Verdict(val label: String) { SMOOTH("Smooth"), TIGHT("Just fast enough"), SLOW("Too slow"), WRONG("Damaged pictures") }
    val verdict get() = when {
        damaged > 0 -> Verdict.WRONG
        best >= wanted * 1.3f -> Verdict.SMOOTH
        best >= wanted -> Verdict.TIGHT
        else -> Verdict.SLOW
    }
    fun text() = "%s: %.0f pictures a second, needs %.0f (%d×%d; any core %.0f, fast cores %.0f)".format(java.util.Locale.ROOT, verdict.label, best, wanted, width, height, free, fast)
}

/** Public clips, one for every format AIDX decodes, from light to heavy. core/tests/links.py checks the same ones. */
object SpeedClips {
    data class Clip(val name: String, val url: String)

    private const val BUNNY = "https://test-videos.co.uk/vids/bigbuckbunny"
    private const val MIT = "https://mirrors.mit.edu/kodi/demo-files/BBB"
    val all = listOf(
        Clip("H.264 720p", "$BUNNY/mp4/h264/720/Big_Buck_Bunny_720_10s_5MB.mp4"),
        Clip("H.264 1080p, heavy", "$BUNNY/mp4/h264/1080/Big_Buck_Bunny_1080_10s_30MB.mp4"),
        Clip("H.265 1080p", "$BUNNY/mp4/h265/1080/Big_Buck_Bunny_1080_10s_10MB.mp4"),
        Clip("H.265 1080p, heavy", "$BUNNY/mp4/h265/1080/Big_Buck_Bunny_1080_10s_30MB.mp4"),
        Clip("VP9 1080p, WebM", "$BUNNY/webm/vp9/1080/Big_Buck_Bunny_1080_10s_10MB.webm"),
        Clip("VP9 1080p, heavy, WebM", "$BUNNY/webm/vp9/1080/Big_Buck_Bunny_1080_10s_30MB.webm"),
        Clip("AV1 1080p", "$BUNNY/mp4/av1/1080/Big_Buck_Bunny_1080_10s_5MB.mp4"),
        Clip("AV1 1080p, heavy", "$BUNNY/mp4/av1/1080/Big_Buck_Bunny_1080_10s_30MB.mp4"),
        Clip("AV1 1080p, WebM", "$MIT/bbb_1080p_10s_5MB_av1.webm"),
        Clip("H.264 1080p, 60 a second", "$MIT/bbb_sunflower_1080p_60fps_normal.mp4"),
        Clip("H.264 4K", "$MIT/bbb_sunflower_2160p_30fps_normal.mp4"),
    )

    /** Pictures a second from the times stamped on them, in any order. */
    fun rate(timesUs: List<Long>): Float {
        val span = (timesUs.maxOrNull() ?: 0L) - (timesUs.minOrNull() ?: 0L)
        return if (timesUs.size < 2 || span <= 0) 30f else (timesUs.size - 1) * 1_000_000f / span
    }
}
