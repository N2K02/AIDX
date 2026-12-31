package com.aidx.app

import android.content.Context

internal data class RecentVideo(val uri: String, val title: String, val positionMs: Long = 0, val durationMs: Long = 0) {
    val progress: Float get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    /** Restart from the beginning when only the last moments are left. */
    val resumeMs: Long get() = if (durationMs > 0 && (positionMs > durationMs - 10_000 || SeriesRules.seen(positionMs, durationMs))) 0 else positionMs
}

/** Recent list rules and text format, free of Android so they can be tested directly. */
internal object RecentCodec {
    /** Positions are remembered for this many videos, but only the newest are shown. */
    const val LIMIT = 500
    const val SHOWN = 12
    private fun clean(s: String) = s.replace(Regex("[\\t\\r\\n]"), " ")

    fun encode(list: List<RecentVideo>): String =
        list.joinToString("\n") { "${clean(it.uri)}\t${clean(it.title)}\t${it.positionMs}\t${it.durationMs}" }

    fun decode(text: String): List<RecentVideo> = text.lineSequence().mapNotNull { line ->
        val f = line.split('\t')
        val pos = f.getOrNull(2)?.toLongOrNull()
        val dur = f.getOrNull(3)?.toLongOrNull()
        if (f.size != 4 || f[0].isBlank() || pos == null || dur == null) null
        else RecentVideo(f[0], f[1], pos.coerceAtLeast(0), dur.coerceAtLeast(0))
    }.toList()

    fun touch(list: List<RecentVideo>, video: RecentVideo): List<RecentVideo> =
        (listOf(video) + list.filter { it.uri != video.uri }).take(LIMIT)
}

internal class RecentVideos(context: Context) {
    private val app = context.applicationContext
    private val prefs = context.applicationContext.getSharedPreferences("aidx_recent", Context.MODE_PRIVATE)

    fun load(): List<RecentVideo> = RecentCodec.decode(prefs.getString("list", "").orEmpty())
    fun find(uri: String): RecentVideo? = load().firstOrNull { it.uri == uri }
    fun save(video: RecentVideo) = store(RecentCodec.touch(load(), video))
    fun rename(uri: String, title: String) = store(load().map { if (it.uri == uri) it.copy(title = title) else it })
    // The widget on the home screen must forget them too.
    fun clear() { store(emptyList()); ContinueWidget.refresh(app) }
    fun remove(uri: String) { store(load().filter { it.uri != uri }); ContinueWidget.refresh(app) }
    private fun store(list: List<RecentVideo>) = prefs.edit().putString("list", RecentCodec.encode(list)).apply()
}
