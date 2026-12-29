package com.aidx.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore

internal data class LibraryVideo(
    val uri: String, val title: String, val folder: String, val durationMs: Long, val bytes: Long, val addedSec: Long, val height: Int,
    /** Where a channel list says its picture is. */
    val logo: String = "",
)

internal enum class LibrarySort(val label: String) { NEWEST("Newest"), NAME("Name"), LONGEST("Longest"), LARGEST("Largest") }

internal object LibraryRules {
    fun folders(all: List<LibraryVideo>): List<String> = all.map { it.folder }.distinct().sortedBy { it.lowercase() }

    /** Without the folders the user does not want to see. */
    fun visible(all: List<LibraryVideo>, hidden: Set<String>) = if (hidden.isEmpty()) all else all.filter { it.folder !in hidden }

    fun view(all: List<LibraryVideo>, folder: String?, query: String, sort: LibrarySort): List<LibraryVideo> {
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        val shown = all.filter { v -> (folder == null || v.folder == folder) && words.all { it in v.title.lowercase() } }
        return when (sort) {
            LibrarySort.NEWEST -> shown.sortedByDescending { it.addedSec }
            LibrarySort.NAME -> shown.sortedBy { it.title.lowercase() }
            LibrarySort.LONGEST -> shown.sortedByDescending { it.durationMs }
            LibrarySort.LARGEST -> shown.sortedByDescending { it.bytes }
        }
    }

    fun detail(v: LibraryVideo): String = listOfNotNull(
        TimeText.clock(v.durationMs).takeIf { v.durationMs > 0 },
        "${v.height}p".takeIf { v.height > 0 },
        "%.0f MB".format(java.util.Locale.ROOT, v.bytes / 1e6).takeIf { v.bytes > 0 },
    ).joinToString(" · ")
}

/** Videos to play in order. Filled just before the player opens. */
internal object PlayQueue {
    private var items: List<RecentVideo> = emptyList()
    fun set(list: List<RecentVideo>) { items = list }
    /** The waiting queue when it contains [uri], otherwise null (for example when another app opened the video). */
    fun take(uri: String): Pair<List<RecentVideo>, Int>? {
        val i = items.indexOfFirst { it.uri == uri }
        return if (i < 0) null else (items to i).also { items = emptyList() }
    }
}

internal class VideoLibrary(private val context: Context) {
    companion object {
        val permissions: Array<String> = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    /** True with full access or with a hand-picked selection (Android 14+). */
    fun allowed(): Boolean = permissions.any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun load(): List<LibraryVideo> {
        val store = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DURATION, MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.HEIGHT,
        )
        val list = ArrayList<LibraryVideo>()
        context.contentResolver.query(store, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                list += LibraryVideo(
                    ContentUris.withAppendedId(store, c.getLong(0)).toString(), c.getString(1) ?: "Video", c.getString(2) ?: "Storage",
                    c.getLong(3), c.getLong(4), c.getLong(5), c.getInt(6),
                )
            }
        }
        return list
    }
}
