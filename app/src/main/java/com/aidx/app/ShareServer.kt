@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.BufferedOutputStream
import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Serves exactly one video to a Cast device while casting. The address contains a random secret. */
internal class ShareServer(private val sources: DataSource.Factory, private val uri: Uri, private val mime: String) : Closeable {
    private val path = "/" + ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    private val socket = ServerSocket(0)
    private val pool: ExecutorService = Executors.newFixedThreadPool(6)

    init {
        Thread({
            while (!socket.isClosed) runCatching { socket.accept() }.onSuccess { s -> runCatching { pool.execute { serve(s) } }.onFailure { s.close() } }
        }, "AIDX share").start()
    }

    fun address(): String? = HttpRules.pickAddress(
        NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { n -> n.inetAddresses.asSequence().filterIsInstance<Inet4Address>().map { n.name to it.hostAddress.orEmpty() } }.toList(),
    )?.let { "http://$it:${socket.localPort}$path" }

    internal fun localUrl(): String = "http://127.0.0.1:${socket.localPort}$path"

    private fun serve(client: Socket) = runCatching {
        client.use { s ->
            s.soTimeout = 15_000
            val lines = readHead(s) ?: return@use
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            fun head(status: String, vararg extra: String) =
                out.write(("HTTP/1.1 $status\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n" + extra.joinToString("") { "$it\r\n" } + "\r\n").toByteArray())
            val method = HttpRules.allowed(lines.first(), path)
            if (method == null) { head("404 Not Found", "Content-Length: 0"); out.flush(); return@use }
            val wanted = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
            val probe = sources.createDataSource()
            val length = try { probe.open(DataSpec(uri)) } finally { probe.close() }
            if (length == C.LENGTH_UNSET.toLong()) { head("500 Unknown Length", "Content-Length: 0"); out.flush(); return@use }
            val span = when (val r = HttpRules.range(wanted, length)) {
                HttpRules.Range.Bad -> { head("416 Range Not Satisfiable", "Content-Range: bytes */$length", "Content-Length: 0"); out.flush(); return@use }
                HttpRules.Range.Whole -> { head("200 OK", "Content-Type: $mime", "Accept-Ranges: bytes", "Content-Length: $length"); ByteSpan(0, length - 1) }
                is HttpRules.Range.Part -> r.span.also {
                    head("206 Partial Content", "Content-Type: $mime", "Accept-Ranges: bytes", "Content-Range: bytes ${it.first}-${it.last}/$length", "Content-Length: ${it.size}")
                }
            }
            if (method == "GET" && span.size > 0) {
                val data = sources.createDataSource()
                try {
                    data.open(DataSpec.Builder().setUri(uri).setPosition(span.first).setLength(span.size).build())
                    val buffer = ByteArray(64 * 1024)
                    while (true) { val n = data.read(buffer, 0, buffer.size); if (n < 0) break; out.write(buffer, 0, n) }
                } finally { data.close() }
            }
            out.flush()
        }
    }

    private fun readHead(s: Socket): List<String>? {
        val input = s.getInputStream()
        val text = StringBuilder()
        while (!text.endsWith("\r\n\r\n")) {
            val c = input.read()
            if (c < 0 || text.length > 8192) return null
            text.append(c.toChar())
        }
        return text.split("\r\n")
    }

    override fun close() { runCatching { socket.close() }; pool.shutdownNow() }
}
