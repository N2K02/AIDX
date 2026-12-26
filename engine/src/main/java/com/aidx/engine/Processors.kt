package com.aidx.engine

/** Which processor does the picture enhancement. Decoding itself always starts on the CPU. */
enum class EnhanceMode { AUTO, GPU, OFF }

enum class EnhanceStage { NONE, GPU, NPU }

object Processors {
    /**
     * CPU workers for one video. Extra threads cost battery without making playback smoother,
     * so the count follows the pixels per second and leaves room for the rest of the phone.
     * This is only the start: [Effort] corrects it as soon as the real cost is measured.
     */
    fun decoderThreads(cores: Int, width: Int, height: Int, fps: Float): Int {
        val rate = width.toLong().coerceAtLeast(0) * height.coerceAtLeast(0) * (1000f / frameMs(fps))
        val wanted = when {
            rate <= 0f -> 4 // size unknown
            rate <= 30e6f -> 2
            rate <= 65e6f -> 3
            rate <= 130e6f -> 5
            else -> 8
        }
        return wanted.coerceAtMost(maxThreads(cores))
    }
    fun maxThreads(cores: Int): Int = (cores - 2).coerceIn(1, 8)

    /** Time available per frame; 25 fps is assumed when the file does not say. */
    fun frameMs(fps: Float): Float = 1000f / if (fps.isFinite() && fps in 1f..240f) fps else 25f

    val npuName: String by lazy { if (AidxNative.available) AidxNative.npuName() else "" }
}
