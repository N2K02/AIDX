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
        assertEquals(2, homeSourceColumns(360f, 1f))
        assertEquals(2, homeSourceColumns(679f, 1f))
        assertEquals(4, homeSourceColumns(680f, 1f))
        assertEquals(2, homeSourceColumns(800f, 1.3f))
        assertEquals(1, homeSourceColumns(800f, 1.6f))
        assertEquals(2, homeSourceColumns(319f, 1f, compact = true))
        assertEquals(4, homeSourceColumns(320f, 1f, compact = true))
        assertEquals(4, homeSourceColumns(360f, 1f, compact = true))
        assertEquals(2, homeSourceColumns(360f, 1.3f, compact = true))
        assertEquals(1, homeSourceColumns(360f, 1.6f, compact = true))
    }

    @Test fun homeKeepsActionsVisibleAndSecondarySectionsFolded() {
        val path = "app/src/main/java/com/aidx/app/HomePage.kt"
        val home = listOf(File(path), File("../$path")).first { it.isFile }.readText()
        assertTrue(home.indexOf("item(key = \"sources\"") in 0 until home.indexOf("item(key = \"hero\""))
        for (flag in listOf("recentExpanded", "seriesExpanded", "filtersExpanded")) {
            assertTrue(home.contains("var $flag by rememberSaveable { mutableStateOf(false) }"))
            assertTrue(home.contains("&& $flag) item("))
        }
        assertTrue(home.contains("val compactLibrary = playlist != null || music"))
        assertTrue(home.contains("if (!compactLibrary) HomeSectionTitle"))
        assertTrue(home.contains("guarded { wantsLink.value = true }"))
        assertTrue(home.contains("if (!allowed && !music && playlist == null)"))
        for (label in listOf("File", "Link", "Network", "Private", "Videos", "Music", "Playlists", "Playlist actions", "Refresh", "Edit", "Save as file", "Favourites")) {
            assertTrue(label, home.contains("\"$label\""))
        }
    }
}
