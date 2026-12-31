package com.aidx.app

import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** What a paired browser may see and do. */
internal interface RemoteHost {
    /** JSON of what plays now. */
    fun state(): String
    /** JSON of the videos to choose from. */
    fun library(): String
    /** False when [what] is unknown or not possible now. */
    fun act(what: String, value: String): Boolean
}

/** Rules of the remote control, free of Android and of sockets so they can be tested directly. */
internal class RemoteDesk(private val host: RemoteHost, private val page: String, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    data class Ask(val method: String, val path: String, val headers: Map<String, String>, val body: String, val from: String)
    data class Answer(val status: String, val type: String = "text/plain; charset=utf-8", val body: String = "")

    private val random = SecureRandom()
    private val tokens = ArrayList<String>()
    private var wrong = 0
    private var pauseUntil = 0L
    @Volatile var code = fresh(); private set

    private fun fresh() = "%06d".format(java.util.Locale.ROOT, random.nextInt(1_000_000))
    val paired: Int get() = synchronized(tokens) { tokens.size }

    fun answer(a: Ask): Answer {
        if (!HttpRules.atHome(a.from) && a.from != "127.0.0.1") return Answer("403 Forbidden")
        // A web page elsewhere cannot reach this through a name that suddenly points to the phone.
        val name = a.headers["host"].orEmpty().substringBefore(':')
        if (!HttpRules.atHome(name) && name != "127.0.0.1") return Answer("403 Forbidden")
        if (a.method == "GET" && a.path == "/") return Answer("200 OK", "text/html; charset=utf-8", page)
        // Browsers never send this header to another site without asking first, and nobody answers that question here.
        val token = a.headers["x-aidx"] ?: return Answer(if (a.path in paths) "403 Forbidden" else "404 Not Found")
        if (a.method == "POST" && a.path == "/pair") return pair(a.body.trim())
        if (!known(token)) return Answer("401 Unauthorized")
        return when {
            a.method == "GET" && a.path == "/state" -> Answer("200 OK", JSON, host.state())
            a.method == "GET" && a.path == "/library" -> Answer("200 OK", JSON, host.library())
            a.method == "POST" && a.path == "/do" -> {
                val f = form(a.body)
                Answer(if (host.act(f["what"].orEmpty(), f["value"].orEmpty())) "204 No Content" else "409 Conflict")
            }
            else -> Answer("404 Not Found")
        }
    }

    @Synchronized private fun pair(typed: String): Answer {
        if (now() < pauseUntil) return Answer("429 Too Many Requests")
        if (!same(typed, code)) {
            if (++wrong >= 5) { wrong = 0; code = fresh(); pauseUntil = now() + 30_000 }
            return Answer("401 Unauthorized")
        }
        wrong = 0
        code = fresh() // each code works once
        val token = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        synchronized(tokens) { tokens += token; if (tokens.size > 8) tokens.removeAt(0) }
        return Answer("200 OK", body = token)
    }
    private fun known(token: String) = synchronized(tokens) { tokens.any { same(it, token) } }
    private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    companion object {
        private const val JSON = "application/json; charset=utf-8"
        private val paths = setOf("/pair", "/state", "/library", "/do")
        fun form(body: String): Map<String, String> = body.split('&').mapNotNull { p ->
            val i = p.indexOf('='); if (i < 0) null else runCatching { URLDecoder.decode(p.substring(0, i), "UTF-8") to URLDecoder.decode(p.substring(i + 1), "UTF-8") }.getOrNull()
        }.toMap()
        /** A text as JSON writes it. */
        fun quote(s: String): String = buildString {
            append('"')
            for (c in s) when { c == '"' || c == '\\' -> { append('\\'); append(c) }; c < ' ' || c == '\u2028' || c == '\u2029' || c == '<' -> append("\\u%04x".format(c.code)); else -> append(c) }
            append('"')
        }
        /** Values are numbers, booleans, null, texts, lists or maps. */
        fun json(v: Any?): String = when (v) {
            null -> "null"; is Boolean, is Int, is Long -> "$v"; is Number -> if (v.toDouble().isFinite()) "$v" else "null"
            is List<*> -> v.joinToString(",", "[", "]") { json(it) }
            is Map<*, *> -> v.entries.joinToString(",", "{", "}") { quote(it.key.toString()) + ":" + json(it.value) }
            else -> quote(v.toString())
        }
    }
}

/** A small web server for the remote control. Plain HTTP, because browsers accept no certificate for an address at home. */
internal class RemoteServer(private val desk: RemoteDesk, port: Int = PORT) : Closeable {
    private val socket = runCatching { ServerSocket(port, 16) }.getOrElse { ServerSocket(0, 16) }
    private val pool = ThreadPoolExecutor(1, 6, 20, TimeUnit.SECONDS, LinkedBlockingQueue(24))
    val port: Int get() = socket.localPort

    init {
        Thread({
            while (!socket.isClosed) runCatching { socket.accept() }.onSuccess { s -> runCatching { pool.execute { serve(s) } }.onFailure { runCatching { s.close() } } }
        }, "AIDX remote").apply { isDaemon = true }.start()
    }

    private fun serve(client: Socket) = runCatching {
        client.use { s ->
            s.soTimeout = 5_000
            val input = s.getInputStream().buffered()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) { val c = input.read(); if (c < 0 || head.length > 8192) return@use; head.append(c.toChar()) }
            val lines = head.trim().split("\r\n")
            val first = lines[0].split(' ')
            if (first.size != 3) return@use
            val headers = lines.drop(1).mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() } }.toMap()
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length !in 0..4096) return@use
            val body = ByteArray(length); var at = 0
            while (at < length) { val n = input.read(body, at, length - at); if (n < 0) return@use; at += n }
            val a = desk.answer(RemoteDesk.Ask(first[0], first[1].substringBefore('?'), headers, String(body), s.inetAddress.hostAddress.orEmpty().removePrefix("::ffff:")))
            val bytes = a.body.toByteArray()
            s.getOutputStream().apply {
                write(("HTTP/1.1 ${a.status}\r\nContent-Type: ${a.type}\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n" +
                    "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'\r\nConnection: close\r\n\r\n").toByteArray())
                write(bytes); flush()
            }
        }
    }

    override fun close() { runCatching { socket.close() }; pool.shutdownNow() }
    companion object { const val PORT = 8420 }
}
