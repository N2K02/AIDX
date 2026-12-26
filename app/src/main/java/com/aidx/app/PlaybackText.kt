package com.aidx.app

import com.aidx.engine.Autopilot
import com.aidx.engine.EnhanceStage
import com.aidx.engine.NpuTask

/** Wording for the live figures shown over the video. */
internal object PlaybackText {
    /** One decision of the autopilot, with its result once that is known. */
    fun decision(n: Autopilot.Note) = n.text + if (n.outcome.label.isEmpty()) "" else " · ${n.outcome.label}"

    fun stats(
        aidx: Boolean, decoder: String, threads: Int, workMs: Float, ease: Int, stage: EnhanceStage, npuMs: Float, reason: String,
        switches: Int, ready: Int, gpuNote: String, shown: Int, dropped: Int, damaged: Long, task: NpuTask = NpuTask.SHARPEN,
    ): String = buildList {
        if (aidx) {
            add("AIDX decoder · CPU threads $threads · %.1f ms of work per picture".format(workMs) + when (ease) { 0 -> ""; 1 -> " · less smoothing"; else -> " · side pictures left out" })
            add(if (gpuNote.isEmpty()) "GPU: colour and scaling" + (if (stage == EnhanceStage.GPU) ", sharpening" else "") else "GPU: $gpuNote")
            add(if (stage == EnhanceStage.NPU) "NPU: ${task.label} %.1f ms".format(npuMs) else "NPU: resting" + if (reason.isEmpty()) "" else " ($reason)")
            add("Processor switches $switches · pictures ready $ready")
        } else add("Android decoder" + if (decoder.isEmpty()) "" else " · $decoder")
        add("Shown $shown · dropped $dropped" + if (damaged > 0) " · damaged $damaged" else "")
    }.joinToString("\n")
}
