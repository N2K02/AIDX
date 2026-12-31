package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechRulesTest {
    @Test fun linesGetVideoTimesAndNoiseIsDropped() {
        val r = SpeechRules.parse("en\n0\t2000\t5\t Hello there.\n2000\t3000\t3\t [Music]\n3000\t99000\t2\tBye\n4000\t5000\t95\tghost\nbroken\n", 60_000, 10_000)
        assertEquals("en", r.language)
        assertEquals(listOf(SpokenLine(60_000, 62_000, "Hello there."), SpokenLine(63_000, 70_000, "Bye")), r.lines)
    }

    @Test fun tabsInsideTextAreKept() {
        assertEquals("a\tb", SpeechRules.parse("en\n0\t900\t0\ta\tb", 0, 1000).lines.single().text)
    }

    @Test fun onlyRealWordsAreSpeech() {
        assertTrue(SpeechRules.isSpeech("Oui, d'accord"))
        assertTrue(SpeechRules.isSpeech("नमस्ते"))
        for (t in listOf("...", "[BLANK_AUDIO]", "(applause)", "♪ la ♪", "")) assertFalse(t, SpeechRules.isSpeech(t))
    }

    @Test fun repeatedPhrasesAreLimited() {
        val l = List(6) { SpokenLine(it * 1000L, it * 1000L + 900, "Thank you.") }
        assertEquals(2, SpeechRules.withoutLoops(l).size)
    }

    @Test fun soundIsCutInThePause() {
        val n = 16_000 * 20
        val pcm = FloatArray(n) { if (it in 16_000 * 16..16_000 * 17) 0f else 0.5f }
        assertTrue(SpeechRules.cut(pcm, n) in 16_000 * 16..16_000 * 17)
        assertEquals(1000, SpeechRules.cut(pcm, 1000))
    }

    @Test fun oldChipsAreRefused() {
        assertTrue(SpeechRules.capable("Features\t: fp asimd fphp asimdhp asimddp\n"))
        assertFalse(SpeechRules.capable("Features\t: fp asimd crc32\n"))
        assertFalse(SpeechRules.capable("Features: asimdhp asimddp\nFeatures: asimd\n"))
        assertFalse(SpeechRules.capable(""))
    }
}
