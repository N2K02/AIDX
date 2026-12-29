package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerRulesTest {
    private fun drag(x: Float, dx: Float, dy: Float, y: Float = 500f) = GestureRules.classify(x, y, dx, dy, 2000, 1000, 30f)

    @Test fun swipesAreToldApart() {
        assertEquals(DragKind.SEEK, drag(100f, 80f, 20f))
        assertEquals(DragKind.BRIGHTNESS, drag(100f, 5f, -60f))
        assertEquals(DragKind.VOLUME, drag(1900f, 5f, 60f))
        assertNull(drag(100f, 10f, 10f))
        assertNull(drag(100f, 0f, 200f, y = 10f)) // system bar swipe
        assertNull(drag(100f, 0f, -200f, y = 990f))
    }

    @Test fun levelsAndSeeksStayInRange() {
        assertEquals(1f, GestureRules.level(0.9f, -900f, 1000), 0f)
        assertEquals(0f, GestureRules.level(0.1f, 900f, 1000), 0f)
        assertEquals(55_000L, GestureRules.seekTarget(10_000, 1000f, 2000, 100_000))
        assertEquals(100_000L, GestureRules.seekTarget(90_000, 1000f, 2000, 100_000))
        assertEquals(0L, GestureRules.seekTarget(10_000, -1000f, 2000, 0))
    }

    @Test fun doubleTapZones() {
        assertEquals(-1, GestureRules.doubleTap(10f, 900))
        assertEquals(0, GestureRules.doubleTap(450f, 900))
        assertEquals(1, GestureRules.doubleTap(890f, 900))
    }

    @Test fun pipShapeIsAlwaysAcceptedByAndroid() {
        assertEquals(16 to 9, PipRules.shape(0, 0, 1f))
        assertEquals(1777 to 1000, PipRules.shape(1920, 1080, 1f))
        assertEquals(2380 to 1000, PipRules.shape(4000, 1000, 1f))
        assertEquals(420 to 1000, PipRules.shape(100, 1000, 1f))
    }

    @Test fun pipOnlyStartsWhilePlayingAndUnlocked() {
        assertTrue(PipRules.autoEnter(true, true, false))
        assertFalse(PipRules.autoEnter(true, false, false))
        assertFalse(PipRules.autoEnter(true, true, true))
        assertFalse(PipRules.autoEnter(false, true, false))
    }

    @Test fun abRepeatCycle() {
        val r = AbRepeat()
        assertNull(r.jump(5_000))
        r.press(10_000)
        assertNull(r.jump(50_000))
        r.press(20_000)
        assertEquals(10_000L, r.jump(20_100))
        assertEquals(10_000L, r.jump(1_000))
        assertNull(r.jump(15_000))
        r.press(15_000)
        assertNull(r.a)
        r.press(10_000); r.press(9_000)
        assertEquals(9_000L, r.a)
        assertNull(r.b)
    }

    @Test fun sleepTimerFiresOnce() {
        val t = SleepTimer()
        assertFalse(t.fired(0))
        t.start(1_000, 15)
        assertEquals(15, t.minutesLeft(1_000))
        assertFalse(t.fired(900_000))
        assertTrue(t.fired(901_000))
        assertFalse(t.fired(902_000))
        t.start(0, 15); t.start(0, 0)
        assertNull(t.minutesLeft(0))
    }

    @Test fun subtitleTypes() {
        assertEquals("application/x-subrip", SubtitleFiles.mimeOf("Film.EN.SRT"))
        assertEquals("text/x-ssa", SubtitleFiles.mimeOf("a.ass"))
        assertNull(SubtitleFiles.mimeOf("film.mp4"))
        assertNull(SubtitleFiles.mimeOf("srt"))
    }

    @Test fun links() {
        assertEquals("https://example.com/a.m3u8", StreamLink.parse(" example.com/a.m3u8 "))
        assertEquals("rtsp://10.0.0.2:554/x", StreamLink.parse("rtsp://10.0.0.2:554/x"))
        assertNull(StreamLink.parse("file:///sdcard/a.mp4"))
        assertNull(StreamLink.parse("javascript://a.b"))
        assertNull(StreamLink.parse("hello world"))
        assertNull(StreamLink.parse("hello"))
        assertEquals("a.mp4", StreamLink.title("https://x.org/v/a.mp4?t=1"))
        assertEquals("x.org", StreamLink.title("https://x.org/"))
    }

    @Test fun clockText() {
        assertEquals("01:05", TimeText.clock(65_000))
        assertEquals("1:00:01", TimeText.clock(3_601_000))
        assertEquals("-00:10", TimeText.signed(-10_000))
    }

    @Test fun boostIsLimitedToSixDecibels() {
        assertEquals(0, AudioEffects.boostMillibels(0))
        assertEquals(602, AudioEffects.boostMillibels(100))
        assertEquals(602, AudioEffects.boostMillibels(900))
    }

    @Test fun aspectCycles() { var a = Aspect.FIT; repeat(Aspect.entries.size) { a = a.next() }; assertEquals(Aspect.FIT, a); assertEquals(16 / 9f, Aspect.WIDE.ratio!!, 0f) }

    @Test fun leavingWhileItLoadsDoesNotStopIt() {
        val idle = 1; val loads = 2; val ready = 3; val ended = 4
        assertTrue(LeaveRules.underway(true, loads, false))
        assertTrue(LeaveRules.underway(true, ready, false))
        assertTrue("the connection is being made again", LeaveRules.underway(true, idle, true))
        assertFalse("paused while it loads", LeaveRules.underway(false, loads, false))
        assertFalse(LeaveRules.underway(false, idle, true))
        assertFalse("failed for good", LeaveRules.underway(true, idle, false))
        assertFalse(LeaveRules.underway(true, ended, false))
    }
}
