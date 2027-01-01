package com.aidx.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeLayoutTest {
    @Test fun shortcutsAdaptToWidthAndFontScale() {
        assertEquals(1, homeSourceColumns(260f, 1f))
        assertEquals(1, homeSourceColumns(279f, 1f))
        assertEquals(2, homeSourceColumns(280f, 1f))
        assertEquals(2, homeSourceColumns(319f, 1f))
        assertEquals(4, homeSourceColumns(320f, 1f))
        assertEquals(4, homeSourceColumns(360f, 1f))
        assertEquals(4, homeSourceColumns(680f, 1f))
        assertEquals(2, homeSourceColumns(800f, 1.3f))
        assertEquals(1, homeSourceColumns(800f, 1.6f))
    }

    @Test fun homePrioritizesPlaybackAndKeepsSecondarySectionsFolded() {
        val path = "app/src/main/java/com/aidx/app/HomePage.kt"
        val home = listOf(File(path), File("../$path")).first { it.isFile }.readText()
        val hero = home.indexOf("item(key = \"hero\"")
        val actions = home.indexOf("item(key = \"sources\"")
        val library = home.indexOf("item(key = \"library_modes\"")
        assertTrue(hero >= 0 && hero < actions && actions < library)
        assertTrue(home.contains("val videosFirst = !music && playlist == null"))
        assertTrue(home.contains("val compactLibrary = playlist != null || music"))
        for (flag in listOf("recentExpanded", "seriesExpanded", "filtersExpanded")) {
            assertTrue(home.contains("var $flag by rememberSaveable { mutableStateOf(false) }"))
            assertTrue(home.contains("&& $flag) item("))
        }
        assertTrue(home.contains("if (recentExpanded) seriesExpanded = false"))
        assertTrue(home.contains("if (seriesExpanded) recentExpanded = false"))
        assertTrue(home.contains("guarded { wantsLink.value = true }"))
        assertTrue(home.contains("if (!allowed && !music && playlist == null)"))
        for (label in listOf("File", "Link", "Network", "Private", "Videos", "Music", "Playlists", "Playlist actions", "Refresh", "Edit", "Save as file", "Favourites", "Resume playback")) {
            assertTrue(label, home.contains("\"$label\""))
        }
    }
}
