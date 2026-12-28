package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesTest {
    private fun v(title: String, folder: String = "TV") = LibraryVideo("content://$folder/$title", title, folder, 2_400_000, 1, 1, 1080)
    private fun e(name: String) = SeriesRules.parse(name)?.let { "${it.show}|${it.season}|${it.number}" }

    @Test fun commonFileNamesAreUnderstood() {
        assertEquals("The Long Road|1|2", e("The.Long.Road.S01E02.1080p.WEB-DL.x264.mkv")); assertEquals("Harbour|3|12", e("Harbour 3x12 - Storm.avi"))
        assertEquals("Harbour|2|5", e("Harbour - Season 2 Episode 5.mp4")); assertEquals("Night Shift|1|7", e("Night_Shift_Ep_07.mp4"))
        assertEquals("Sky Riders|1|9", e("[Group] Sky Riders - 09 [1080p].mkv")); assertEquals("Harbour|1|101", e("harbour s1e101".replaceFirstChar(Char::uppercase)))
        assertEquals("Series|1|3", e("S01E03.mkv"))
    }
    @Test fun filmsAndClipsAreNoEpisodes() {
        for (n in listOf("Blade of Dawn 2017 1080p.mkv", "PXL_20261201_101112.mp4", "Interview 1920x1080.mp4", "Eps.mp4", "Heat - 1995.mkv", "video-3.mp4", "Apollo 13.mkv", "Seven.mkv")) assertNull(n, e(n))
    }
    @Test fun episodesAreOrderedAndSingleOnesStayFilms() {
        val all = listOf(v("Show.S02E01.mkv"), v("show s01e10.mkv"), v("Show.S01E02.mkv"), v("Other.S01E01.mkv"), v("Film.mkv"))
        val s = SeriesRules.group(all).single()
        assertEquals(listOf("S1 E2", "S1 E10", "S2 E1"), s.episodes.map { it.first.label }); assertEquals(listOf(1, 2), s.seasons)
        assertEquals(s, SeriesRules.of(listOf(s), all[1].uri)); assertNull(SeriesRules.of(listOf(s), all[4].uri))
        assertEquals("nameless files of two folders are two shows", 2, SeriesRules.group(listOf(v("S01E01.mkv", "A"), v("S01E02.mkv", "A"), v("S01E01.mkv", "B"), v("S01E02.mkv", "B"))).size)
    }
    @Test fun theNextEpisodeIsTheStartedOneOrTheOneAfterTheLastSeen() {
        val all = (1..4).map { v("Show.S01E0$it.mkv") }; val s = SeriesRules.group(all).single(); val u = all.map { it.uri }
        assertEquals(all[0], SeriesRules.next(s, emptySet(), emptyList())); assertEquals(all[2], SeriesRules.next(s, setOf(u[1]), emptyList()))
        assertEquals(all[1], SeriesRules.next(s, setOf(u[0]), listOf(RecentVideo(u[1], "", 5_000, 9_000)))); assertEquals("an old gap at the end", all[0], SeriesRules.next(s, setOf(u[3]), emptyList()))
        assertNull(SeriesRules.next(s, u.toSet(), emptyList()))
    }
    @Test fun creditsCountAsSeen() {
        assertTrue(SeriesRules.seen(2_300_000, 2_400_000)); assertFalse(SeriesRules.seen(2_000_000, 2_400_000)); assertFalse(SeriesRules.seen(0, 0)); assertFalse(SeriesRules.seen(25_000, 30_000))
    }
    @Test fun openingsAreSearchedInTheSameSeasonOnly() {
        val t = listOf("A.S01E01.mkv", "A.S01E02.mkv", "A.S02E01.mkv", "Film.mkv")
        assertEquals(listOf(1), SeriesRules.neighbours(t, 0)); assertEquals(listOf(0), SeriesRules.neighbours(t, 1)); assertEquals(emptyList<Int>(), SeriesRules.neighbours(t, 2)); assertEquals(emptyList<Int>(), SeriesRules.neighbours(t, 3))
    }
    @Test fun theSkipButtonShowsOnlyDuringTheOpening() {
        var b = IntroBook.add("", "a", 60_000L..90_000L); b = IntroBook.add(b, "b", null)
        val r = IntroBook.find(b, "a")
        assertEquals(90_000L, IntroBook.skipTo(r, 60_000)); assertNull(IntroBook.skipTo(r, 59_000)); assertNull(IntroBook.skipTo(r, 88_000))
        assertTrue("searched, nothing found", IntroBook.find(b, "b")!!.isEmpty()); assertNull(IntroBook.skipTo(IntroBook.find(b, "b"), 0)); assertNull(IntroBook.find(b, "c")); assertNull(IntroBook.find("x\ty\tz", "x"))
        repeat(500) { b = IntroBook.add(b, "k$it", null) }
        assertEquals(IntroBook.LIMIT, b.lines().size)
        assertTrue(videoKey("content://1") != videoKey("content://2") && videoKey("content://1").length == 20)
    }
}

