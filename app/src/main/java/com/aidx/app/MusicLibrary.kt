package com.aidx.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore

internal data class Song(val uri: String, val title: String, val artist: String, val album: String, val number: Int, val durationMs: Long, val bytes: Long, val addedSec: Long) {
    /** The same card and the same sorting as for videos; the album takes the place of the folder. */
    val card get() = LibraryVideo(uri, if (artist.isEmpty()) title else "$title – $artist", album, durationMs, bytes, addedSec, 0)
}

internal class MusicLibrary(private val context: Context) {
    companion object { val permission: String = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE }

    fun allowed(): Boolean = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun load(): List<Song> {
        if (!allowed()) return emptyList()
        val store = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.TRACK, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_ADDED)
        val list = ArrayList<Song>()
        // Ringtones and notification sounds are not music.
        context.contentResolver.query(store, columns, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null)?.use { c ->
            fun known(i: Int) = c.getString(i)?.takeIf { it != MediaStore.UNKNOWN_STRING }.orEmpty()
            while (c.moveToNext()) list += Song(ContentUris.withAppendedId(store, c.getLong(0)).toString(), c.getString(1) ?: "Song", known(2), known(3).ifEmpty { "Unknown album" }, c.getInt(4), c.getLong(5), c.getLong(6), c.getLong(7))
        }
        return list
    }
}
