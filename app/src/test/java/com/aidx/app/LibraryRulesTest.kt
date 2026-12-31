package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryRulesTest {
    private val a = LibraryVideo("u:a", "Beach Holiday.mp4", "Camera", 60_000, 5_000_000, 10, 1080)
    private val b = LibraryVideo("u:b", "action film.mkv", "Movies", 7_200_000, 900_000_000, 5, 0)
    private val c = LibraryVideo("u:c", "Beach film.mp4", "Movies", 0, 0, 20, 720)
    private val all = listOf(a, b, c)
    private fun view(folder: String? = null, q: String = "", s: LibrarySort = LibrarySort.NEWEST) = LibraryRules.view(all, folder, q, s).map { it.uri }

    @Test fun sorting() {
        assertEquals(listOf("u:c", "u:a", "u:b"), view())
        assertEquals(listOf("u:b", "u:c", "u:a"), view(s = LibrarySort.NAME))
        assertEquals("u:b", view(s = LibrarySort.LONGEST).first())
        assertEquals("u:b", view(s = LibrarySort.LARGEST).first())
    }

    @Test fun searchAndFolders() {
        assertEquals(listOf("u:c"), view(q = "film beach"))
        assertEquals(listOf("u:a"), view(folder = "Camera"))
        assertEquals(listOf("Camera", "Movies"), LibraryRules.folders(all))
    }

    @Test fun detailSkipsUnknownValues() {
        assertEquals("01:00 · 1080p · 5 MB", LibraryRules.detail(a))
        assertEquals("720p", LibraryRules.detail(c))
    }

    @Test fun queueIsUsedOnceAndOnlyForItsOwnVideos() {
        val list = listOf(RecentVideo("u:a", "A"), RecentVideo("u:b", "B"))
        PlayQueue.set(list)
        assertNull(PlayQueue.take("u:other"))
        assertEquals(list to 1, PlayQueue.take("u:b"))
        assertNull(PlayQueue.take("u:b"))
    }
}
