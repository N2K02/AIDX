package com.aidx.engine

/**
 * Recognises a video that is faded from beginning to end: in many scenes nothing was ever black, nothing white, and no
 * colour strong. One pale scene proves nothing, so this only ever leads to an offer, never to a change.
 */
class FadedFilm {
    private var darkest = 1f
    private var brightest = 0f
    private var strongest = 0f
    private var looks = 0
    private var changes = 0
    private var last = -1f

    fun forget() { darkest = 1f; brightest = 0f; strongest = 0f; looks = 0; changes = 0; last = -1f }

    /** [scene] as in [EngineStats.scene], about once a second. True when the repair is worth offering. */
    fun faded(scene: FloatArray): Boolean {
        if (scene.size < 11) return false
        darkest = minOf(darkest, scene[0]); brightest = maxOf(brightest, scene[4]); strongest = maxOf(strongest, scene[7])
        if (last < 0f || kotlin.math.abs(scene[5] - last) > 0.03f) { changes++; last = scene[5] }
        looks++
        return looks >= 15 && changes >= 3 && darkest > 0.1f && brightest < 0.92f && strongest < 0.2f
    }
}
