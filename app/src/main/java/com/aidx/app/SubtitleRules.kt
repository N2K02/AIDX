package com.aidx.app

import java.net.URLEncoder

/** One subtitle the search found. */
internal data class FoundSubtitle(val id: Long, val language: String, val name: String, val downloads: Int, val exact: Boolean, val machine: Boolean, val hearing: Boolean)

/** Questions for OpenSubtitles.com, free of Android. */
internal object SubtitleRules {
    const val HOST = "https://api.opensubtitles.com/api/v1"
    private val noise = Regex("""(?i)\b(2160p|1080p|720p|480p|4k|uhd|hdr\d*|web|web-?dl|webrip|blu-?ray|b[dr]rip|dvdrip|hdtv|x26[45]|h\.?26[45]|hevc|avc|av1|10bit|aac\d?|dd[p+]?\d?|ac3|dts|proper|repack|extended|remastered|multi|dual|amzn|nf|yify|yts)\b.*""")

    data class Question(val title: String, val season: Int?, val episode: Int?, val year: Int?)

    /** Film or episode behind a file name. */
    fun ask(name: String): Question {
        SeriesRules.parse(name)?.let { return Question(it.show.replace(Regex("""\b(19|20)\d\d$"""), "").trim(), it.season, it.number, null) }
        val n = (if (VideoFiles.isVideo(name)) name.substringBeforeLast('.') else name).replace(Regex("[._]+"), " ").replace(Regex("""\[[^]]*]"""), " ")
        val year = Regex("""(?<=\S)[\s(]+((?:19|20)\d\d)\b""").findAll(n).lastOrNull()
        val title = (if (year != null) n.substring(0, year.range.first) else n.replace(noise, "")).replace(Regex("\\s+"), " ").trim(' ', '-', '(', '[')
        return Question(title.ifEmpty { n.trim() }, null, null, year?.groupValues?.get(1)?.toInt())
    }

    /** The service wants small letters and sorted names, or it answers with a detour. */
    fun url(q: Question, languages: List<String>, hash: String?): String {
        val p = sortedMapOf("languages" to languages.map { it.lowercase() }.distinct().sorted().joinToString(","), "query" to q.title.lowercase())
        q.season?.let { p["season_number"] = "$it" }; q.episode?.let { p["episode_number"] = "$it" }; q.year?.let { p["year"] = "$it" }
        hash?.let { p["moviehash"] = it }
        return "$HOST/subtitles?" + p.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
    }

    /** Made for exactly this file first, people before machines, then what most others took. */
    fun order(list: List<FoundSubtitle>): List<FoundSubtitle> = LocalMediaNative.order(list) ?: orderReference(list)

    internal fun orderReference(list: List<FoundSubtitle>): List<FoundSubtitle> = list.sortedWith(compareByDescending<FoundSubtitle> { it.exact }.thenBy { it.machine }.thenByDescending { it.downloads })

    /** The service's fingerprint of a file: its size plus the first and last 64 KB, added up as little-endian numbers. */
    fun hash(size: Long, first: ByteArray, last: ByteArray): String? {
        if (size < 131_072 || first.size != 65_536 || last.size != 65_536) return null
        LocalMediaNative.hash(size,first,last)?.let{return "%016x".format(it)}
        return hashReference(size,first,last)
    }

    internal fun hashReference(size: Long, first: ByteArray, last: ByteArray): String? {
        if (size < 131_072 || first.size != 65_536 || last.size != 65_536) return null
        var h = size
        for (part in listOf(first, last)) { val b = java.nio.ByteBuffer.wrap(part).order(java.nio.ByteOrder.LITTLE_ENDIAN).asLongBuffer(); while (b.hasRemaining()) h += b.get() }
        return "%016x".format(h)
    }

    /** Text for a refusal. */
    fun problem(status: Int): String = when (status) {
        401, 403 -> "OpenSubtitles did not accept the key"
        406 -> "Today's free downloads are used up"
        429 -> "Too many requests, try again in a moment"
        in 500..599 -> "OpenSubtitles is not available right now"
        else -> "OpenSubtitles answered $status"
    }
}
