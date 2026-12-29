package com.aidx.app

import android.content.Context
import java.net.URI

/** Lists of videos and stations in the common M3U format, free of Android so they can be tested directly. */
internal object M3u {
    const val MOST = 5000
    private val open = listOf("http://", "https://", "rtsp://")

    /** A segment list of one stream looks similar but is a video, not a playlist. */
    fun isStream(text: String) = "#EXT-X-" in text

    fun write(list: List<RecentVideo>): String = "#EXTM3U\n" + list.joinToString("") { v ->
        "#EXTINF:${if (v.durationMs > 0) v.durationMs / 1000 else -1},${v.title.replace(Regex("[\\r\\n]"), " ")}\n${v.uri.replace(Regex("[\\r\\n]"), "")}\n"
    }

    /** [base]: where the list came from, for entries without a full address. [own]: AIDX wrote it, so files on the phone and shares are fine too. */
    fun read(text: String, base: String = "", own: Boolean = false): List<RecentVideo> {
        val list = ArrayList<RecentVideo>()
        var title = ""; var length = 0L
        for (raw in text.removePrefix("\uFEFF").lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF:", true)) {
                val info = line.substring(8)
                val comma = comma(info)
                title = if (comma < 0) "" else info.substring(comma + 1).trim()
                length = info.substringBefore(',').substringBefore(' ').toDoubleOrNull()?.takeIf { it > 0 }?.let { (it * 1000).toLong() } ?: 0
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                address(line, base, own)?.let { list += RecentVideo(it, title.ifEmpty { StreamLink.title(it) }, 0, length) }
                title = ""; length = 0
                if (list.size >= MOST) break
            }
        }
        return list
    }

    /** The first comma outside quotation marks. */
    private fun comma(info: String): Int { var quoted = false; info.forEachIndexed { i, c -> if (c == '"') quoted = !quoted else if (c == ',' && !quoted) return i }; return -1 }

    private fun address(line: String, base: String, own: Boolean): String? {
        if (open.any { line.startsWith(it, true) }) return line
        if (own && (line.startsWith("content://", true) || line.startsWith("smb://", true))) return line
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(line)) return null
        if (!base.startsWith("http", true)) return null
        return runCatching { URI(base).resolve(line.replace(" ", "%20")).toString() }.getOrNull()?.takeIf { r -> open.any { r.startsWith(it, true) } }
    }

    fun name(file: String) = file.substringBefore('?').substringAfterLast('/').replace(Regex("\\.m3u8?$", RegexOption.IGNORE_CASE), "").ifBlank { "Playlist" }.take(60)
    fun isList(file: String) = Regex("\\.m3u8?$", RegexOption.IGNORE_CASE).containsMatchIn(file.substringBefore('?'))
}

internal class Playlists(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun names(): List<String> = prefs.all.keys.sortedBy { it.lowercase() }
    fun items(name: String): List<RecentVideo> = M3u.read(prefs.getString(name, "").orEmpty(), own = true).distinctBy { it.uri }
    fun set(name: String, list: List<RecentVideo>) = prefs.edit().putString(name, M3u.write(list.take(M3u.MOST))).apply()
    fun add(name: String, more: List<RecentVideo>) = set(name, (items(name) + more.map { RecentVideo(it.uri, it.title) }).distinctBy { it.uri })
    fun remove(name: String, uri: String) = set(name, items(name).filter { it.uri != uri })
    fun delete(name: String) = prefs.edit().remove(name).apply()
    fun rename(name: String, to: String) { if (to != name && to !in names()) { set(to, items(name)); delete(name) } }
    /** A name nobody uses yet. */
    fun free(name: String): String { val taken = names(); return if (name !in taken) name else generateSequence(2) { it + 1 }.map { "$name $it" }.first { it !in taken } }
    companion object { const val FILE = "aidx_playlists" }
}

/** Short texts from the web, such as playlists. Call from a background thread. */
internal object WebText {
    fun read(url: String, most: Int): String {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        try {
            val out = java.io.ByteArrayOutputStream(); val b = ByteArray(16 * 1024)
            c.inputStream.use { while (true) { val n = it.read(b); if (n < 0) break; out.write(b, 0, n); if (out.size() > most) throw java.io.IOException("The playlist is too long") } }
            return SubtitleLetters.decode(out.toByteArray(), "", "en")
        } finally { c.disconnect() }
    }
}
