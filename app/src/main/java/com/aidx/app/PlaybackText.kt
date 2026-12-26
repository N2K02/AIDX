package com.aidx.app

import com.aidx.engine.EnhanceStage

/** Wording for the live figures shown over the video. */
internal object PlaybackText {
    fun stats(
        aidx: Boolean, decoder: String, threads: Int, decodeMs: Float, stage: EnhanceStage, npuMs: Float, npuNote: String,
        gpuNote: String, shown: Int, dropped: Int, damaged: Long,
    ): String = buildList {
        if (aidx) {
            add("AIDX decoder · CPU threads $threads · reading %.1f ms per frame".format(decodeMs))
            add(if (gpuNote.isEmpty()) "GPU: colour and scaling" + (if (stage == EnhanceStage.GPU) ", sharpening" else "") else "GPU: $gpuNote")
            if (stage == EnhanceStage.NPU) add("NPU: sharpening %.1f ms".format(npuMs))
            else if (npuNote.isNotEmpty()) add("NPU off: $npuNote")
        } else add("Android decoder" + if (decoder.isEmpty()) "" else " · $decoder")
        add("Shown $shown · dropped $dropped" + if (damaged > 0) " · damaged $damaged" else "")
    }.joinToString("\n")
}
