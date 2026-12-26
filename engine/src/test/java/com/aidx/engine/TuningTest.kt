package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TuningTest {
    @Test fun portraitPhoneVideosAreShownUpright() {
        assertEquals(1080 to 1920, DisplayShape.size(1920, 1080, 1f, 90))
        assertEquals(1080 to 1920, DisplayShape.size(1920, 1080, 1f, -90))
        assertEquals(1920 to 1080, DisplayShape.size(1920, 1080, 1f, 180))
    }

    @Test fun nonSquarePixelsAreStretched() {
        assertEquals(1024 to 576, DisplayShape.size(720, 576, 64f / 45, 0))
        assertEquals(576 to 1024, DisplayShape.size(720, 576, 64f / 45, 270))
        assertEquals(720 to 576, DisplayShape.size(720, 576, 0f, 0))
    }

    @Test fun pictureValuesStayInRange() {
        assertFalse(PictureLook().changed)
        assertTrue(PictureLook(contrast = 1.2f).changed)
        assertEquals(listOf(0.5f, 0f, 3f, 0.3f), PictureLook(9f, -1f, 9f, 0f).values().toList())
    }

    @Test fun onlyLastingScreenFailuresCount() {
        val g = ScreenGuard(3)
        assertFalse(g.broken("x")); assertFalse(g.broken("x")); assertFalse(g.broken(""))
        assertFalse(g.broken("x")); assertFalse(g.broken("x")); assertTrue(g.broken("x"))
    }
}
