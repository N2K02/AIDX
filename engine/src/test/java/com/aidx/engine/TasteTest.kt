package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TasteTest {
    private fun scene(light: Float, colour: Float = 0.08f) = FloatArray(11).also { it[5] = light; it[6] = colour }
    private val ai = PictureLook(automatic = true)

    @Test fun nothingLearnedChangesNothing() = assertEquals(ai, Taste().suggest(scene(0.4f)))

    @Test fun aRepeatedWishIsRemembered() {
        val t = Taste()
        repeat(4) { t.learn(scene(0.4f), ai.copy(saturation = 1.3f, temperature = 0.2f)) }
        val s = t.suggest(scene(0.4f))
        assertEquals(1.3f, s.saturation, 0.05f); assertEquals(0.2f, s.temperature, 0.04f)
        assertEquals(1f, s.contrast, 0f); assertEquals(0f, s.brightness, 0f)
        assertTrue(s.automatic)
    }

    @Test fun darkAndBrightScenesMayDiffer() {
        val t = Taste()
        repeat(12) { t.learn(scene(0.1f), ai.copy(gamma = 1.4f)); t.learn(scene(0.6f), ai) }
        assertTrue(t.suggest(scene(0.1f)).gamma > 1.25f)
        assertEquals(1f, t.suggest(scene(0.6f)).gamma, 0.07f)
    }

    @Test fun limitsAndForeignLooks() {
        val t = Taste()
        t.learn(scene(0.4f), PictureLook(saturation = 3f)) // AI colour was off: not a lesson
        assertEquals(0, t.samples)
        repeat(30) { t.learn(scene(0.9f, 0.4f), ai.copy(saturation = 3f, brightness = -0.5f)) }
        val s = t.suggest(scene(1f, 0.6f))
        assertTrue(s.saturation <= 1.5f && s.brightness >= -0.25f)
    }

    @Test fun survivesARestartAndDamage() {
        val a = Taste(); repeat(3) { a.learn(scene(0.3f), ai.copy(contrast = 1.2f)) }
        val b = Taste(); b.load(a.save())
        assertEquals(a.suggest(scene(0.3f)), b.suggest(scene(0.3f)))
        for (bad in listOf("", "x", a.save().dropLast(9) + "NaN", "aidx-taste-1\n1")) { val c = Taste(); c.load(bad); assertEquals(ai, c.suggest(scene(0.3f))) }
    }
}
