package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutopilotTest {
    private val wide = 2.0f // a phone held sideways
    private val film = floatArrayOf(0f, 0.128f, 0f, 0.128f, 1f) // 2.39:1 inside 16:9
    private val open = floatArrayOf(0f, 0f, 0f, 0f, 1f)
    private fun moment(s: Int, bars: FloatArray? = open, shown: Long = s * 30L, dropped: Long = 0, headroom: Float? = 0.5f, extras: Boolean = true, screen: Float = wide) =
        Autopilot.Moment(s * 1000L, true, 1920, 1080, 30f, 8_000_000, 1792, 1008, headroom = headroom, extrasOn = extras, shown = shown, dropped = dropped, bars = bars, screenShape = screen)
    private fun Autopilot.run(from: Int, to: Int, make: (Int) -> Autopilot.Moment): Autopilot.Orders { var o = Autopilot.Orders(); for (s in from..to) o = step(make(s)); return o }

    // ---- Black bars
    @Test fun lastingBarsAreCutOffAndMakeThePictureLarger() {
        val a = Autopilot()
        assertEquals(null, a.run(0, 6) { moment(it, film) }.crop)
        val c = checkNotNull(a.run(7, 10) { moment(it, film) }.crop)
        assertEquals(0.131f, c.top, 0.001f); assertEquals(c.top, c.bottom, 0f); assertEquals(0f, c.left, 0f)
        assertEquals(2.41f, c.shape(16f / 9), 0.01f)
        assertEquals(Autopilot.Outcome.WATCHING, a.notes().first().outcome)
    }

    @Test fun subtitlesInTheBarsBringTheWholePictureBack() {
        val e = Experience(); val a = Autopilot(e)
        a.run(0, 10) { moment(it, film) }
        val text = floatArrayOf(0f, 0.128f, 0f, 0.03f, 1f)
        assertTrue("one flash is not enough", a.step(moment(11, text)).crop != null)
        assertEquals(null, a.step(moment(12, text)).crop)
        assertEquals(Autopilot.Outcome.UNDONE, a.notes().first().outcome)
        assertEquals("waits before trying again", null, a.run(13, 60) { moment(it, film) }.crop)
        assertEquals(listOf(Triple(Autopilot.BARS, 0, 1)), e.lessons())
    }

    @Test fun provenBarsAreALesson() {
        val e = Experience(); val a = Autopilot(e)
        a.run(0, 200) { moment(it, film) }
        assertEquals(listOf(Triple(Autopilot.BARS, 1, 1)), e.lessons())
        assertEquals(Autopilot.Outcome.HELPED, a.notes().first().outcome)
    }

    @Test fun barsStayWhenCuttingWouldNotHelpOrIsNotSafe() {
        assertEquals("changing scenes", null, Autopilot().run(0, 40) { moment(it, if (it % 4 < 2) film else open) }.crop)
        assertEquals("upright phone: nothing gets larger", null, Autopilot().run(0, 40) { moment(it, film, screen = 0.45f) }.crop)
        assertEquals("too dark to tell", null, Autopilot().run(0, 40) { moment(it, floatArrayOf(0f, 0.1f, 0f, 0.1f, 0f)) }.crop)
        assertEquals("thin bars", null, Autopilot().run(0, 40) { moment(it, floatArrayOf(0f, 0.02f, 0f, 0.02f, 1f)) }.crop)
        val oneSided = Autopilot().run(0, 40) { moment(it, floatArrayOf(0f, 0.2f, 0f, 0f, 1f)) }
        assertEquals("the picture stays in the middle", null, oneSided.crop)
    }

    @Test fun turningThePhoneIsNotAFailure() {
        val e = Experience(); val a = Autopilot(e)
        a.run(0, 10) { moment(it, film) }
        assertEquals(null, a.step(moment(11, film, screen = 0.45f)).crop)
        assertTrue(a.run(12, 30) { moment(it, film) }.crop != null)
        assertTrue(e.lessons().isEmpty())
    }

    @Test fun theUserHasTheLastWord() {
        val e = Experience(); val a = Autopilot(e)
        a.run(0, 10) { moment(it, film) }
        a.byHand(Autopilot.Part.BARS, 11_000, undoes = true)
        assertEquals(null, a.run(11, 60) { moment(it, film) }.crop)
        assertEquals(listOf(Triple(Autopilot.BARS, 0, 1)), e.lessons())
        a.byHand(Autopilot.Part.SOUND, 61_000); assertEquals(0f, a.step(moment(61)).loudness, 0f)
        a.newVideo()
        assertTrue("the next video starts fresh", a.run(100, 112) { moment(it, film) }.crop != null)
    }

    @Test fun uncertainBarMeasurementsRestoreFullFrameWithoutBadLesson() {
        val e=Experience(); val a=Autopilot(e)
        assertTrue(a.run(0,10) { moment(it,film) }.crop != null)
        assertTrue(a.step(moment(11,floatArrayOf(0f,Float.NaN,0f,0.128f,1f))).crop != null)
        assertEquals(null,a.step(moment(12,floatArrayOf(0f,-1f,0f,0.128f,1f))).crop)
        assertTrue(e.lessons().isEmpty())
    }
    @Test fun severeHeatAlwaysPausesExtrasAndUnknownForecastDoesNotPoisonLearning() {
        val e=Experience(); val a=Autopilot(e)
        a.byHand(Autopilot.Part.EXTRAS,0)
        assertTrue(a.step(moment(1,headroom=Float.NaN).copy(heat=4)).rest)
        assertFalse(a.step(moment(2,headroom=null).copy(heat=1)).rest)
        val b=Autopilot()
        b.step(moment(0,headroom=Float.NaN))
        assertTrue(b.step(moment(1,headroom=.95f)).rest)
    }

    // ---- Extras
    @Test fun extrasPauseBeforeThePhoneIsHotAndReturn() {
        val e = Experience(); val a = Autopilot(e)
        assertFalse(a.run(0, 20) { moment(it, headroom = 0.6f + it * 0.01f) }.rest)
        assertTrue(a.step(moment(21, headroom = 0.93f)).rest)
        assertTrue(a.run(22, 82) { moment(it, headroom = 0.9f, extras = false) }.rest)
        assertEquals(Autopilot.Outcome.HELPED, a.notes().first().outcome)
        assertFalse(a.run(83, 150) { moment(it, headroom = 0.6f, extras = false) }.rest)
        assertEquals(listOf(Triple(Autopilot.HEAT, 1, 1)), e.lessons())
    }

    @Test fun aPauseThatDoesNotHelpIsTakenBackAndLearned() {
        val e = Experience()
        repeat(3) {
            val a = Autopilot(e)
            var late = 0L
            // One picture in ten is late, whatever is paused: the extras were not to blame.
            assertTrue(a.run(0, 12) { late = it * 3L; moment(it, shown = it * 27L, dropped = late) }.rest)
            assertFalse(a.run(13, 30) { moment(it, shown = it * 27L, dropped = it * 3L) }.rest)
            assertEquals(Autopilot.Outcome.UNDONE, a.notes().first().outcome)
        }
        assertFalse(e.worthTrying(Autopilot.LATE))
        assertFalse(Autopilot(e).run(0, 30) { moment(it, shown = it * 27L, dropped = it * 3L) }.rest)
    }

    @Test fun aPauseThatHelpsStays() {
        val e = Experience(); val a = Autopilot(e)
        assertTrue(a.run(0, 8) { moment(it, shown = it * 27L, dropped = it * 3L) }.rest)
        assertTrue(a.run(9, 40) { moment(it, shown = 216 + (it - 8) * 30L, dropped = 24, extras = false) }.rest)
        assertEquals(listOf(Triple(Autopilot.LATE, 1, 1)), e.lessons())
    }

    @Test fun coolAndPunctualPlaybackIsLeftAlone() {
        val a = Autopilot()
        assertFalse(a.run(0, 300) { moment(it) }.rest)
        assertTrue(a.notes().isEmpty())
        assertFalse("a phone without heat forecasts", Autopilot().run(0, 60) { moment(it, headroom = null) }.rest)
    }

    // ---- Sharpness and sound
    @Test fun sharpnessFollowsEnlargingAndCompression() {
        val a = Autopilot()
        fun at(w: Int, h: Int, bits: Int) = a.step(moment(0).copy(width = w, height = h, bitrate = bits)).sharpness
        assertTrue(at(640, 360, 0) > at(1280, 720, 0) && at(1280, 720, 0) > at(3840, 2160, 0))
        assertTrue("compression would be brought out", at(1280, 720, 400_000) < at(1280, 720, 6_000_000))
        for (w in listOf(160, 1280, 7680)) assertTrue(at(w, w * 9 / 16, 1) in 0f..0.7f)
        assertEquals(Autopilot.NORMAL_SHARPNESS, a.step(moment(0).copy(screenWidth = 0)).sharpness, 0f)
    }

    @Test fun nightAndLowVolumeEvenOutTheSound() {
        val a = Autopilot()
        val day = a.step(moment(0)).loudness
        assertTrue(a.step(moment(1).copy(hour = 23)).loudness > day)
        assertTrue(a.step(moment(2).copy(volume = 0.1f)).loudness > day)
        val b = Autopilot()
        b.step(moment(0).copy(volume = 0.29f)); b.step(moment(1).copy(volume = 0.35f)); b.step(moment(2).copy(volume = 0.29f))
        assertEquals("no flicker around the limit", 1, b.notes().size)
    }

    // ---- Subtitles
    @Test fun subtitlesForAForeignLanguageOnly() {
        val texts = listOf<Pair<String?, String?>>("en" to "English forced", "en-GB" to "English", "fr" to null)
        assertEquals(1, Autopilot().subtitles(0, "ko", texts, listOf("en-US")))
        assertEquals(2, Autopilot().subtitles(0, "ko", texts, listOf("fr-FR", "en")))
        assertEquals(null, Autopilot().subtitles(0, "fr", texts, listOf("en-US", "fr-MU")))
        assertEquals("unknown sound", null, Autopilot().subtitles(0, "und", texts, listOf("en")))
        assertEquals("nothing to read", null, Autopilot().subtitles(0, "ko", texts, listOf("de")))
    }

    @Test fun unwantedSubtitlesStopComing() {
        val e = Experience(); val texts = listOf<Pair<String?, String?>>("en" to null)
        var shown = 0
        repeat(8) {
            val a = Autopilot(e); a.newVideo()
            if (a.subtitles(0, "ko", texts, listOf("en")) != null) { shown++; a.byHand(Autopilot.Part.SUBTITLES, 1, undoes = true) }
        }
        assertTrue("$shown times", shown in 2..7)
    }

    // ---- Learning
    @Test fun experienceForgivesAfterAWhile() {
        val e = Experience()
        assertTrue(e.worthTrying("x"))
        repeat(3) { e.learn("x", false) }
        assertFalse(e.worthTrying("x"))
        repeat(10) { e.newVideo() }
        assertTrue(e.worthTrying("x"))
        repeat(9) { e.learn("x", true) }
        assertTrue(e.worthTrying("x"))
    }

    @Test fun experienceSurvivesARestartAndDamage() {
        val a = Experience(); repeat(4) { a.learn("Late pictures", it == 0) }; a.learn("Bars", true); a.newVideo()
        val b = Experience(); b.load(a.save())
        assertEquals(a.lessons(), b.lessons()); assertEquals(a.save(), b.save())
        for (bad in listOf("", "x", "a=1", "a=5,2,0", "a=1,2,z", ";;=")) { val c = Experience(); c.load(bad); assertTrue(bad, c.lessons().isEmpty()) }
    }

    // ---- Picture clock
    @Test fun unknownFrameRateIsMeasured() {
        val c = FrameClock(-1f)
        assertEquals(40f, c.frameMs, 0f)
        var changes = 0
        for (i in 0 until 60) if (c.picture(i * 16_667L)) changes++
        assertEquals(1, changes); assertEquals(16.67f, c.frameMs, 0.05f)
    }
    @Test fun aRightClaimStaysAndAWrongOneIsCorrected() {
        val ok = FrameClock(29.97f)
        for (i in 0 until 60) assertFalse(ok.picture((i * 33.3667 * 1000).toLong()))
        val wrong = FrameClock(50f)
        for (i in 0 until 60) wrong.picture(i * 40_000L)
        assertEquals(40f, wrong.frameMs, 0.01f)
    }
    @Test fun seeksAndRoundedTimesDoNotDisturbTheClock() {
        val c = FrameClock(-1f)
        // Matroska rounds to whole milliseconds: 33, 34, 33 ...
        for (i in 0 until 40) c.picture(Math.round(i * 33.333) * 1000L)
        assertEquals(33.3f, c.frameMs, 0.5f)
        val before = c.frameMs
        c.picture(90_000_000); c.picture(10_000_000); c.pause()
        for (i in 0 until 5) c.picture(20_000_000 + i * 100_000L)
        assertEquals(before, c.frameMs, 0f)
    }
}
