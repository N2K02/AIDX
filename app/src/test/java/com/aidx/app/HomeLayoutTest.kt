package com.aidx.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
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

    @Test fun eachLibraryModeKeepsItsOwnLayout() {
        assertTrue(libraryUsesList(true, false, false, false, true))
        assertTrue(libraryUsesList(false, true, false, true, false))
        assertEquals(false, libraryUsesList(false, false, false, true, true))
        assertEquals(false, libraryUsesList(true, true, true, true, false))
        assertEquals("1 entry", libraryCount(1, "entry"))
        assertEquals("2 entries", libraryCount(2, "entry"))
        assertEquals("0 videos", libraryCount(0, "video"))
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
        for (flag in listOf("recentExpanded", "seriesExpanded")) {
            assertTrue(home.contains("var $flag by rememberSaveable { mutableStateOf(false) }"))
            assertTrue(home.contains("&& $flag) {"))
        }
        assertTrue(home.contains("LibraryModeSelector(selected, labels)"))
        assertTrue(home.contains("selectableGroup()"))
        assertEquals(144, LIBRARY_GRID_MIN_DP)
        assertTrue(home.contains("GridCells.Adaptive(LIBRARY_GRID_MIN_DP.dp)"))
        val header = home.substringAfter("item(key = \"library_modes\"").substringBefore("// A list from the web")
        assertTrue(header.indexOf("LibraryModeSelector") < header.indexOf("OutlinedTextField"))
        assertTrue(header.contains("LibraryFilter(\"Favourites\""))
        assertTrue(header.contains("AidxChoiceField(\"Channel group\""))
        assertFalse(home.contains("LazyRow("))
        assertTrue(home.contains("MediaListRow(context, v, music"))
        assertTrue(home.contains("if (recentExpanded) seriesExpanded = false"))
        assertTrue(home.contains("if (seriesExpanded) recentExpanded = false"))
        assertTrue(home.contains("guarded { wantsLink.value = true }"))
        assertTrue(home.contains("if (!allowed && !music && playlist == null)"))
        for (label in listOf("File", "Link", "Network", "Private", "Videos", "Music", "Playlists", "Playlist actions", "Refresh", "Edit", "Save as file", "Favourites", "Resume playback")) {
            assertTrue(label, home.contains("\"$label\""))
        }
    }
}
