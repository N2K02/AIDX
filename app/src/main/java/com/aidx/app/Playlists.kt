package com.aidx.app

import android.content.Context
import java.net.URI
import com.aidx.engine.PlaylistNative

/** One entry of a list. [group] is the country or subject that channel lists sort by. */
internal data class Channel(val uri: String, val title: String, val group: String = "", val durationMs: Long = 0, val logo: String = "")

/**
 * Some channels only answer a player that names the right program or website. Lists say so beside the address, and AIDX
 * keeps it as a part of the address, in the way other players write it: address|User-Agent=...&Referer=...
 */
internal object WebAddress {
    private val names = mapOf("user-agent" to "User-Agent", "http-user-agent" to "User-Agent", "referer" to "Referer", "referrer" to "Referer", "http-referrer" to "Referer", "http-referer" to "Referer", "origin" to "Origin")
    private fun web(uri: String) = uri.startsWith("http", true)
    fun name(raw: String): String? = names[raw.trim().lowercase()]
    fun with(uri: String, wishes: Map<String, String>): String {
        if (!web(uri)) return uri
        val all = wishes(uri) + wishes.filterValues { it.isNotBlank() }
        return plain(uri) + if (all.isEmpty()) "" else "|" + all.entries.joinToString("&") { "${it.key}=${java.net.URLEncoder.encode(it.value.trim(), "UTF-8")}" }
    }
    /** The address alone. */
    fun plain(uri: String) = if (web(uri)) uri.substringBefore('|') else uri
    /** What the server wants to be told; nothing else can be set through a list. */
    fun wishes(uri: String): Map<String, String> = if (!web(uri) || '|' !in uri) emptyMap() else uri.substringAfter('|').split('&').mapNotNull { part ->
        val name = name(part.substringBefore('=')); val value = runCatching { java.net.URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrDefault("").filter { it.code in 32..126 }.trim()
        if (name == null || value.isEmpty()) null else name to value
    }.toMap()
}

/** What a list holds. [leftOut]: entries without an address AIDX can open. [cut]: the list goes on after [M3u.MOST]. [source]: where it can be loaded again. */
internal data class ChannelList(val channels: List<Channel>, val leftOut: Int = 0, val cut: Boolean = false, val source: String = "")

/** Lists of videos and stations in the common M3U format, free of Android so they can be tested directly. */
internal object M3u {
    const val MOST = 20_000
    private const val SOURCE = "x-aidx-source"
    private val open = listOf("http://", "https://", "rtsp://")
    private val scheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val group = Regex("group-title=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val logo = Regex("tvg-logo=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val wish = Regex("(http-user-agent|user-agent|http-referrer|http-referer|http-origin)=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val ending = Regex("\\.m3u8?$", RegexOption.IGNORE_CASE)
    /** File names that say nothing about what is in the list. */
    private val empty = setOf("playlist", "index", "list", "get", "channels")
    private val branches = setOf("main", "master", "refs", "heads", "raw", "blob")

    /** A segment list of one stream looks similar but is a video, not a playlist. */
    fun isStream(text: String) = text.lineSequence().any { it.trimStart().startsWith("#EXT-X-", true) }

    fun write(list: List<RecentVideo>): String = write(ChannelList(list.map { Channel(it.uri, it.title, "", it.durationMs) }))
    fun write(list: ChannelList): String = "#EXTM3U" + (if (list.source.isEmpty()) "" else " $SOURCE=\"${quoted(list.source)}\"") + "\n" + list.channels.joinToString("") { v ->
        "#EXTINF:${if (v.durationMs > 0) v.durationMs / 1000 else -1}${if (v.group.isEmpty()) "" else " group-title=\"${quoted(v.group)}\""}${if (v.logo.isEmpty()) "" else " tvg-logo=\"${quoted(v.logo)}\""},${line(v.title)}\n${v.uri.replace(breaks, "")}\n"
    }
    private val breaks = Regex("[\\r\\n]")
    private fun line(s: String) = s.replace(breaks, " ")
    private fun quoted(s: String) = line(s).replace('"', '\'')

    /** Where one of AIDX's own lists came from; empty for lists made by hand. */
    fun source(text: String): String = Regex("$SOURCE=\"([^\"]*)\"").find(text.substringBefore('\n'))?.groupValues?.get(1).orEmpty()

    fun read(text: String, base: String = "", own: Boolean = false): List<RecentVideo> = parse(text, base, own).channels.map { RecentVideo(it.uri, it.title, 0, it.durationMs) }

    /** [base]: where the list came from, for entries without a full address. [own]: AIDX wrote it, so files on the phone and shares are fine too. */
    fun parse(text: String, base: String = "", own: Boolean = false, nativeUsed: ((Boolean) -> Unit)? = null): ChannelList {
        val index = PlaylistNative.index(text)
        nativeUsed?.invoke(index != null)
        return parseIndexed(text, base, own, index)
    }

    internal fun parseIndexed(text: String, base: String, own: Boolean, index: IntArray?): ChannelList {
        val list = ArrayList<Channel>()
        var title = ""; var length = 0L; var at = ""; var picture = ""; var section = ""; val wishes = LinkedHashMap<String, String>(); var leftOut = 0; var cut = false
        val managed = if (index == null) text.removePrefix("\uFEFF").lineSequence().iterator() else null
        var position = 0
        while (if (index == null) managed!!.hasNext() else position < index.size) {
            val line: String
            val kind: Int
            val nativeComma: Int
            if (index == null) {
                line = managed!!.next().trim()
                kind = when {
                    line.startsWith("#EXTINF:", true) -> 1
                    line.startsWith("#EXTVLCOPT:", true) -> 2
                    line.startsWith("#EXTGRP:", true) -> 3
                    line.isNotEmpty() && !line.startsWith("#") -> 4
                    else -> 0
                }
                nativeComma = -1
            } else {
                line = text.substring(index[position], index[position+1])
                kind = index[position+2]
                nativeComma = index[position+3]
                position += 4
            }
            if (kind == 1) {
                val info = line.substring(8)
                val comma = if (index == null) comma(info) else nativeComma
                val details = if (comma < 0) info else info.substring(0, comma)
                title = if (comma < 0) "" else info.substring(comma + 1).trim()
                // "News;Weather" stands under News; the page would have a group for every combination otherwise.
                at = group.find(details)?.groupValues?.get(1)?.substringBefore(';')?.trim().orEmpty()
                picture = logo.find(details)?.groupValues?.get(1)?.trim().orEmpty()
                wish.findAll(details).forEach { m -> WebAddress.name(m.groupValues[1])?.let { wishes[it] = m.groupValues[2] } }
                length = info.substringBefore(',').substringBefore(' ').toDoubleOrNull()?.takeIf { it > 0 }?.let { (it * 1000).toLong() } ?: 0
            } else if (kind == 2) WebAddress.name(line.substring(11).substringBefore('='))?.let { wishes[it] = line.substringAfter('=', "") }
            else if (kind == 3) section = line.substring(8).trim()
            else if (kind == 4) {
                if (list.size >= MOST) { cut = true; break }
                val address = address(line, base, own)
                if (address == null) leftOut++ else list += Channel(WebAddress.with(address, wishes), title.ifEmpty { StreamLink.title(WebAddress.plain(address)) }, at.ifEmpty { section }, length, picture)
                title = ""; length = 0; at = ""; picture = ""; wishes.clear()
            }
        }
        return ChannelList(list, leftOut, cut, if (own) source(text) else "")
    }

    /** Bounded synthetic parity probe used by the existing native diagnostics. */
    fun verifyNative(): Boolean {
        val text = "\uFEFF#EXTM3U\r\n#EXTGRP: News\r#Extınf:1.5 group-title=\"News, local;Other\",Café 🧪\n#EXTVLCOPT:http-referrer=https://example.test\nhttps://example.test/a\n" +
            "# synthetic ignored metadata\n".repeat(180) + "content://media/1\r\n"
        val index = PlaylistNative.index(text) ?: return false
        return parseIndexed(text, "", true, index) == parseIndexed(text, "", true, null)
    }

    /** The first comma outside quotation marks. */
    private fun comma(info: String): Int { var quoted = false; info.forEachIndexed { i, c -> if (c == '"') quoted = !quoted else if (c == ',' && !quoted) return i }; return -1 }

    private fun address(line: String, base: String, own: Boolean): String? {
        if (open.any { line.startsWith(it, true) }) return line
        if (own && (line.startsWith("content://", true) || line.startsWith("smb://", true))) return line
        if (scheme.containsMatchIn(line)) return null
        if (!base.startsWith("http", true)) return null
        return runCatching { URI(base).resolve(line.replace(" ", "%20")).toString() }.getOrNull()?.takeIf { r -> open.any { r.startsWith(it, true) } }
    }

    /** A name for the list: its file, or the folder or server it comes from when every list is called "playlist". */
    fun name(file: String): String {
        val path = file.substringBefore('?').substringBefore('#')
        val own = path.substringAfterLast('/').replace(ending, "")
        if ("://" !in path || own.isNotBlank() && own.substringBeforeLast('.').lowercase() !in empty) return own.ifBlank { "Playlist" }.take(60)
        val places = path.substringAfter("://").split('/')
        return (places.drop(1).dropLast(1).lastOrNull { it.isNotBlank() && it.lowercase() !in branches } ?: places[0].substringBefore(':')).ifBlank { "Playlist" }.take(60)
    }
    fun isList(file: String) = ending.containsMatchIn(file.substringBefore('?').substringBefore('#'))
    /** Worth a look before it is played: by its ending, by what the other app says, or an address such as "get.php?type=m3u". */
    fun maybe(uri: String, name: String = "", type: String? = null) = isList(WebAddress.plain(uri)) || isList(name) || type?.contains("mpegurl", true) == true || Regex("[=.]m3u", RegexOption.IGNORE_CASE).containsMatchIn(uri.substringAfter('?', ""))
}

/** Showing and playing channel lists, free of Android so it can be tested directly. */
internal object ChannelRules {
    /** So many neighbours go along to the player, for "next" and "previous". */
    const val QUEUE = 300
    private val sites = listOf("youtube.com" to "YouTube", "youtu.be" to "YouTube", "twitch.tv" to "Twitch", "dailymotion.com" to "Dailymotion", "ok.ru" to "OK", "vk.com" to "VK", "facebook.com" to "Facebook")

