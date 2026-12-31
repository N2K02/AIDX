package com.aidx.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FadedFilmTest {
    private fun scene(dark: Float, light: Float, mean: Float, colour: Float = 0.1f) = FloatArray(11).also { it[0] = dark; it[4] = light; it[5] = mean; it[7] = colour }
    private fun FadedFilm.watch(n: Int, s: (Int) -> FloatArray) = (0 until n).map { faded(s(it)) }.last()

    @Test fun aFadedFilmIsRecognisedOverSeveralScenes() {
        val f = FadedFilm()
        assertFalse("too early", f.watch(10) { scene(0.18f, 0.8f, 0.4f + it / 5 * 0.1f) })
        assertTrue(f.watch(15) { scene(0.18f, 0.8f, 0.6f + it / 5 * 0.1f) })
        assertFalse("one real black in between: not faded", f.faded(scene(0.02f, 0.8f, 0.4f)))
        assertFalse(f.watch(30) { scene(0.18f, 0.8f, 0.4f + it % 3 * 0.1f) })
        f.forget(); assertTrue(f.watch(30) { scene(0.18f, 0.8f, 0.4f + it % 3 * 0.1f) })
    }

    @Test fun paleScenesStrongColoursAndSnowAreNotFaded() {
        assertFalse("one pale wall for a long time", FadedFilm().watch(100) { scene(0.3f, 0.8f, 0.6f) })
        assertFalse("snow has real white", FadedFilm().watch(30) { scene(0.3f, 0.99f, 0.5f + it % 3 * 0.1f) })
        assertFalse("strong colours", FadedFilm().watch(30) { scene(0.15f, 0.8f, 0.4f + it % 3 * 0.1f, 0.3f) })
        assertFalse(FadedFilm().faded(FloatArray(3)))
    }
}
