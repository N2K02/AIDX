package com.aidx.engine

/** Which processor does the picture enhancement. Decoding itself always starts on the CPU. */
enum class EnhanceMode { AUTO, GPU, OFF }

enum class EnhanceStage { NONE, GPU, NPU }

/**
 * Decides after every frame whether the NPU still keeps up with the video.
 * It may use up to [share] of one frame's time; otherwise the GPU takes the work over.
 */
class NpuGovernor(private val share: Float = 0.5f, private val warmUp: Int = 5, private val window: Int = 20) {
    private val recent = ArrayDeque<Float>()
    private var seen = 0
    var averageMs = 0f
        private set
    var rejected = false
        private set

    fun record(ms: Float, frameMs: Float): Boolean {
        if (rejected) return false
        if (ms < 0f) { rejected = true; return false }
        if (++seen <= warmUp) return true // first runs include driver start-up
        recent.addLast(ms)
        if (recent.size > window) recent.removeFirst()
        averageMs = recent.sum() / recent.size
        if (recent.size >= window / 2 && averageMs > frameMs * share) rejected = true
        return !rejected
    }
}

object Processors {
    /**
     * CPU workers for one video. Extra threads cost battery without making playback smoother,
     * so the count follows the pixels per second and leaves room for the rest of the phone.
     */
    fun decoderThreads(cores: Int, width: Int, height: Int, fps: Float): Int {
        val rate = width.toLong().coerceAtLeast(0) * height.coerceAtLeast(0) * (1000f / frameMs(fps))
        val wanted = when {
            rate <= 0f -> 3 // size unknown
            rate <= 30e6f -> 1
            rate <= 65e6f -> 2
            rate <= 130e6f -> 3
            rate <= 260e6f -> 5
            else -> 6
        }
        return wanted.coerceAtMost((cores - 2).coerceAtLeast(1))
    }

    fun stage(mode: EnhanceMode, npuReady: Boolean): EnhanceStage = when (mode) {
        EnhanceMode.OFF -> EnhanceStage.NONE
        EnhanceMode.GPU -> EnhanceStage.GPU
        EnhanceMode.AUTO -> if (npuReady) EnhanceStage.NPU else EnhanceStage.GPU
    }

    /** Time available per frame; 25 fps is assumed when the file does not say. */
    fun frameMs(fps: Float): Float = 1000f / if (fps.isFinite() && fps in 1f..240f) fps else 25f

    val npuName: String by lazy { if (AidxNative.available) AidxNative.npuName() else "" }
}
