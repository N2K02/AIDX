package com.aidx.app

import com.aidx.engine.SpokenLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlansTest {
    private val hour = 3_600_000L

    @Test fun enoughBatteryChangesNothing() {
        val p = BatteryPlanner()
        repeat(100) { assertFalse(p.update(it * 1000L, false, 3_000_000, 600_000, 2 * hour)) }
        assertEquals(BatteryPlanner.Step.FULL, p.step)
        assertEquals(4.65f, p.hoursLeft!!, 0.01f)
    }

    @Test fun aTightBatteryGivesUpExtrasFirstThenTheDecoder() {
        val p = BatteryPlanner()
        repeat(BatteryPlanner.ENOUGH - 1) { assertFalse("the start of a video says little", p.update(0, false, 1_000_000, 1_000_000, hour)) }
        assertTrue(p.update(0, false, 1_000_000, 1_000_000, hour))
        assertEquals(BatteryPlanner.Step.LEAN, p.step)
        assertFalse("needs time to take effect", p.update(30_000, false, 1_000_000, 1_000_000, hour))
        assertTrue(p.update(100_000, false, 1_000_000, 1_000_000, hour))
        assertEquals(BatteryPlanner.Step.SAVER, p.step)
    }

    @Test fun aHopelessBatteryGoesStraightToTheVideoChip() {
        val p = BatteryPlanner()
        repeat(BatteryPlanner.ENOUGH) { p.update(0, false, 300_000, 1_000_000, hour) }
        assertEquals(BatteryPlanner.Step.SAVER, p.step)
        assertEquals("recover one level and wait before restoring everything", 1, (0 until 50).count { p.update(200_000L + it * 1000, false, 4_000_000, 300_000, hour) })
        assertEquals(BatteryPlanner.Step.LEAN, p.step)
        assertEquals("second recovery after settling", 1, (0 until 50).count { p.update(300_000L + it * 1000, false, 4_000_000, 300_000, hour) })
        assertEquals(BatteryPlanner.Step.FULL, p.step)
    }

    @Test fun chargingRestoresQualityAndUnknownBatteriesAreLeftAlone() {
        val p = BatteryPlanner()
        repeat(BatteryPlanner.ENOUGH) { p.update(0, false, 300_000, 1_000_000, hour) }
        assertTrue(p.update(1000, true, 300_000, 0, hour))
        assertEquals(BatteryPlanner.Step.FULL, p.step)
        assertNull(p.hoursLeft)
        assertFalse(BatteryPlanner().update(0, false, 0, 0, hour))
    }

    @Test fun invalidBatteryAndDialogueEvidenceFailsSafely() {
        val p=BatteryPlanner()
        repeat(BatteryPlanner.ENOUGH) {p.update(it*1000L,false,3_000_000,600_000,hour)}
        assertTrue(p.hoursLeft!=null)
        assertFalse(p.update(7000,false,0,0,hour));assertNull(p.hoursLeft)
        assertEquals(FinishPlanner.plan(100_000,80_000,null),FinishPlanner.plan(100_000,80_000,Float.NaN))
    }
    @Test fun malformedTranscriptCannotPoisonTimelineOrInventHeardRanges() {
        val t=SpokenTrack.load("0-999,0-9223372036854775807\n-1\t10\tnegative\n10\t5\treversed\n2000\t3000\toutside\n100\t200\tvalid")
        assertEquals(listOf(SpokenLine(100,200,"valid")),t.all())
        assertEquals(1000L,t.nextGap(0))
        t.add(0L..Long.MAX_VALUE,emptyList())
        assertEquals(1000L,t.nextGap(0))
    }

    @Test fun dialogueKeepsItsNaturalSpeed() {
        val p = FinishPlanner.plan(100 * 60_000L, 80 * 60_000L, 0.5f)
        assertEquals(1f, p.dialogue, 0f)
        assertEquals(50f / 30, p.gaps, 0.001f)
        assertTrue(p.reachable)
    }

    @Test fun theChosenTimeIsReallyMet() {
        for (share in listOf(0.1f, 0.4f, 0.8f)) for (have in listOf(60L, 75L, 90L)) {
            val p = FinishPlanner.plan(100 * 60_000L, have * 60_000L, share)
            val took = 100 * share / p.dialogue + 100 * (1 - share) / p.gaps
            if (p.reachable) assertEquals("share $share, $have min", have.toFloat(), took, 0.1f) else assertTrue(took > have)
        }
    }

    @Test fun finishLimitsAndUnknownDialogue() {
        assertEquals(FinishPlanner.Plan(1f, 1f, true), FinishPlanner.plan(1000, 5000, null))
        assertEquals(1.25f, FinishPlanner.plan(100_000, 80_000, null).dialogue, 0.001f)
        assertFalse(FinishPlanner.plan(100_000, 10_000, null).reachable)
        assertFalse(FinishPlanner.plan(100_000, 10_000, 0.5f).reachable)
        assertFalse(FinishPlanner.plan(100_000, 0, 0.5f).reachable)
    }

    @Test fun clockTimesRollOverMidnight() {
        assertEquals(22 * hour + 1_800_000, FinishPlanner.nextTime(21 * hour, 22, 30))
        assertEquals(24 * hour + 1_800_000, FinishPlanner.nextTime(23 * hour, 0, 30))
    }

    private fun track() = SpokenTrack().apply {
        add(0L..99_999L, listOf(SpokenLine(10_000, 12_000, "Where is the car?"), SpokenLine(20_000, 22_000, "In the garage.")))
    }

    @Test fun linesAppearAtTheirTime() {
        val t = track()
        assertNull(t.at(9_999)); assertEquals("Where is the car?", t.at(10_000)?.text); assertNull(t.at(12_000))
        assertEquals("Where is the car?", t.previous(15_000)?.text)
        assertEquals("In the garage.", t.previous(23_000)?.text)
    }

    @Test fun gapsAreFoundAfterSeeking() {
        val t = track()
        t.add(200_000L..299_999L, emptyList())
        assertEquals(100_000L, t.nextGap(50_000))
        assertEquals(200_000L, t.gapEnd(100_000, 400_000))
        assertEquals(150_000L, t.nextGap(150_000))
        t.add(100_000L..199_999L, emptyList())
        assertEquals(300_000L, t.nextGap(0))
        assertFalse(t.complete(400_000))
        t.add(300_000L..400_000L, emptyList())
        assertTrue(t.complete(400_000))
    }

    @Test fun hearingAPartAgainReplacesItsLines() {
        val t = track()
        t.add(0L..30_000L, listOf(SpokenLine(10_000, 11_000, "New")))
        assertEquals(listOf("New"), t.all().map { it.text })
    }

    @Test fun searchFindsWordsInAnyOrder() {
        assertEquals(listOf(20_000L), track().search("garage in").map { it.startMs })
        assertTrue(track().search("  ").isEmpty())
    }

    @Test fun speechIsProtectedWithRoomAroundIt() {
        val t = track()
        assertTrue(t.speaking(9_700)); assertTrue(t.speaking(11_000)); assertFalse(t.speaking(15_000))
        assertTrue("unheard parts are never rushed", t.speaking(500_000))
        assertNull(t.dialogueShare())
        t.add(100_000L..199_999L, emptyList())
        assertEquals(4800f / 200_000, t.dialogueShare()!!, 0.0001f)
    }

    @Test fun savedSubtitlesComeBackUnchanged() {
        val t = SpokenTrack.load(track().save())
        assertEquals(track().all(), t.all())
        assertEquals(100_000L, t.nextGap(0))
        assertTrue(track().toSrt().startsWith("1\n00:00:10,000 --> 00:00:12,000\nWhere is the car?\n"))
        assertTrue(SpokenTrack.load("").all().isEmpty())
        assertTrue(SpokenTrack.load("x\ny").all().isEmpty())
    }

    @Test fun soundIsMixedToMonoAndResampled() {
        val out = FloatArray(1600)
        val m = SoundMixer(out, 0)
        val b = java.nio.ByteBuffer.allocate(4800 * 4).order(java.nio.ByteOrder.nativeOrder())
        repeat(4800) { b.putShort(16384); b.putShort(0) } // 48 kHz stereo, left at half volume
        m.add(b, 0, 4800 * 4, 2, 48_000, false, 0)
        assertEquals(1599, m.count) // the last sample waits for its neighbours
        assertEquals(0.25f, out[800], 0.001f)
        val late = SoundMixer(FloatArray(1600), 50_000)
        late.add(b, 0, 4800 * 4, 2, 48_000, false, 0)
        assertEquals(799, late.count) // sound before the start is skipped
    }

    @Test fun malformedAudioMetadataOrNonfiniteSamplesCannotPoisonSpeechInput() {
        val out=FloatArray(10)
        val m=SoundMixer(out,0)
        val b=java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.nativeOrder())
        repeat(4){b.putFloat(if(it==0)Float.NaN else .5f)}
        m.add(b,0,16,0,16000,true,0);m.add(b,0,16,1,0,true,0)
        m.add(b,8,16,1,16000,true,0)
        assertEquals(0,m.count)
        m.add(b,0,16,1,16000,true,0)
        assertEquals(3,m.count);assertEquals(0f,out[0],0f);assertEquals(.5f,out[1],0f)
    }

    @Test fun glowUsesTheRightEdges() {
        assertEquals(true, AmbientRules.bars(2400, 1080, 1920, 1080))
        assertEquals(false, AmbientRules.bars(1080, 2400, 1920, 1080))
        assertNull(AmbientRules.bars(1920, 1080, 1280, 720))
        assertNull(AmbientRules.bars(0, 0, 1, 1))
        val px = IntArray(50) { if (it % 10 < 5) 0xFFFF0000.toInt() else 0xFF0000FF.toInt() }
        val (l, r) = AmbientRules.edges(px, 10, 5, true)
        assertEquals(0xFF720000.toInt(), l); assertEquals(0xFF000072.toInt(), r)
    }

    @Test fun ambientOnlyMovesWhenItShows() {
        val a = 0xFF202020.toInt() to 0xFF202020.toInt()
        assertEquals(false, AmbientRules.worthChanging(a, a))
        assertEquals(false, AmbientRules.worthChanging(a, 0xFF242020.toInt() to 0xFF202024.toInt()))
        assertEquals(true, AmbientRules.worthChanging(a, a.first to 0xFF202030.toInt()))
        val black = 0xFF000000.toInt() to 0xFF000000.toInt()
        assertEquals("the glow never stays behind", true, AmbientRules.worthChanging(0xFF010101.toInt() to 0xFF000000.toInt(), black))
    }

    @Test fun threadsAreCountedByName() {
        fun line(id: Int, name: String, user: Int, system: Int) = "$id ($name) S 1 1 0 0 -1 0 0 0 0 0 $user $system 0 0 20 0 1 0"
        val t = ThreadLoad()
        assertEquals("", t.update(1_000, listOf(line(1, "main", 10, 0), line(2, "AIDX (x) y", 5, 5))))
        assertEquals("all 80 %: AIDX (x) y 60, main 20", t.update(2_000, listOf(line(1, "main", 20, 10), line(2, "AIDX (x) y", 45, 5), line(3, "AIDX (x) y", 20, 0), "broken")))
    }

    @Test fun trackNames() {
        assertEquals("French · 5.1", TrackText.audio("fr", null, 6, 0))
        assertEquals("Commentary · stereo", TrackText.audio("en", "Commentary", 2, 1))
        assertEquals("Track 2", TrackText.audio("und", "", 0, 1))
        assertEquals("Subtitles 1", TrackText.text(null, null, 0))
    }
}
