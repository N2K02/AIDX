package com.aidx.engine

/**
 * Learns how one person likes the picture. AI colour repairs faults; whatever the user changes on top of that
 * is remembered for scenes with similar light and colour. Nothing leaves the phone.
 */
class Taste {
    private class Knob(val neutral: Float, val span: Float, val learner: Learner = Learner(FloatArray(3), 0.5f, 0.35f))
    private val knobs = listOf(Knob(0f, 0.5f), Knob(1f, 1f), Knob(1f, 1f), Knob(1f, 1f), Knob(0f, 1f))
    val samples: Int get() = knobs[0].learner.samples

    /** [scene] is what the picture measurement found: brightness is number 5, colourfulness number 6. */
    private fun features(scene: FloatArray) = floatArrayOf(1f, (scene[5] - 0.4f) * 2, (scene[6] - 0.08f) * 6)

    @Synchronized fun learn(scene: FloatArray, look: PictureLook) {
        if (!look.automatic || scene.size < 7) return
        val chosen = floatArrayOf(look.brightness, look.contrast, look.saturation, look.gamma, look.temperature)
        knobs.forEachIndexed { i, k -> k.learner.learn(features(scene), (chosen[i] - k.neutral) / k.span) }
    }

    /** AI colour plus the learned preference. Without anything learned this is plain AI colour. */
    @Synchronized fun suggest(scene: FloatArray): PictureLook {
        if (samples == 0 || scene.size < 7) return PictureLook(automatic = true)
        val v = knobs.map { k ->
            val d = k.learner.predict(features(scene)).coerceIn(-0.5f, 0.5f)
            if (kotlin.math.abs(d) < 0.02f) k.neutral else Math.round((k.neutral + d * k.span) * 100) / 100f
        }
        return PictureLook(brightness = v[0], contrast = v[1], saturation = v[2], gamma = v[3], automatic = true, temperature = v[4])
    }

    @Synchronized fun save(): String = "$VERSION\n" + knobs.joinToString("\n") { it.learner.save() }
    /** Anything that does not fit is ignored as a whole. */
    @Synchronized fun load(text: String) {
        val rows = text.split('\n')
        if (rows[0] != VERSION || rows.size != knobs.size + 1) return
        val fresh = List(knobs.size) { Learner(FloatArray(3), 0.5f, 0.35f) }
        if (fresh.indices.all { fresh[it].load(rows[it + 1]) }) knobs.forEachIndexed { i, k -> k.learner.load(rows[i + 1]) }
    }
    private companion object { const val VERSION = "aidx-taste-1" }
}
