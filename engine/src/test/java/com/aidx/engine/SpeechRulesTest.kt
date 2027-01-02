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

    @Test fun malformedModelResultsAndCountsStayBounded() {
        assertTrue(SpeechRules.parse("en\n-1\t100\t0\tnegative\n0\t-1\t0\treversed\n2\t3\t-1\tbad probability",0,1000).lines.isEmpty())
        assertTrue(SpeechRules.parse("en\n0\t900\t0\ttext",Long.MAX_VALUE-1,1000).lines.isEmpty())
        val last=SpeechRules.parse("en\n999\t1001\t0\tend",10,1000).lines.single()
        assertEquals(1010L,last.endMs)
        assertFalse(SpeechRules.validInput(100,101,0,1,"auto"))
        assertFalse(SpeechRules.validInput(500000,500000,0,1,"en"))
        assertFalse(SpeechRules.validInput(100,100,0,0,"en"))
        assertFalse(SpeechRules.validInput(100,100,Long.MAX_VALUE,2,"en"))
        assertTrue(SpeechRules.validInput(100,100,0,1,"en"))
        assertEquals(1,SpeechRules.threads(0,0,false))
        assertEquals(1000,SpeechRules.cut(FloatArray(1000),1000000))
        assertEquals(0,SpeechRules.cut(FloatArray(1000),-1))
    }

    @Test fun invalidPcmWindowsAreNotSilence() {
        val pcm=FloatArray(SpeechRules.MAX_PCM){Float.NaN}
        assertEquals(pcm.size,SpeechRules.cut(pcm,pcm.size))
        for(i in 300000 until 320000)pcm[i]=0f
        assertTrue(SpeechRules.cut(pcm,pcm.size) in 300000..320000)
    }

    @Test fun privateOrHotRecognitionIsNeverStartedAndInFlightHeatRequestsOneRestart() {
        val gate=SpeechPauseGate()
        assertFalse(gate.begin(3,false));assertFalse(gate.begin(0,true))
        assertTrue(gate.begin(1,false))
        assertTrue(gate.restrict(4));assertFalse(gate.restrict(5))
        assertTrue(gate.restartRequested());assertFalse(gate.takeRestart())
        gate.end();assertTrue(gate.takeRestart())
        assertFalse(gate.begin(3,false));assertTrue(gate.begin(2,false));gate.end()
        assertFalse(gate.restartRequested())
    }

    @Test fun oldChipsAreRefused() {
        assertTrue(SpeechRules.capable("Features\t: fp asimd fphp asimdhp asimddp\n"))
        assertFalse(SpeechRules.capable("Features\t: fp asimd crc32\n"))
        assertFalse(SpeechRules.capable("Features: asimdhp asimddp\nFeatures: asimd\n"))
        assertFalse(SpeechRules.capable(""))
    }
}
