package com.aidx.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** The launcher inflates RemoteViews with framework views, not AppCompat widgets. */
class ContinueWidgetResourceTest {
    private val resources = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val appNs = "http://schemas.android.com/apk/res-auto"

    private fun xml(path: String): Element = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File(resources, path)).documentElement

    @Test fun continueIconKeepsItsShapeAndDayNightWidgetInkWithoutAnAppCompatTint() {
        val layout = xml("layout/widget_continue.xml")
        val image = layout.getElementsByTagName("ImageView").item(0) as Element
        assertEquals("@drawable/ic_widget_play", image.getAttributeNS(androidNs, "src"))
        assertFalse(image.hasAttributeNS(androidNs, "tint"))
        assertFalse(image.hasAttributeNS(appNs, "tint"))

        val icon = xml("drawable/ic_widget_play.xml")
        val original = xml("drawable/ic_play.xml")
        assertEquals("vector", icon.tagName)
        for (attribute in listOf("width", "height", "viewportWidth", "viewportHeight")) {
            assertEquals(original.getAttributeNS(androidNs, attribute), icon.getAttributeNS(androidNs, attribute))
        }
        val path = icon.getElementsByTagName("path").item(0) as Element
        val originalPath = original.getElementsByTagName("path").item(0) as Element
        assertEquals(originalPath.getAttributeNS(androidNs, "pathData"), path.getAttributeNS(androidNs, "pathData"))
        assertEquals("@color/widget_accent", path.getAttributeNS(androidNs, "fillColor"))

        fun palette(file: String, role: String): String {
            val colors = xml(file).getElementsByTagName("color")
            val match = (0 until colors.length).map { colors.item(it) as Element }
                .single { it.getAttribute("name") == role }
            return match.textContent.trim()
        }
        for (configuration in listOf("values", "values-night")) {
            val file = "$configuration/colors.xml"
            // Launcher resolves the shared qualified resources on (re)inflation.
            assertEquals("@color/n2k02_surface_container_low", palette(file, "widget_back"))
            assertEquals("@color/n2k02_on_surface", palette(file, "widget_ink"))
            assertEquals("@color/n2k02_on_surface_variant", palette(file, "widget_dim"))
            assertEquals("@color/n2k02_control_accent", palette(file, "widget_accent"))
        }
    }
}
