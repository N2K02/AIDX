package com.aidx.app

import android.content.Context

/** Bookmarks inside videos and favourite videos. */
internal object MarkRules {
    const val PER_VIDEO = 50

    fun add(marks: List<Long>, atMs: Long): List<Long> =
        if (marks.any { kotlin.math.abs(it - atMs) < 1000 }) marks else (marks + atMs.coerceAtLeast(0)).sorted().takeLast(PER_VIDEO)

    fun encode(marks: List<Long>): String = marks.joinToString(",")
    fun decode(text: String): List<Long> = text.split(',').mapNotNull { it.toLongOrNull() }.filter { it >= 0 }.sorted()
    fun toggle(set: Set<String>, uri: String): Set<String> = if (uri in set) set - uri else set + uri
}

internal class Marks(context: Context) {
    private val bookmarks = context.applicationContext.getSharedPreferences("aidx_bookmarks", Context.MODE_PRIVATE)
    private val favourites = context.applicationContext.getSharedPreferences("aidx_favourites", Context.MODE_PRIVATE)

    fun bookmarks(uri: String): List<Long> = MarkRules.decode(bookmarks.getString(uri, "").orEmpty())
    fun setBookmarks(uri: String, list: List<Long>) =
        bookmarks.edit().apply { if (list.isEmpty()) remove(uri) else putString(uri, MarkRules.encode(list)) }.apply()
    private val delays = context.applicationContext.getSharedPreferences(DELAYS, Context.MODE_PRIVATE)
    /** How much later the sound of this video has to come, in milliseconds. */
    fun soundDelay(uri: String): Int = delays.getInt(uri, 0)
    fun setSoundDelay(uri: String, ms: Int) = delays.edit().apply { if (ms == 0) remove(uri) else putInt(uri, ms) }.apply()
    private val watched = context.applicationContext.getSharedPreferences("aidx_watched", Context.MODE_PRIVATE)
    fun watched(): Set<String> = watched.all.keys.toSet()
    fun setWatched(uri: String, on: Boolean) = watched.edit().apply { if (on) putBoolean(uri, true) else remove(uri) }.apply()
    fun clearWatched() = watched.edit().clear().apply()
    fun favourites(): Set<String> = favourites.getStringSet("uris", emptySet()).orEmpty().toSet()
    fun setFavourites(set: Set<String>) = favourites.edit().putStringSet("uris", set).apply()
    /** Channels that did not play the last time they were tried. */
    private val silent = context.applicationContext.getSharedPreferences("aidx_silent", Context.MODE_PRIVATE)
    fun silent(): Set<String> = silent.all.keys.toSet()
    fun setSilent(uri: String, on: Boolean) { if (on != silent.contains(uri)) silent.edit().apply { if (on) { if (silent.all.size >= 2000) clear(); putBoolean(uri, true) } else remove(uri) }.apply() }
    companion object { const val DELAYS = "aidx_sound_delays" }
}
