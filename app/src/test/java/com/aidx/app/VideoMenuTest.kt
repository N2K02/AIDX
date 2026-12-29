package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoMenuTest {
    private val phone = "content://media/external/video/media/7"

    @Test fun onlyWhatWorksIsOffered() {
        val all = VideoMenuRules.actions(phone, stored = true, recent = true, started = true, sdk = 37, listed = true, selectable = true)
        assertEquals(VideoAction.entries.toList(), all)
        val old = VideoMenuRules.actions(phone, stored = true, recent = false, started = false, sdk = 28)
        assertTrue(VideoAction.SHARE in old && VideoAction.DETAILS in old)
        assertFalse(VideoAction.BIN in old || VideoAction.RENAME in old || VideoAction.FORGET in old || VideoAction.START in old)
        val picked = VideoMenuRules.actions("content://com.android.providers.media.documents/document/video%3A7", stored = false, recent = true, started = false, sdk = 37)
        assertFalse("not AIDX's to change", VideoAction.BIN in picked || VideoAction.PRIVATE in picked || VideoAction.RENAME in picked)
        val home = VideoMenuRules.actions("smb://user:secret@nas/film.mkv", stored = false, recent = true, started = false, sdk = 37)
        assertFalse("never passes a password on", VideoAction.SHARE in home || VideoAction.OTHER_APP in home)
        assertTrue(VideoAction.SHARE in VideoMenuRules.actions("https://example.org/a.mp4", false, true, false, 37))
    }

    @Test fun labelsSayWhatWillHappen() {
        assertEquals("Remove from favourites", VideoMenuRules.label(VideoAction.FAVOURITE, favourite = true, watched = false))
        assertEquals("Add to favourites", VideoMenuRules.label(VideoAction.FAVOURITE, favourite = false, watched = true))
        assertEquals("Mark as not watched", VideoMenuRules.label(VideoAction.WATCHED, favourite = false, watched = true))
    }

    @Test fun renamingKeepsTheEndingAndRefusesBadNames() {
        assertEquals("Dog.mp4", VideoMenuRules.rename("39948.mp4", " Dog "))
        assertEquals("Dog.mp4", VideoMenuRules.rename("39948.mp4", "Dog.mp4"))
        assertEquals("S01.E02.mkv", VideoMenuRules.rename("a.mkv", "S01.E02"))
        for (bad in listOf("", "  ", "...", "a/b", "a:b", "a\nb", "x".repeat(300))) assertNull(bad, VideoMenuRules.rename("39948.mp4", bad))
        assertEquals("39948", VideoMenuRules.stem("39948.mp4")); assertEquals("Holiday", VideoMenuRules.stem("Holiday"))
    }

    @Test fun detailsLeaveOutWhatIsNotKnown() {
        val f = VideoFacts("39948.mp4", "Movies/", 2_780_677, 15_052, 1_798_000_000, "MP4", 850, 478, turned = true, videoMime = "video/avc", fps = 30f, sounds = listOf(VideoFacts.Sound("audio/mp4a-latm", 2, 48_000, "English")))
        val rows = VideoMenuRules.rows(f) { "date $it" }.toMap()
        assertEquals("478 × 850 · H.264 · 30 per second", rows["Picture"])
        assertEquals("AAC · stereo · 48 kHz · English", rows["Sound"])
        assertEquals("2.8 MB · 1.5 Mbit/s", rows["Size"]); assertEquals("00:15", rows["Length"]); assertEquals("date 1798000000", rows["Added"])
        assertEquals(listOf("Name"), VideoMenuRules.rows(VideoFacts("x")) { "" }.map { it.first })
        assertEquals("none", VideoMenuRules.rows(VideoFacts("x", videoMime = "video/hevc", transfer = 6)) { "" }.toMap()["Sound"])
    }
}
