package com.aidx.app

import com.aidx.engine.Autopilot
import com.aidx.engine.ChipWork
import com.aidx.engine.EnhanceStage
import com.aidx.engine.NpuTask

/** Wording for the live figures shown over the video. */
internal object PlaybackText {
    /** One decision of the brain, with its result once that is known. */
    fun decision(n: Autopilot.Note) = n.text + if (n.outcome.label.isEmpty()) "" else " · ${n.outcome.label}"

    /** What the network that judges compression damage said. */
    private fun judged(j: FloatArray) = if (j[0] < 0f) "" else "%s: judging the picture %.1f ms · clean-up %d %%".format(java.util.Locale.ROOT, if (j[2] > 0f) "NPU" else "Judge on the CPU", j[1], Math.round(j[0] * 100))

    fun stats(
        aidx: Boolean, decoder: String, threads: Int, workMs: Float, ease: Int, stage: EnhanceStage, npuMs: Float, reason: String,
        switches: Int, ready: Int, gpuNote: String, shown: Int, dropped: Int, damaged: Long, task: NpuTask = NpuTask.SHARPEN,
        chip: ChipWork? = null, judge: FloatArray = floatArrayOf(-1f, 0f, 0f),
    ): String = buildList {
        if (aidx) {
            add("AIDX engine · CPU threads $threads · %.1f ms of work per picture".format(workMs) + when (ease) { 0 -> ""; 1 -> " · less smoothing"; else -> " · side pictures left out" })
            add(if (gpuNote.isEmpty()) "GPU: colour and scaling" + (if (stage == EnhanceStage.GPU) ", clean-up, sharpening" else "") else "GPU: $gpuNote")
            add(if (stage == EnhanceStage.NPU) "NPU: ${task.label} %.1f ms".format(npuMs) else if (judged(judge).isEmpty()) "NPU: resting" + if (reason.isEmpty()) "" else " ($reason)" else judged(judge))
            add("Processor switches $switches · pictures ready $ready")
        } else {
            add("AIDX engine · video chip" + if (decoder.isEmpty()) "" else " · $decoder")
            add(when (chip) { ChipWork.FULL -> "GPU: AI colour, clean-up, sharpening"; ChipWork.LIGHT -> "GPU: AI colour"; else -> "GPU: resting, the chip draws directly" } + if (gpuNote.isEmpty()) "" else " ($gpuNote)")
            if (chip != null && judged(judge).isNotEmpty()) add(judged(judge))
        }
        add("Shown $shown · dropped $dropped" + if (damaged > 0) " · damaged $damaged" else "")
    }.joinToString("\n")
}
