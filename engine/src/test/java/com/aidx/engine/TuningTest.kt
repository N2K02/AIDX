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
        assertEquals(listOf(0.5f, 0f, 3f, 0.3f), PictureLook(9f, -1f, 9f, 0f).values().take(4))
    }

    @Test fun onlyLastingScreenFailuresCount() {
        val g = ScreenGuard(3)
        assertFalse(g.broken("x")); assertFalse(g.broken("x")); assertFalse(g.broken(""))
        assertFalse(g.broken("x")); assertFalse(g.broken("x")); assertTrue(g.broken("x"))
    }

    @Test fun neutralGradeChangesNothing() {
        assertEquals(listOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), ColourMatrix.grade(0f, 0f, ColourHelp.NONE).toList())
        assertEquals(1f, PictureLook().values(true)[14]); assertEquals(0f, PictureLook().values()[14])
        assertEquals(listOf(.1f, .2f, .3f, .4f), PictureLook().values(false, Crop(.1f, .2f, .3f, .4f)).takeLast(4))
        assertEquals(19, PictureLook().values().size) // the C++ side reads exactly this many
    }

    @Test fun warmMeansMoreRedThanBlueWithoutClipping() {
        val m = ColourMatrix.grade(1f, 0f, ColourHelp.NONE)
        assertTrue(m[0] > m[4] && m[4] > m[8])
        assertEquals(1f, maxOf(m[0], m[4], m[8]), 0f)
        assertTrue(ColourMatrix.grade(0f, 1f, ColourHelp.NONE).let { it[4] > it[0] })
    }

    @Test fun colourHelpKeepsGreysAndSeparatesRedFromGreen() {
        for (h in ColourHelp.entries) {
            val m = ColourMatrix.grade(0f, 0f, h)
            for (row in 0..2) assertEquals(1f, m[row * 3] + m[row * 3 + 1] + m[row * 3 + 2], 0.01f)
        }
        val m = ColourMatrix.grade(0f, 0f, ColourHelp.DEUTAN)
        assertTrue(kotlin.math.abs(m[6] - m[7]) > 0.3f) // red and green now differ in blue
    }

    @Test fun fileColoursReachTheScreenStage() {
        assertEquals(listOf(1, 2, 3, 0), listOf(2, 1, 6, -1).map(FileColour::space))
        assertEquals(listOf(16, 18, 0, 0), listOf(6, 7, 3, -1).map(FileColour::transfer))
        assertEquals(null, FileColour.vp9Gap("vp09.02.10.10"))
        assertEquals(null, FileColour.vp9Gap(null))
        assertTrue(FileColour.vp9Gap("vp09.01.20.08") != null)
    }
}
