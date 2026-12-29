package com.aidx.app

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer

/** Equalizer presets and volume boost for one audio session. Phones without these effects simply offer none. */
internal class AudioEffects(session: Int) {
    private val equalizer = runCatching { Equalizer(0, session) }.getOrNull()
    private val loudness = runCatching { LoudnessEnhancer(session) }.getOrNull()

    val presets: List<String> = runCatching { equalizer?.let { e -> (0 until e.numberOfPresets).map { e.getPresetName(it.toShort()) } } }.getOrNull().orEmpty()
    val canBoost: Boolean get() = loudness != null

    /** Middle of each band in hertz. */
    val bands: List<Int> = runCatching { equalizer?.let { e -> (0 until e.numberOfBands).map { e.getCenterFreq(it.toShort()) / 1000 } } }.getOrNull().orEmpty()

    /** -1 turns the equalizer off, [OWN] uses [levels] in tenths of a decibel. */
    fun preset(index: Int, levels: List<Int> = emptyList()) {
        runCatching {
            val e = equalizer ?: return
            if (index in presets.indices) e.usePreset(index.toShort())
            val own = index == OWN && levels.size == bands.size
            if (own) { val (low, high) = e.bandLevelRange; levels.forEachIndexed { i, l -> e.setBandLevel(i.toShort(), (l * 10).coerceIn(low.toInt(), high.toInt()).toShort()) } }
            e.enabled = own || index in presets.indices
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
        const val OWN = -2
        /** 100% extra means twice the amplitude, about 6 dB. */
        fun boostMillibels(percent: Int): Int = (2000 * kotlin.math.log10(1 + percent.coerceIn(0, MAX_BOOST) / 100.0)).toInt()
    }
}
