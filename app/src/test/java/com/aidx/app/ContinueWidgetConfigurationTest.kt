package com.aidx.app

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The framework RemoteViews inflater resolves shared qualified colors on every recreation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = android.app.Application::class)
class ContinueWidgetConfigurationTest {
    private fun contrast(a: Int, b: Int): Float {
        val x = Color.valueOf(a).luminance()
        val y = Color.valueOf(b).luminance()
        return (maxOf(x, y) + .05f) / (minOf(x, y) + .05f)
    }

    @Test fun launcherReinflationUsesCurrentModeAndReadableColors() {
        val app = RuntimeEnvironment.getApplication()
        val widget = RemoteViews(app.packageName, R.layout.widget_continue)
        // Reapply the same widget description after a configuration change.
        val colors = listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES,
            Configuration.UI_MODE_NIGHT_NO).map { mode ->
            val config = Configuration(app.resources.configuration)
            config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            val context = app.createConfigurationContext(config)
            val root = widget.apply(context, FrameLayout(context))
            val bg = (root.background as GradientDrawable).color!!.defaultColor
            assertEquals(context.getColor(R.color.widget_back), bg)
            val title = root.findViewById<TextView>(R.id.widget_title).currentTextColor
            val label = root.findViewById<TextView>(R.id.widget_label).currentTextColor
            assertEquals(context.getColor(R.color.widget_ink), title)
            assertEquals(context.getColor(R.color.widget_dim), label)
            assertTrue(contrast(title, bg) >= 4.5f)
            assertTrue(contrast(label, bg) >= 4.5f)
            bg
        }
        assertNotEquals(colors[0], colors[1])
        assertEquals(colors[0], colors[2])
    }
}