    /** The site whose web page this is. Such a channel can be watched there, but there is no stream to play. */
    fun page(uri: String): String? {
        if (!uri.startsWith("http", true) || VideoFiles.mime(WebAddress.plain(uri).substringBefore('#')) != null) return null
        val host = uri.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').substringBefore(':').lowercase()
        return sites.firstOrNull { (h, _) -> host == h || host.endsWith(".$h") }?.second
    }

    /** Entries of one group stand together, in the order of the list. Each address once. */
    fun sorted(all: List<Channel>): List<Channel> = all.distinctBy { it.uri }.let { l -> if (l.all { it.group.isEmpty() }) l else l.groupBy { it.group }.flatMap { it.value } }
    /** Groups with their number of entries, in the order of the list. */
    fun groups(all: List<LibraryVideo>): List<Pair<String, Int>> = all.groupingBy { it.folder }.eachCount().filterKeys { it.isNotEmpty() }.toList()
    /** Every word has to be in the name or in the group. */
    fun view(all: List<LibraryVideo>, group: String?, query: String): List<LibraryVideo> {
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        return if (group == null && words.isEmpty()) all else all.filter { v -> (group == null || v.folder == group) && (v.title + " " + v.folder).lowercase().let { t -> words.all { it in t } } }
    }
    /** A line of the page: a channel, or the name of the group that begins here. */
    data class Row(val group: String, val video: LibraryVideo?) { val key: String get() = video?.uri ?: "group $group" }
    /** [all] has every group in one piece, as [sorted] leaves it. */
    fun rows(all: List<LibraryVideo>, titles: Boolean): List<Row> = buildList(all.size + 100) { all.forEachIndexed { i, v -> if (titles && (i == 0 || all[i - 1].folder != v.folder)) add(Row(v.folder, null)); add(Row(v.folder, v)) } }
    /** The chosen channel with the ones around it. Web pages are left out, and a long list is cut: the player holds everything it gets. */
    fun queue(all: List<LibraryVideo>, uri: String): List<LibraryVideo> {
        val group = all.firstOrNull { it.uri == uri }?.folder
        val near = all.filter { it.uri == uri || it.folder == group && page(it.uri) == null }
        val at = near.indexOfFirst { it.uri == uri }
        if (at < 0 || near.size <= QUEUE) return near
        val from = (at - QUEUE / 2).coerceIn(0, near.size - QUEUE)
        return near.subList(from, from + QUEUE)
    }
    /** What to say after a list was opened. */
    fun summary(name: String, list: ChannelList): String {
        val n = list.channels.distinctBy { it.uri }.size
        return (if (n == 1) "1 entry in $name" else "$n entries in $name") + (if (list.cut) ". The list is longer, AIDX keeps the first ${M3u.MOST}." else if (list.leftOut > 0) ". ${list.leftOut} without a stream ${if (list.leftOut == 1) "was" else "were"} left out." else "")
    }
}

/** What is behind an address that may be a list. */
internal sealed interface Opened {
    data class Listed(val name: String, val list: ChannelList) : Opened
    /** One video or station; the player takes it. */
    data object Stream : Opened
    data class Failed(val why: String) : Opened
}

/** Loads an address or a file and says whether it is a list. Call from a background thread. */
internal object ListOpener {
    const val MOST = 8_000_000
    fun web(url: String, log: (String) -> Unit = { AppLog.add("list", it) }): Opened {
        val host = url.substringAfter("://").substringBefore('/').substringAfterLast('@').substringBefore(':')
        val began = System.nanoTime()
        var error = ""
        val r = try { val text = WebText.read(url, MOST); if (text == null) Opened.Stream else judge(text, M3u.name(WebAddress.plain(url)), WebAddress.plain(url)) } catch (e: Exception) { error = " (" + ((e as? WebText.Refused)?.let { "status ${it.status}" } ?: e.javaClass.simpleName) + ")"; Opened.Failed(why(e, host)) }
        log("${told(r)}$error after ${(System.nanoTime() - began) / 1_000_000} ms")
        return r
    }
    fun file(context: Context, uri: android.net.Uri, name: String): Opened =
        (try { judge(Reading.text(context, uri, MOST), M3u.name(name), "") { native -> AppLog.add("list", "structural index native=$native") } } catch (e: Exception) { Opened.Failed("This file cannot be read.") }).also { AppLog.add("list", "file: ${told(it)}") }