class SceneTest {
    private fun picture(r: Int, g: Int, b: Int, seed: Int) = java.util.Random(seed.toLong()).let { n -> SceneRules.describe(IntArray(64 * 36) { i ->
        fun c(v: Int) = (v + n.nextInt(60) - 30 + i / 64).coerceIn(0, 255)
        (c(r) shl 16) or (c(g) shl 8) or c(b) }, 64, 36) }

    @Test fun placesAreFoundAndCutsWithinThemAreNot() {
        val places = listOf(Triple(40, 60, 120), Triple(200, 160, 90), Triple(30, 30, 30), Triple(90, 160, 70))
        // Four places of five minutes; within each, two speakers alternate in slightly different light.
        val step = SceneRules.step(1_200_000)
        val list = (0 until (1_200_000 / step).toInt()).map { i -> val at = i * step; val p = places[(at / 300_000).toInt()]; val d = if (i % 2 == 0) 12 else -12; at to picture(p.first + d, p.second + d, p.third + d, i) }
        val s = SceneRules.starts(list, 1_200_000)
        assertEquals("$s", 4, s.size); assertEquals(0L, s[0])
        for (i in 1..3) assertTrue("$s", kotlin.math.abs(s[i] - i * 300_000L) <= 2 * step)
    }
    @Test fun oneLongPlaceHasNoScenes() {
        assertEquals(emptyList<Long>(), SceneRules.starts((0 until 200).map { it * 5_000L to picture(90, 90, 90, it) }, 1_000_000)); assertEquals(emptyList<Long>(), SceneRules.starts(emptyList(), 0))
    }
    @Test fun aRestlessFilmStillGetsAShortList() {
        val r = java.util.Random(3); val s = SceneRules.starts((0 until 480).map { it * 15_000L to picture(r.nextInt(255), r.nextInt(255), r.nextInt(255), it) }, 7_200_000)
        assertTrue(s.size <= SceneRules.MOST); assertEquals(s.sorted(), s); for ((a, b) in s.zipWithNext()) assertTrue(b - a >= 75_000)
        for (d in listOf(0L, 60_000L, 7_200_000L, 36_000_000L)) assertTrue(SceneRules.step(d) in 4_000..15_000)
    }
}

