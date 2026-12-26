package com.aidx.app

import android.content.Context
import com.aidx.engine.DecoderOrder
import com.aidx.engine.EnhanceMode
import com.aidx.engine.Goal
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

internal inline fun <reified T : Enum<T>> parseEnum(name: String?, default: T): T =
    enumValues<T>().firstOrNull { it.name == name } ?: default

internal class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aidx_settings", Context.MODE_PRIVATE)

    var order: DecoderOrder
        get() = prefs.getString("order2", null)?.let { parseEnum(it, DecoderOrder.MIX) }
            // Before the mix existed "AIDX first" was the default, so it was not always a choice.
            ?: parseEnum(prefs.getString("order", null), DecoderOrder.MIX).let { if (it == DecoderOrder.AIDX_FIRST) DecoderOrder.MIX else it }
        set(v) = prefs.edit().putString("order2", v.name).apply()
    /** Which kinds of video AIDX can keep up with on this phone. */
    var mix: String
        get() = prefs.getString("mix2", null).orEmpty()
        set(v) = prefs.edit().putString("mix2", v).apply()
    /** Figures of the last few playbacks for finding problems. No names, no addresses. */
    var plays: String
        get() = prefs.getString("plays", null).orEmpty()
        set(v) = prefs.edit().putString("plays", v).apply()
    var goal: Goal
        get() = parseEnum(prefs.getString("goal", null), Goal.BALANCED)
        set(v) = prefs.edit().putString("goal", v.name).apply()
    /** What a picture of each format costs on this phone. The 2: measured since AV1 runs on dav1d. */
    var costs: String
        get() = prefs.getString("costs2", null).orEmpty()
        set(v) = prefs.edit().putString("costs2", v).apply()
    /** What the brain learned on this phone. Empty means nothing yet. */
    var brain: String
        get() = prefs.getString("brain", null).orEmpty()
        set(v) = prefs.edit().putString("brain", v).apply()
    /** How the user likes colours, learned from corrections made on top of AI colour. */
    var taste: String
        get() = prefs.getString("taste", null).orEmpty()
        set(v) = prefs.edit().putString("taste", v).apply()
    /** Lets AIDX decide everything by itself while a video plays. */
    var autopilot by flag("autopilot", true)
    /** Which of its decisions helped on this phone. */
    var experience: String
        get() = prefs.getString("experience", null).orEmpty()
        set(v) = prefs.edit().putString("experience", v).apply()
    var aiColour by flag("aiColour", true)
    var enhance: EnhanceMode
        get() = parseEnum(prefs.getString("enhance", null), EnhanceMode.AUTO)
        set(v) = prefs.edit().putString("enhance", v.name).apply()
    var showStats: Boolean
        get() = prefs.getBoolean("showFigures", false)
        set(v) = prefs.edit().putBoolean("showFigures", v).apply()
    var pip by flag("pip", true)
    var background by flag("background", false)
    var gestures by flag("gestures", true)
    var resume by flag("resume", true)
    var autoNext by flag("autoNext", true)
    var ambient by flag("ambient", true)
    var batteryPlan by flag("batteryPlan", true)
    var speech by flag("speech", false)
    var translate by flag("translate", false)
    var model: SpeechModel
        get() = parseEnum(prefs.getString("model", null), SpeechModel.BALANCED)
        set(v) = prefs.edit().putString("model", v.name).apply()
    var preset: Int
        get() = prefs.getInt("preset", -1)
        set(v) = prefs.edit().putInt("preset", v).apply()
    var subtitlePercent: Int
        get() = prefs.getInt("subtitlePercent", 100)
        set(v) = prefs.edit().putInt("subtitlePercent", v).apply()

    private fun flag(name: String, default: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = prefs.getBoolean(name, default)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) = prefs.edit().putBoolean(name, value).apply()
    }
}
