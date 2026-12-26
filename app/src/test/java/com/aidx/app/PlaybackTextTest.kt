package com.aidx.app

import com.aidx.engine.EnhanceMode
import com.aidx.engine.EnhanceStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTextTest {
    private fun text(aidx: Boolean, stage: EnhanceStage = EnhanceStage.GPU, note: String = "") =
        PlaybackText.stats(aidx, "c2.test", 2, 4f, stage, 6f, note, "", 10, 1, 0)

    @Test fun npuIsOnlyClaimedWhenItRan() {
        assertTrue(text(true, EnhanceStage.NPU).contains("NPU: sharpening"))
        assertFalse(text(true, EnhanceStage.GPU).contains("NPU"))
        assertTrue(text(true, EnhanceStage.GPU, "too slow").contains("NPU off: too slow"))
    }

    @Test fun androidDecoderIsNamedHonestly() {
        val t = text(false)
        assertTrue(t.startsWith("Android decoder · c2.test"))
        assertFalse(t.contains("AIDX"))
    }

    @Test fun unknownSettingsFallBackToDefaults() {
        assertEquals(EnhanceMode.AUTO, parseEnum(null, EnhanceMode.AUTO))
        assertEquals(EnhanceMode.AUTO, parseEnum("OLD_VALUE", EnhanceMode.AUTO))
        assertEquals(EnhanceMode.OFF, parseEnum("OFF", EnhanceMode.AUTO))
    }
}
