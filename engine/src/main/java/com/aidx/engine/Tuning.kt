package com.aidx.engine

/** Picture adjustments done on the GPU. They apply to videos decoded by AIDX. */
data class PictureLook(val brightness: Float = 0f, val contrast: Float = 1f, val saturation: Float = 1f, val gamma: Float = 1f) {
    val changed: Boolean get() = this != PictureLook()
    internal fun values() = floatArrayOf(brightness.coerceIn(-0.5f, 0.5f), contrast.coerceIn(0f, 2f), saturation.coerceIn(0f, 3f), gamma.coerceIn(0.3f, 3f))
}

/** Settings that may change while a video plays. Written by the interface, read by the playback threads. */
class Tuning {
    @Volatile var enhance = EnhanceMode.AUTO
    @Volatile var look = PictureLook()
    /** Positive: sound is heard later. */
    @Volatile var audioDelayMs = 0
    /** Positive: subtitles appear later. */
    @Volatile var subtitleDelayMs = 0
}

object DisplayShape {
    /** Size on screen after pixel shape and rotation. */
    fun size(width: Int, height: Int, pixelRatio: Float, degrees: Int): Pair<Int, Int> {
        val w = if (pixelRatio > 0f && pixelRatio != 1f) Math.round(width * pixelRatio).coerceAtLeast(1) else width
        return if (Math.floorMod(degrees, 180) == 90) height to w else w to height
    }
}

/** Counts screen failures in a row; a lasting failure hands the video to Android's decoder. */
class ScreenGuard(private val limit: Int = 30) {
    private var failures = 0
    fun broken(error: String): Boolean { failures = if (error.isEmpty()) 0 else failures + 1; return failures >= limit }
}
