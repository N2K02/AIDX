package com.aidx.app

import java.net.URLDecoder
import java.net.URLEncoder

/** Address, range and file rules for network playback, free of Android so they can be tested directly. */

internal data class SmbServer(val host: String, val share: String, val user: String = "", val domain: String = "") {
    val id: String get() = "$host/$share/$user".lowercase()
    val label: String get() = "$share on $host"
}

internal object SmbPath {
    /** Path inside the share, using forward slashes. */
    fun uri(server: SmbServer, path: String): String =
        "smb://${enc(server.host)}/${enc(server.share)}/" + path.split('/').filter { it.isNotEmpty() }.joinToString("/", transform = ::enc) +
            (if (server.user.isEmpty()) "" else "?user=${enc(server.user)}")

    data class Parts(val host: String, val share: String, val path: String, val user: String)

    fun parse(uri: String): Parts? {
        if (!uri.startsWith("smb://", ignoreCase = true)) return null
        val rest = uri.substring(6)
        val pieces = rest.substringBefore('?').split('/').map(::dec).filter { it.isNotEmpty() }
        if (pieces.size < 3) return null
        return Parts(pieces[0], pieces[1], pieces.drop(2).joinToString("\\"), dec(rest.substringAfter("?user=", "")))
    }

    fun parent(path: String): String = path.trim('/').substringBeforeLast('/', "")
    fun join(path: String, name: String): String = if (path.isEmpty()) name else "$path/$name"
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun dec(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
}

internal object VideoFiles {
    private val types = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/mp4", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "avi" to "video/x-msvideo", "ts" to "video/mp2t", "m2ts" to "video/mp2t", "mts" to "video/mp2t", "3gp" to "video/3gpp",
        "mpg" to "video/mpeg", "mpeg" to "video/mpeg", "flv" to "video/x-flv", "m3u8" to "application/x-mpegURL", "mpd" to "application/dash+xml",
    )
    fun mime(name: String): String? = types[name.substringBefore('?').substringAfterLast('.', "").lowercase()]
    fun isVideo(name: String): Boolean = mime(name)?.startsWith("video/") == true
}

/** One HTTP byte range, both ends included. */
internal data class ByteSpan(val first: Long, val last: Long) { val size: Long get() = last - first + 1 }

internal object HttpRules {
    sealed interface Range { data object Whole : Range; data object Bad : Range; data class Part(val span: ByteSpan) : Range }

    fun range(header: String?, length: Long): Range {
        if (header == null || !header.startsWith("bytes=") || ',' in header) return Range.Whole
        val a = header.substring(6).substringBefore('-').trim()
        val b = header.substring(6).substringAfter('-', "").trim()
        val first: Long
        val last: Long
        if (a.isEmpty()) {
            val tail = b.toLongOrNull() ?: return Range.Bad
            if (tail <= 0) return Range.Bad
            first = (length - tail).coerceAtLeast(0); last = length - 1
        } else {
            first = a.toLongOrNull() ?: return Range.Bad
            last = if (b.isEmpty()) length - 1 else (b.toLongOrNull() ?: return Range.Bad).coerceAtMost(length - 1)
        }
        return if (first < 0 || first > last) Range.Bad else Range.Part(ByteSpan(first, last))
    }

    /** Only GET and HEAD for exactly the shared path are answered. */
    fun allowed(requestLine: String, path: String): String? {
        val p = requestLine.split(' ')
        return if (p.size == 3 && (p[0] == "GET" || p[0] == "HEAD") && p[1] == path && p[2].startsWith("HTTP/1.")) p[0] else null
    }

    /** A numeric address inside a home network. Names never count, whatever they look like. */
    fun atHome(ip: String) = Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(ip) && (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("169.254.") || Regex("172\\.(1[6-9]|2\\d|3[01])\\..*").matches(ip))

    /** The phone's own address other devices at home can reach. Wi-Fi first. */
    fun pickAddress(candidates: List<Pair<String, String>>): String? = candidates
        .filter { (_, ip) -> atHome(ip) }
        .sortedBy { (name, _) -> if (name.startsWith("wlan")) 0 else if (name.startsWith("eth")) 1 else 2 }.firstOrNull()?.second
}

internal object TypedTime {
    /** "90", "1:30" or "1:02:03" in milliseconds, or null. */
    fun parse(text: String): Long? {
        val p = text.trim().split(':')
        if (p.size > 3 || p.any { it.isEmpty() || it.length > 5 || !it.all(Char::isDigit) }) return null
        if (p.drop(1).any { it.toInt() > 59 }) return null
        return p.fold(0L) { sum, v -> sum * 60 + v.toLong() } * 1000
    }
}