class ComfortTest {
    @Test fun brokenConnectionsAreTriedAgainForAWhile() {
        val r = Reconnect(); assertFalse(r.trying)
        val waits = generateSequence { r.next() }.toList()
        assertEquals(waits.sorted(), waits); assertTrue(waits.sum() in 180_000..300_000 && waits[0] < 1000 && r.trying)
        assertNull(r.next()); r.worked(); assertFalse(r.trying); assertEquals(waits[0], r.next())
    }
    @Test fun onlyNetworkTroubleIsTriedAgain() {
        for (c in listOf(2000, 2001, 2002)) { assertTrue(Reconnect.worthIt("https://a/b.mkv", c, null)); assertTrue(Reconnect.worthIt("smb://nas/x/y.mkv", c, null)); assertFalse(Reconnect.worthIt("content://media/1", c, null)) }
        assertTrue(Reconnect.worthIt("https://a/b", 2004, 503)); assertFalse("not there", Reconnect.worthIt("https://a/b", 2004, 404)); assertFalse(Reconnect.worthIt("https://a/b", 2004, null)); assertFalse("a damaged file", Reconnect.worthIt("https://a/b", 3001, null)); assertFalse(Reconnect.worthIt("/x", 2001, null))
    }
    @Test fun zoomKeepsThePointUnderTheFingers() {
        val z = ZoomRules.pinch(Zoom(), 2f, 100f, -50f, 0f, 0f, 1000, 500)
        assertEquals(2f, z.scale, 0f); assertEquals(-100f, z.x, 0.01f); assertEquals(50f, z.y, 0.01f)
        assertEquals("the edge stays outside", 500f, ZoomRules.pinch(z, 1f, 0f, 0f, 9_999f, 0f, 1000, 500).x, 0.01f)
        assertEquals(ZoomRules.MOST, ZoomRules.pinch(z, 100f, 0f, 0f, 0f, 0f, 1000, 500).scale, 0f)
        val back = ZoomRules.settle(ZoomRules.pinch(z, 0.51f, 0f, 0f, 0f, 0f, 1000, 500)); assertEquals(Zoom(), back); assertFalse(back.on)
        assertEquals(z, ZoomRules.pinch(z, Float.NaN, 0f, 0f, 0f, 0f, 1000, 500))
    }
    @Test fun steppingNeverSkipsOrRepeatsAPicture() {
        for (fps in listOf(23.976f, 25f, 29.97f, 59.94f)) {
            // Times of the pictures as the player knows them, and its rule: the first one at or after the wanted time.
            val times = (0..2000).map { Math.round(it * 1_000_000.0 / fps) }
            fun shown(ms: Long) = times.indexOfFirst { it >= ms * 1000 }
            var n = 300
            for (i in 1..400) { val k = shown(FrameStep.target(times[n], fps, true)); assertEquals("$fps forward $i", n + 1, k); n = k }
            for (i in 1..600) { val k = shown(FrameStep.target(times[n], fps, false)); assertEquals("$fps back $i", n - 1, k); n = k }
        }
        assertEquals(0L, FrameStep.target(10_000, 25f, false)); assertEquals("unknown speed", 940L, FrameStep.target(1_000_000, 0f, false))
    }
    @Test fun sharedTextsGiveTheirVideoAddress() {
        assertEquals("https://a.org/x.mp4", SharedText.link("Look at https://site.org/page and https://a.org/x.mp4!")); assertEquals("https://site.org/watch?v=1", SharedText.link("Film (https://site.org/watch?v=1)"))
        assertNull(SharedText.link("no address")); assertNull(SharedText.link(null)); assertNull(SharedText.link("file:///data/data/com.aidx.app/files/x"))
    }
}

class SubtitleRulesTest {
    @Test fun fileNamesBecomeQuestions() {
        assertEquals(SubtitleRules.Question("Blade of Dawn", null, null, 2017), SubtitleRules.ask("Blade.of.Dawn.2017.2160p.WEB-DL.x265.mkv")); assertEquals(SubtitleRules.Question("Quiet Harbour", null, null, null), SubtitleRules.ask("Quiet Harbour 1080p BluRay.mp4"))
        assertEquals(SubtitleRules.Question("The Long Road", 1, 2, null), SubtitleRules.ask("The.Long.Road.S01E02.720p.mkv")); assertEquals("a year as the title", "2012", SubtitleRules.ask("2012.mkv").title)
    }
    @Test fun theAddressIsSortedAndSafe() {
        val u = SubtitleRules.url(SubtitleRules.Question("Tom & Ann", 1, 2, null), listOf("FR", "en"), "00ff")
        assertTrue(u, u.endsWith("/subtitles?episode_number=2&languages=en%2Cfr&moviehash=00ff&query=tom+%26+ann&season_number=1"))
    }
    @Test fun theFingerprintMatchesTheDescription() {
        assertEquals("0000000000020000", SubtitleRules.hash(131_072, ByteArray(65_536), ByteArray(65_536)))
        assertEquals("0000000000020001", SubtitleRules.hash(131_072, ByteArray(65_536).also { it[8] = 1 }, ByteArray(65_536))); assertEquals("a number too large wraps", "000000000001ffff", SubtitleRules.hash(131_072, ByteArray(65_536) { if (it < 8) -1 else 0 }, ByteArray(65_536)))
        assertNull(SubtitleRules.hash(100, ByteArray(0), ByteArray(0)))
    }
    @Test fun theBestMatchComesFirst() {
        fun f(id: Long, exact: Boolean, machine: Boolean, n: Int) = FoundSubtitle(id, "en", "", n, exact, machine, false)
        assertEquals(listOf(3L, 2L, 1L), SubtitleRules.order(listOf(f(1, false, true, 999), f(2, false, false, 5), f(3, true, false, 1))).map { it.id })
        assertTrue(SubtitleRules.problem(406).contains("used up") && SubtitleRules.problem(401).contains("key") && SubtitleRules.problem(503).contains("not available"))
    }
}