    fun judge(text: String, name: String, source: String, nativeUsed: ((Boolean) -> Unit)? = null): Opened {
        if (M3u.isStream(text)) return Opened.Stream
        val start = text.trimStart('\uFEFF', ' ', '\r', '\n', '\t').take(200).lowercase()
        if (start.startsWith("<!doctype") || start.startsWith("<html")) return Opened.Failed("This is a web page, not a playlist.")
        val list = M3u.parse(text, source, nativeUsed = nativeUsed)
        return if (list.channels.isEmpty()) Opened.Failed("This playlist has no addresses AIDX can open.") else Opened.Listed(name, list.copy(source = source))
    }

    /** Since Android 17 a phone only reaches devices at home after a question; without it the address seems dead. */
    fun why(e: Throwable, host: String): String = reason(e, host) + if (e !is WebText.Refused && e !is WebText.TooLong && HttpRules.atHome(host)) " For addresses at home, allow \"Devices at home\" in Settings, Backup & permissions." else ""
    private fun reason(e: Throwable, host: String): String = when (e) {
        is WebText.Refused -> when (e.status) { 404, 410 -> "Nothing is at this address any more (${e.status})."; 401, 403 -> "$host does not let AIDX in (${e.status})."; else -> "$host has a problem right now (${e.status})." }
        is WebText.TooLong -> "This playlist is too long to open."
        is java.net.UnknownHostException -> "$host cannot be found. Check the address and the internet connection."
        is java.net.SocketTimeoutException -> "$host does not answer."
        is javax.net.ssl.SSLException -> "No secure connection to $host is possible."
        else -> "$host cannot be reached. Check the internet connection."
    }
    private fun told(r: Opened) = when (r) { is Opened.Listed -> "${r.list.channels.size} entries, ${r.list.leftOut} left out"; Opened.Stream -> "one stream"; is Opened.Failed -> "failed" }
}

internal class Playlists(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    /** Lists from the web can hold more than ten thousand entries. They have their own files, and [prefs] knows only their address. */
    private val folder = java.io.File(context.applicationContext.filesDir, "lists")
    private fun file(source: String) = java.io.File(folder, key(source) + ".m3u8")

    fun names(): List<String> = prefs.all.keys.sortedBy { it.lowercase() }
    private fun text(name: String) = prefs.getString(name, "").orEmpty()
    private fun put(name: String, text: String) { source(name).takeIf { it.isNotEmpty() }?.let { file(it).delete() }; prefs.edit().putString(name, text).apply() }
    private fun whole(name: String): String { val t = text(name); val from = M3u.source(t); return if (from.isEmpty()) t else runCatching { file(from).readText() }.getOrDefault(t) }
    /** Lists the user made; those from the web belong to their address and are only renewed. */
    fun own(): List<String> = names().filter { source(it).isEmpty() }
    fun load(name: String): ChannelList = M3u.parse(whole(name), own = true).let { it.copy(channels = ChannelRules.sorted(it.channels)) }
    fun items(name: String): List<RecentVideo> = load(name).channels.map { RecentVideo(it.uri, it.title, 0, it.durationMs) }
    fun source(name: String): String = M3u.source(text(name))
    // A list changed by hand is the user's own: loading it again must not undo that.
    fun add(name: String, more: List<RecentVideo>) = put(name, M3u.write(ChannelList((load(name).channels + more.map { Channel(it.uri, it.title) }).distinctBy { it.uri }.take(M3u.MOST))))
    fun remove(name: String, uri: String) = put(name, M3u.write(ChannelList(load(name).channels.filter { it.uri != uri })))
    fun delete(name: String) { source(name).takeIf { it.isNotEmpty() }?.let { file(it).delete() }; prefs.edit().remove(name).apply() }
    fun rename(name: String, to: String) { if (to != name && to !in names()) prefs.edit().putString(to, text(name)).remove(name).apply() }
    fun export(name: String): String = M3u.write(load(name).copy(source = ""))
    /** Keeps a list that was opened and says under which name. The same address again renews its list instead of adding a second one. */
    fun keep(name: String, list: ChannelList): String {
        val n = (if (list.source.isEmpty()) null else names().firstOrNull { source(it) == list.source }) ?: free(name)
        if (list.source.isEmpty()) put(n, M3u.write(list)) else {
            // First beside the old one, so that a full phone or a crash does not cost the list.
            folder.mkdirs(); val part = java.io.File(folder, "part"); part.writeText(M3u.write(list))
            if (!part.renameTo(file(list.source))) throw java.io.IOException("The list could not be stored")
            prefs.edit().putString(n, M3u.write(ChannelList(emptyList(), source = list.source))).apply()
        }
        return n
    }
    /** A name nobody uses yet. */
    fun free(name: String): String { val taken = names(); return if (name !in taken) name else generateSequence(2) { it + 1 }.map { "$name $it" }.first { it !in taken } }
    companion object {
        const val FILE = "aidx_playlists"
        /** A file name for an address. */
        fun key(address: String) = java.security.MessageDigest.getInstance("SHA-256").digest(address.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    }
}

/** Short texts from the web, such as playlists. Call from a background thread. */
internal object WebText {
    class Refused(val status: Int) : java.io.IOException("The server answered $status")
    class TooLong : java.io.IOException("The playlist is too long")

    /** Null when it is no text: then somebody named a video like a list. */
    fun read(url: String, most: Int): String? {
        var at = WebAddress.plain(url); val wishes = WebAddress.wishes(url)
        repeat(6) {
            val c = java.net.URL(at).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 20_000
            wishes.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.instanceFollowRedirects = false // Java refuses to go from http to https by itself
            try {
                val status = c.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    at = java.net.URL(java.net.URL(at), c.getHeaderField("Location") ?: throw Refused(status)).toString()
                    if (!at.startsWith("http", true)) throw Refused(status)
                    return@repeat
                }
                if (status !in 200..299) throw Refused(status)
                val out = java.io.ByteArrayOutputStream(); val b = ByteArray(16 * 1024); var checked = false
                c.inputStream.use {
                    while (true) {
                        val n = it.read(b); if (n < 0) break
                        out.write(b, 0, n)
                        // A station that never ends must not be read to the limit.
                        if (!checked && out.size() >= 512) { checked = true; if (!isText(out.toByteArray())) return null }
                        if (out.size() > most) throw TooLong()
                    }
                }
                val all = out.toByteArray()
                return if (isText(all)) SubtitleLetters.decode(all, "", "en") else null
            } finally { c.disconnect() }
        }
        throw Refused(310)
    }
    /** Videos and music have zeros near the beginning; texts have none, unless they say that they are UTF-16. */
    fun isText(b: ByteArray): Boolean {
        val utf16 = b.size >= 2 && (b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() || b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte())
        return utf16 || (0 until minOf(b.size, 512)).none { b[it] == 0.toByte() }
    }
}
