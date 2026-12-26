package com.aidx.app

import android.content.Context
import com.aidx.engine.DecoderOrder
import com.aidx.engine.EnhanceMode

internal inline fun <reified T : Enum<T>> parseEnum(name: String?, default: T): T =
    enumValues<T>().firstOrNull { it.name == name } ?: default

internal class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aidx_settings", Context.MODE_PRIVATE)

    var order: DecoderOrder
        get() = parseEnum(prefs.getString("order", null), DecoderOrder.AIDX_FIRST)
        set(v) = prefs.edit().putString("order", v.name).apply()
    var enhance: EnhanceMode
        get() = parseEnum(prefs.getString("enhance", null), EnhanceMode.AUTO)
        set(v) = prefs.edit().putString("enhance", v.name).apply()
    var autoSwitch: Boolean
        get() = prefs.getBoolean("autoSwitch", true)
        set(v) = prefs.edit().putBoolean("autoSwitch", v).apply()
    var showStats: Boolean
        get() = prefs.getBoolean("showStats", true)
        set(v) = prefs.edit().putBoolean("showStats", v).apply()
}
