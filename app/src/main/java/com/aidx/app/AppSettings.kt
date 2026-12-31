package com.aidx.app

import android.content.Context
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

internal inline fun <reified T : Enum<T>> parseEnum(name: String?, default: T): T =
    enumValues<T>().firstOrNull { it.name == name } ?: default

internal class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aidx_settings", Context.MODE_PRIVATE)

    /** Which kinds of video AIDX can keep up with on this phone. */
    var mix: String
        get() = prefs.getString("mix2", null).orEmpty()
        set(v) = prefs.edit().putString("mix2", v).apply()
    /** Figures of the last few playbacks for finding problems. No names, no addresses. */
    var plays: String
        get() = prefs.getString("plays", null).orEmpty()
        set(v) = prefs.edit().putString("plays", v).apply()
    /** What the GPU manages on top of the video chip. */
    var chip: String
        get() = prefs.getString("chip", null).orEmpty()
        set(v) = prefs.edit().putString("chip", v).apply()
    /** What a picture of each format costs on this phone. The 2: measured since AV1 runs on dav1d. */
    var costs: String
        get() = prefs.getString("costs2", null).orEmpty()
        set(v) = prefs.edit().putString("costs2", v).apply()
    /** What the brain learned on this phone. Empty means nothing yet. */
    var brain: String
        get() = prefs.getString("brain", null).orEmpty()
        set(v) = prefs.edit().putString("brain", v).apply()
    /** The brain improves and corrects while a video plays. */
    var autopilot by flag("autopilot", true)
    /** Which of its decisions helped on this phone. */
    var experience: String
        get() = prefs.getString("experience", null).orEmpty()
        set(v) = prefs.edit().putString("experience", v).apply()
    var showStats: Boolean
        get() = prefs.getBoolean("showFigures", false)
        set(v) = prefs.edit().putBoolean("showFigures", v).apply()
    var pip by flag("pip", true)
    var background by flag("background", false)
    var autoNext by flag("autoNext", true)
    /** Openings found in series, see [IntroBook]. */
    var intros: String
        get() = prefs.getString("intros", null).orEmpty()
        set(v) = prefs.edit().putString("intros", v).apply()
    // ---- What the user prefers
    /** Videos continue where they stopped. */
    var resume by flag("resume", true)
    var turn: Turn
        get() = parseEnum(prefs.getString("turn", null), Turn.PHONE)
        set(v) = prefs.edit().putString("turn", v.name).apply()
    var shade: Shade
        get() = parseEnum(prefs.getString("shade", null), Shade.SYSTEM)
        set(v) = prefs.edit().putString("shade", v.name).apply()
    var askMobile by flag("askMobile", false)
    var networkBoost by flag("networkBoost", false)
    var rangeCache by flag("rangeCache", false)
    var segmentPrefetch by flag("segmentPrefetch", false)
    var networkMode: PlaybackNetworkMode
        get() = parseEnum(prefs.getString("networkMode", null), PlaybackNetworkMode.INTELLIGENT)
        set(v) = prefs.edit().putString("networkMode", v.name).apply()
    var keepSpeed by flag("keepSpeed", false)
    var speed by number("speed", 1f, 0.25f..4f)
    var swipeSeek by flag("swipeSeek", true)
    var swipeVolume by flag("swipeVolume", true)
    var swipeBrightness by flag("swipeBrightness", true)
    var tapSkip by flag("tapSkip", true)
    var pinch by flag("pinch", true)
    var holdSpeed by number("holdSpeed", 2f, 1.25f..4f)
    var skipSeconds by number("skipSeconds", 10f, 5f..60f)
    var hideSeconds by number("hideSeconds", 3.5f, 2f..15f)
    var keepBrightness by flag("keepBrightness", false)
    /** Brightness of the player, below zero for the phone's own. */
    var brightness by number("brightness", -1f, -1f..1f)
    var headsetResume by flag("headsetResume", false)
    var bands by text("bands")
    var audioLanguage by text("audioLanguage")
    var textLanguage by text("textLanguage")
    var textLetters by text("textLetters")
    var findSubtitles by flag("findSubtitles", true)
    var subtitleFolders by set("subtitleFolders")
    var subtitleStyle: SubtitleStyle
        get() = SubtitleStyle.load(prefs.getString("subtitleStyle", null).orEmpty())
        set(v) = prefs.edit().putString("subtitleStyle", v.save()).apply()
    var hiddenFolders by set("hiddenFolders")
    var history by flag("history", true)
    var remote by flag("remote", false)
    // ---- Switches of the player: they stay as they were left, also for the next video
    var look by text("look")
    var aspect: Aspect
        get() = parseEnum(prefs.getString("aspect", null), Aspect.FIT)
        set(v) = prefs.edit().putString("aspect", v.name).apply()
    /** Off stays off: nothing shows subtitles again until the user picks some. */
    var subtitlesOff by flag("subtitlesOff", false)
    var shuffle by flag("shuffle", false)
    var repeatAll by flag("repeatAll", false)
    var repeatOne by flag("repeatOne", false)

    var clearVoices by flag("clearVoices", false)
    var immersive by flag("immersive", true)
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

    private fun text(name: String) = object : ReadWriteProperty<Any?, String> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = prefs.getString(name, null).orEmpty()
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) = prefs.edit().putString(name, value).apply()
    }
    /** Values from a backup may be anything, so they are kept inside [range]. */
    private fun number(name: String, default: Float, range: ClosedFloatingPointRange<Float>) = object : ReadWriteProperty<Any?, Float> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = prefs.getFloat(name, default).coerceIn(range)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Float) = prefs.edit().putFloat(name, value).apply()
    }
    private fun set(name: String) = object : ReadWriteProperty<Any?, Set<String>> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = prefs.getStringSet(name, null).orEmpty().toSet()
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Set<String>) = prefs.edit().putStringSet(name, value).apply()
    }

    /** Everything learned about this phone. */
    fun forgetLessons() { brain = ""; experience = ""; costs = ""; mix = ""; chip = "" }
}

/** Watching without a trace, until AIDX is closed. */
internal object Incognito { @Volatile var on = false }
