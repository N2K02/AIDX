package com.aidx.app

import com.aidx.engine.EnhanceMode
import com.aidx.engine.EnhanceStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTextTest {
    private fun text(aidx: Boolean, stage: EnhanceStage = EnhanceStage.GPU, note: String = "") =
        PlaybackText.stats(aidx, "c2.test", 2, 4f, 0, stage, 6f, note, 3, 5, "", 10, 1, 0)

    @Test fun npuIsOnlyClaimedWhenItRan() {
        assertTrue(text(true, EnhanceStage.NPU).contains("NPU: sharpening"))
        assertTrue(PlaybackText.stats(true, "", 2, 4f, 0, EnhanceStage.NPU, 6f, "", 3, 5, "", 10, 1, 0, com.aidx.engine.NpuTask.DETAIL).contains("NPU: upscaling 6.0 ms"))
        assertTrue(text(true, EnhanceStage.GPU, "the phone is hot").contains("NPU: resting (the phone is hot)"))
        assertTrue(text(true).contains("Processor switches 3"))
    }

    @Test fun androidDecoderIsNamedHonestly() {
        val t = text(false)
        assertTrue(t.startsWith("AIDX engine · video chip · c2.test"))
        assertTrue(t.contains("the chip draws directly"))
        assertFalse(t.contains("CPU") || t.contains("NPU"))
        val both = PlaybackText.stats(false, "c2.test", 0, 0f, 0, EnhanceStage.NONE, 0f, "", 0, 0, "", 10, 1, 0, chip = com.aidx.engine.ChipWork.FULL, judge = floatArrayOf(0.3f, 2f, 1f))
        assertTrue(PlaybackText.stats(false, "", 0, 0f, 0, EnhanceStage.NONE, 0f, "", 0, 0, "", 1, 0, 0, chip = com.aidx.engine.ChipWork.FULL, upscaleMs = 12f).contains("NPU: upscaling to twice the size 12.0 ms"))
        assertEquals("Sound: immersive on headphones", PlaybackText.sound(true, false, com.aidx.engine.Listening.HEADPHONES))
        assertEquals("Sound: voice AI hears talk", PlaybackText.sound(false, false, com.aidx.engine.Listening.OTHER, 0.9f))
        assertEquals("Sound: immersive on phone speakers, voice AI listens", PlaybackText.sound(true, false, com.aidx.engine.Listening.SPEAKER, 0.1f))
        assertEquals("", PlaybackText.sound(false, false, com.aidx.engine.Listening.OTHER))
        assertTrue(both.contains("GPU: clean-up, sharpening, original colours") && both.contains("NPU: judging the picture 2.0 ms · clean-up 30 %"))
    }

    @Test fun unknownSettingsFallBackToDefaults() {
        assertEquals(EnhanceMode.AUTO, parseEnum(null, EnhanceMode.AUTO))
        assertEquals(EnhanceMode.AUTO, parseEnum("OLD_VALUE", EnhanceMode.AUTO))
        assertEquals(EnhanceMode.OFF, parseEnum("OFF", EnhanceMode.AUTO))
    }

    @Test fun decisionsSayHowTheyWorkedOut() {
        val n = com.aidx.engine.Autopilot.Note(0, "Black bars cut off", com.aidx.engine.Autopilot.Outcome.UNDONE)
        assertEquals("Black bars cut off · taken back", PlaybackText.decision(n))
        assertEquals("Normal sound again", PlaybackText.decision(n.copy(text = "Normal sound again", outcome = com.aidx.engine.Autopilot.Outcome.DONE)))
    }
}
