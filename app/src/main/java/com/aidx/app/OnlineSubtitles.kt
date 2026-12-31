@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DataSource
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * Subtitles from OpenSubtitles.com, the official way, with the user's own free key. Only the title and a fingerprint
 * of the file are sent, and only when the user searches. Every call blocks.
 */
internal class OnlineSubtitles(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aidx_subtitles", Context.MODE_PRIVATE)
    private val folder = File(context.applicationContext.filesDir, "subtitles")

    var key: String
        get() = prefs.getString("key", null)?.let(Secret::decrypt).orEmpty()
        set(v) = prefs.edit().apply { if (v.isBlank()) remove("key") else putString("key", Secret.encrypt(v.trim())) }.apply()

    /** Downloaded earlier for this video. */
    fun saved(uri: String): File? = File(folder, videoKey(uri) + ".srt").takeIf { it.isFile }
    fun forget(uri: String) { File(folder, videoKey(uri) + ".srt").delete() }

    fun search(title: String, uri: String, sources: DataSource.Factory, languages: List<String>): List<FoundSubtitle> {
        val q = SubtitleRules.ask(title)
        val hash = runCatching { fingerprint(uri, sources) }.getOrNull()
        return SubtitleRules.order(parse(ask("GET", SubtitleRules.url(q, languages, hash), null)))
    }

    /** Uses up one of the day's free downloads. */
    fun download(s: FoundSubtitle, uri: String): File {
        val link = JSONObject(ask("POST", "${SubtitleRules.HOST}/download", JSONObject().put("file_id", s.id).put("sub_format", "srt").toString())).getString("link")
        if (!link.startsWith("https://")) throw IOException("Unsafe address")
        val c = (URL(link).openConnection() as HttpURLConnection).apply { connectTimeout = 15_000; readTimeout = 20_000 } // another server: no key
        try {
            if (c.responseCode != 200) throw IOException(SubtitleRules.problem(c.responseCode))
            val text = c.inputStream.use { limited(it, 5_000_000) }
            folder.mkdirs()
            return File(folder, videoKey(uri) + ".srt").apply { writeBytes(text) }
        } finally { c.disconnect() }
    }

    private fun ask(method: String, address: String, body: String?): String {
        val k = key.ifEmpty { throw IOException("Enter your OpenSubtitles key first") }
        val c = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 15_000; readTimeout = 20_000
            instanceFollowRedirects = false // the key must not travel to another server
            setRequestProperty("Api-Key", k); setRequestProperty("User-Agent", "AIDX v1.0"); setRequestProperty("Accept", "application/json")
            if (body != null) { doOutput = true; setRequestProperty("Content-Type", "application/json") }
        }
        try {
            if (body != null) c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode != 200) throw IOException(SubtitleRules.problem(c.responseCode))
            return String(c.inputStream.use { limited(it, 4_000_000) })
        } finally { c.disconnect() }
    }

    private fun limited(s: java.io.InputStream, most: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val b = ByteArray(32_768)
        while (true) { val n = s.read(b); if (n < 0) return out.toByteArray(); out.write(b, 0, n); if (out.size() > most) throw IOException("The answer is too large") }
    }

    private fun fingerprint(uri: String, sources: DataSource.Factory): String? {
        if (uri.startsWith("rtsp", true)) return null
        return StreamSource(sources, Uri.parse(uri)).use { s ->
            val size = s.size
            if (size < 131_072) return null
            fun part(from: Long): ByteArray { val b = ByteArray(65_536); var n = 0; while (n < b.size) { val k = s.readAt(from + n, b, n, b.size - n); if (k <= 0) break; n += k }; return b.copyOf(n) }
            SubtitleRules.hash(size, part(0), part(size - 65_536))
        }
    }

    companion object {
        fun parse(json: String): List<FoundSubtitle> {
            val data = JSONObject(json).optJSONArray("data") ?: return emptyList()
            return (0 until data.length()).mapNotNull { i ->
                val a = data.optJSONObject(i)?.optJSONObject("attributes") ?: return@mapNotNull null
                val file = a.optJSONArray("files")?.optJSONObject(0) ?: return@mapNotNull null
                val id = file.optLong("file_id").takeIf { it > 0 } ?: return@mapNotNull null
                FoundSubtitle(id, a.optString("language").ifEmpty { "?" }, a.optString("release").ifEmpty { file.optString("file_name") }, a.optInt("download_count"),
                    a.optBoolean("moviehash_match"), a.optBoolean("ai_translated") || a.optBoolean("machine_translated"), a.optBoolean("hearing_impaired"))
            }
        }
    }
}
