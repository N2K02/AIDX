package com.aidx.app

import android.app.KeyguardManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** One hidden video. */
internal data class PrivateVideo(val id: String, val title: String, val bytes: Long)

internal object PrivateRules {
    /** Addresses inside AIDX's own storage are only for AIDX itself; another app must not open them through the player. */
    fun mayOpen(uri: String, fromAidx: Boolean, ownFolder: String): Boolean {
        if (fromAidx) return true
        val scheme = uri.substringBefore(':').lowercase()
        if (scheme == "file" || ':' !in uri) {
            val path = java.net.URLDecoder.decode(uri.substringAfter("://").replace("+", "%2B"), "UTF-8")
            val real = runCatching { File(path).canonicalPath }.getOrDefault(path)
            val own = runCatching { File(ownFolder).canonicalPath }.getOrDefault(ownFolder)
            return !real.startsWith(own) && !real.contains("/com.aidx.app/")
        }
        return !uri.contains("com.aidx.app", ignoreCase = true) || scheme in setOf("http", "https", "rtsp", "smb")
    }
    /** Only letters, digits and a known ending reach the file system. */
    fun fileName(id: String, title: String): String = id.filter { it.isLetterOrDigit() } + "." + (title.substringAfterLast('.', "").lowercase().takeIf { VideoFiles.isVideo("x.$it") } ?: "mp4")
}

/** Videos in AIDX's own storage, which no other app and no gallery can read. Uninstalling AIDX deletes them. */
internal class PrivateStore(private val context: Context) {
    private val folder = File(context.filesDir, FOLDER)
    private val prefs = context.applicationContext.getSharedPreferences("aidx_private", Context.MODE_PRIVATE)

    fun list(): List<PrivateVideo> = folder.listFiles().orEmpty().filter { !it.name.endsWith(PART) }
        .map { PrivateVideo(it.name, prefs.getString(it.name, null) ?: it.name, it.length()) }.sortedBy { it.title.lowercase() }
    fun uri(v: PrivateVideo): String = Uri.fromFile(File(folder, v.id)).toString()

    /** Copies first and checks the length. Returns true when the original could be deleted as well. */
    fun hide(from: Uri, title: String, progress: (Long) -> Unit): Boolean {
        folder.mkdirs()
        val name = PrivateRules.fileName(java.util.UUID.randomUUID().toString(), title)
        val part = File(folder, name + PART)
        try {
            val length = context.contentResolver.openAssetFileDescriptor(from, "r")?.use { it.length } ?: -1
            if (length > 0 && length > folder.usableSpace - 200_000_000) throw IOException("Not enough free space")
            val n = checkNotNull(context.contentResolver.openInputStream(from)).use { i -> part.outputStream().use { o -> copy(i, o, progress).also { o.fd.sync() } } }
            if (n == 0L || (length >= 0 && n != length)) throw IOException("The copy is not complete")
            if (!part.renameTo(File(folder, name))) throw IOException("Could not save the video")
        } finally { part.delete() }
        prefs.edit().putString(name, title).apply()
        // The copy is safe now, so the original may go.
        return runCatching { DocumentsContract.deleteDocument(context.contentResolver, from) }.getOrDefault(false)
    }

    /** Back to Movies/AIDX, where the gallery finds it. */
    fun show(v: PrivateVideo, progress: (Long) -> Unit) {
        if (Build.VERSION.SDK_INT < 29) throw IOException("Needs Android 10")
        val from = File(folder, v.id)
        val r = context.contentResolver
        val to = checkNotNull(r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, v.title); put(MediaStore.Video.Media.MIME_TYPE, VideoFiles.mime(v.id) ?: "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AIDX"); put(MediaStore.Video.Media.IS_PENDING, 1)
        }))
        try {
            val n = from.inputStream().use { i -> checkNotNull(r.openOutputStream(to)).use { o -> copy(i, o, progress) } }
            if (n != from.length()) throw IOException("The copy is not complete")
            r.update(to, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { runCatching { r.delete(to, null, null) }; throw e }
        delete(v)
    }

    fun delete(v: PrivateVideo) { File(folder, v.id).delete(); prefs.edit().remove(v.id).apply() }

    private fun copy(i: InputStream, o: OutputStream, progress: (Long) -> Unit): Long {
        val b = ByteArray(1 shl 20); var n = 0L
        while (true) { val k = i.read(b); if (k < 0) return n; o.write(b, 0, k); n += k; progress(n) }
    }

    companion object {
        const val FOLDER = "private"
        private const val PART = ".part"
        fun holds(context: Context, uri: String) = uri.startsWith(Uri.fromFile(File(context.filesDir, FOLDER)).toString() + "/")
        fun lockable(context: Context) = context.getSystemService(KeyguardManager::class.java).isDeviceSecure
    }
}
