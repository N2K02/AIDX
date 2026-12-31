package com.aidx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Rules for the small pictures of channels, free of Android so they can be tested directly. */
internal object LogoRules {
    /** So many pixels are enough for the longer side on every phone. */
    const val SIDE = 320
    const val FILES = 4000
    fun usable(address: String) = address.startsWith("http://", true) || address.startsWith("https://", true)
    /** Powers of two that Android can leave out while reading a picture. */
    fun smaller(width: Int, height: Int): Int { var n = 1; while (maxOf(width, height) / (n * 2) >= SIDE) n *= 2; return n }
    /** The oldest files that have to go; a quarter more than needed, so that this is rare. */
    fun <T> surplus(all: List<T>, age: (T) -> Long): List<T> = if (all.size <= FILES) emptyList() else all.sortedBy(age).take(all.size - FILES * 3 / 4)
}

/** The logos a channel list names. Loaded only for channels on the screen, kept small on the phone, and asked for once. */
internal object Logos {
    private val memory = object : LruCache<String, Bitmap>(12_000_000) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }
    private val missing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val gate = Semaphore(6)
    @Volatile private var tidied = false

    fun ready(address: String): Bitmap? = memory.get(address)

    suspend fun load(context: Context, address: String): Bitmap? {
        memory.get(address)?.let { return it }
        if (!LogoRules.usable(address) || address in missing) return null
        delay(120) // rows that only fly past ask for nothing
        return gate.withPermit { withContext(Dispatchers.IO) { runCatching { find(context.applicationContext, address) }.getOrNull() } }?.also { memory.put(address, it) }
    }

    private fun find(context: Context, address: String): Bitmap? {
        val folder = File(context.cacheDir, "logos").apply { mkdirs() }
        if (!tidied) { tidied = true; LogoRules.surplus(folder.listFiles().orEmpty().toList()) { it.lastModified() }.forEach { it.delete() } }
        val file = File(folder, Playlists.key(address))
        if (file.isFile) return BitmapFactory.decodeFile(file.path)
        // Who wants to be asked before mobile data is used does not get pictures over it.
        if (AppSettings(context).askMobile && context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered) return null
        val bytes = fetch(address)
        if (bytes == null) { missing += address; return null }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        val picture = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = LogoRules.smaller(o.outWidth, o.outHeight) })
        if (picture == null) { missing += address; return null } // such as SVG, which Android cannot read
        val part = File(folder, file.name + ".part")
        part.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        part.renameTo(file)
        return picture
    }

    private fun fetch(address: String): ByteArray? {
        var at = address
        repeat(4) {
            val c = URL(at).openConnection() as HttpURLConnection
            c.connectTimeout = 6_000; c.readTimeout = 8_000; c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "AIDX (Android)")
            try {
                if (c.responseCode in 301..308) { at = URL(URL(at), c.getHeaderField("Location") ?: return null).toString(); if (!LogoRules.usable(at)) return null; return@repeat }
                if (c.responseCode != 200) return null
                val out = java.io.ByteArrayOutputStream(); val b = ByteArray(16 * 1024)
                c.inputStream.use { while (true) { val n = it.read(b); if (n < 0) break; out.write(b, 0, n); if (out.size() > 3_000_000) return null } }
                return out.toByteArray()
            } finally { c.disconnect() }
        }
        return null
    }
}
