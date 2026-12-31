package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoresTest {
    /** A pretend phone: every placement needs [cost] milliseconds a picture. Returns the last placement. */
    private fun watch(c: CoreChooser, ticks: Int, thermal: Int = 0, heavy: Boolean = true, cost: (Placement) -> Float): Placement {
        repeat(ticks) { c.update(heavy, cost(c.placement), 1f, thermal) }
        return c.placement
    }

    @Test fun findsTheFastestPlacementWhateverItIs() {
        for (best in Placement.entries) {
            val c = CoreChooser(5)
            watch(c, 60) { if (it == best) 20f else 45f }
            var there = 0
            repeat(400) { c.update(true, if (c.placement == best) 20f else 45f, 1f, 0); if (c.placement == best) there++ }
            assertTrue("$best used $there of 400 times", there > 300)
        }
    }

    @Test fun aChangedPhoneChangesTheAnswer() {
        val c = CoreChooser(5)
        watch(c, 60) { if (it == Placement.ALL_FAST) 20f else 30f }
        assertEquals(Placement.ALL_FAST, c.placement)
        var elsewhere = 0
        repeat(400) { c.update(true, if (c.placement == Placement.ALL_FAST) 60f else 30f, 1f, 0); if (c.placement != Placement.ALL_FAST) elsewhere++ }
        assertTrue("left the busy cores $elsewhere of 400 times", elsewhere > 250)
    }

    @Test fun lightVideosAndHotPhonesLeaveItToAndroid() {
        assertEquals(Placement.ANYWHERE, watch(CoreChooser(5), 100, heavy = false) { 5f })
        val c = CoreChooser(5)
        watch(c, 60) { if (it == Placement.ALL_FAST) 20f else 45f }
        assertEquals(Placement.ANYWHERE, watch(c, 1, thermal = 3) { 20f })
        assertEquals("no fast cores known", Placement.ANYWHERE, watch(CoreChooser(0), 100) { 50f })
    }

    @Test fun needingFewerThreadsOnFastCoresDoesNotSendItBack() {
        val c = CoreChooser(5)
        watch(c, 60) { if (it == Placement.ALL_FAST) 20f else 45f }
        assertEquals(Placement.ALL_FAST, watch(c, 10, heavy = false) { if (it == Placement.ALL_FAST) 20f else 45f })
    }

    @Test fun oneBusyMomentIsNotAHeavyVideo() {
        val c = CoreChooser(5)
        repeat(20) { c.update(it % 4 == 0, 30f, 1f, 0) }
        assertEquals(Placement.ANYWHERE, c.placement)
    }

    @Test fun heavyPicturesAreNotBlamedOnTheCores() {
        val c = CoreChooser(5)
        // The scene gets three times heavier exactly while the best placement is measured.
        repeat(80) { val w = if (c.placement == Placement.ALL_FAST) 3f else 1f; c.update(true, (if (c.placement == Placement.ALL_FAST) 20f else 45f) * w, w, 0) }
        assertEquals(Placement.ALL_FAST, c.placement)
    }

    @Test fun androidIsAskedForMoreSpeedWhenPicturesRunOut() {
        val empty = Pace.targetMs(33f, 1, 20, 0); val half = Pace.targetMs(33f, 10, 20, 0); val full = Pace.targetMs(33f, 19, 20, 0)
        assertTrue(empty < half && half < full && full < 33f)
        assertTrue("a hot phone is not pushed", Pace.targetMs(33f, 1, 20, 3) > full)
    }

    @Test fun theStoreFitsInMemory() {
        assertEquals(20, Pace.store(1920, 1080, false))
        assertEquals(12, Pace.store(1920, 1080, true))
        assertEquals(8, Pace.store(3840, 2160, true))
        assertEquals(10, Pace.store(0, 0, false))
    }

    @Test fun aNewVideoStartsWithWhatEarlierOnesTaught() {
        val book = CostBook()
        assertNull(book.expect(4, 1920, 1080, 60_000f))
        repeat(40) { book.learn(4, 1920, 1080, 60_000f, 90f); book.learn(4, 1280, 720, 30_000f, 40f) }
        assertEquals(90f, book.expect(4, 1920, 1080, 60_000f)!!, 9f)
        assertTrue("4K costs more", book.expect(4, 3840, 2160, 200_000f)!! > 200f)
        assertNull("other formats are still unknown", book.expect(0, 1920, 1080, 60_000f))
        assertEquals(4, CostBook.threads(90f, 33.3f, 7))
        assertEquals(7, CostBook.threads(400f, 33.3f, 7))
    }

    @Test fun whatWasLearnedSurvivesARestart() {
        val book = CostBook().apply { repeat(10) { learn(4, 1920, 1080, 60_000f, 90f); learn(2, 1920, 1080, 60_000f, 50f) } }
        val again = CostBook().apply { load(book.save()) }
        assertEquals(book.expect(4, 1920, 1080, 50_000f)!!, again.expect(4, 1920, 1080, 50_000f)!!, 0.01f)
        assertTrue(again.expect(2, 1920, 1080, 50_000f) != null)
        again.load("rubbish;4=1,2;;")
        assertNull(again.expect(4, 1920, 1080, 50_000f))
    }

    @Test fun moreThreadsAreNoCureForSlowReading() {
        val e = Effort(4, 7, 33f)
        repeat(Effort.FULL_BEFORE_EASE + 1) { e.update(0, 20, 6, 60f, 0, stuck = true) }
        assertEquals(4, e.threads)
        assertEquals(1, e.ease)
        assertTrue(e.reason.contains("read"))
    }

    @Test fun theSpeedTestJudgesAgainstTheVideo() {
        fun r(fast: Float, damaged: Int = 0) = SpeedResult(1920, 1080, 30f, 20f, fast, damaged).verdict
        assertEquals(SpeedResult.Verdict.SMOOTH, r(60f))
        assertEquals(SpeedResult.Verdict.TIGHT, r(32f))
        assertEquals(SpeedResult.Verdict.SLOW, r(25f))
        assertEquals(SpeedResult.Verdict.WRONG, r(90f, 1))
        assertEquals(60f, SpeedClips.rate(List(61) { it * 1_000_000L / 60 }.shuffled(java.util.Random(1))), 0.1f)
        assertEquals(30f, SpeedClips.rate(listOf(5L)), 0f)
    }

    @Test fun theSpeedTestCoversEveryFormat() {
        val names = SpeedClips.all.joinToString { it.name }
        for (format in listOf("H.264", "H.265", "VP9", "AV1", "WebM", "720p", "1080p", "4K", "60")) assertTrue(format, names.contains(format))
        assertTrue(SpeedClips.all.all { it.url.startsWith("https://") })
        assertFalse(SpeedClips.all.map { it.url }.let { it.size != it.toSet().size })
    }
}
