package com.aidx.engine

enum class NpuTask(val label: String) { SHARPEN("sharpening"), DETAIL("adding detail") }

/**
 * Gives the NPU the job that is worth it. Sharpening is something the GPU does just as well. Predicting the
 * detail that is missing when a small video fills a large screen is not, so that comes first where it helps.
 */
class NpuJobs {
    private val tooMuch = HashSet<Pair<Int, Int>>()

    /** Screen sizes are those of the picture on the screen; 0 means nothing was shown yet. */
    @Synchronized fun pick(width: Int, height: Int, deep: Boolean, screenWidth: Int, screenHeight: Int, now: NpuTask): NpuTask {
        val pixels = width.toLong() * height
        if (deep || pixels <= 0 || pixels > MOST || (width to height) in tooMuch) return NpuTask.SHARPEN
        val scale = kotlin.math.sqrt(screenWidth.toDouble() * screenHeight / pixels)
        return if (scale >= (if (now == NpuTask.DETAIL) STAY else START)) NpuTask.DETAIL else NpuTask.SHARPEN
    }

    /** This phone cannot do it in time for this size. Kept until the app is closed. */
    @Synchronized fun tooSlow(width: Int, height: Int) { tooMuch.add(width to height) }

    companion object {
        const val START = 1.25
        const val STAY = 1.15
        const val MOST = 1_700_000L
    }
}
