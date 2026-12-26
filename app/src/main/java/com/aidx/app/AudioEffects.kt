package com.aidx.app

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer

/** Equalizer presets and volume boost for one audio session. Phones without these effects simply offer none. */
internal class AudioEffects(session: Int) {
    private val equalizer = runCatching { Equalizer(0, session) }.getOrNull()
    private val loudness = runCatching { LoudnessEnhancer(session) }.getOrNull()

    val presets: List<String> = runCatching { equalizer?.let { e -> (0 until e.numberOfPresets).map { e.getPresetName(it.toShort()) } } }.getOrNull().orEmpty()
    val canBoost: Boolean get() = loudness != null

    /** -1 turns the equalizer off. */
    fun preset(index: Int) {
        runCatching {
            val e = equalizer ?: return
            if (index in presets.indices) e.usePreset(index.toShort())
            e.enabled = index in presets.indices
        }
    }

    fun boost(percent: Int) {
        runCatching {
            loudness?.setTargetGain(boostMillibels(percent))
            loudness?.enabled = percent > 0
        }
    }

    fun release() { runCatching { equalizer?.release() }; runCatching { loudness?.release() } }

    companion object {
        const val MAX_BOOST = 100
        /** 100% extra means twice the amplitude, about 6 dB. */
        fun boostMillibels(percent: Int): Int = (2000 * kotlin.math.log10(1 + percent.coerceIn(0, MAX_BOOST) / 100.0)).toInt()
    }
}
