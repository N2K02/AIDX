@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aidx.app

import com.aidx.app.ArneTelemetry.*

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities as Caps
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Fail-closed HTTP(S) source. Android owns network-scoped connections and TLS trust. */
internal class StrictNetworkSource(context: Context, private val mode: PlaybackNetworkMode,
    private val wishes: Map<String,String>, private val purpose: Purpose=Purpose.PLAYBACK,
    private val adaptiveExactRange:Boolean=false, private val prefetchAllowed: (() -> Boolean)? = null) : BaseDataSource(true) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val settings = AppSettings(context)
    private var network: Network? = null
    private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var address: Uri? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false
    private var stats:ArneTelemetry.Attempt?=null
    internal var responseCode = -1
        private set
    private val transport get() = if (mode == PlaybackNetworkMode.WIFI_ONLY) Caps.TRANSPORT_WIFI else Caps.TRANSPORT_CELLULAR
    private fun permitted(n: Network): Boolean = try {
        val c = cm.getNetworkCapabilities(n)
        mode.strict && (if(prefetchAllowed == null) settings.networkMode == mode else prefetchAllowed.invoke() && n == cm.activeNetwork && !cm.isActiveNetworkMetered) &&
            c != null && c.hasTransport(transport) && !c.hasTransport(Caps.TRANSPORT_VPN) &&
            c.hasCapability(Caps.NET_CAPABILITY_NOT_VPN) && c.hasCapability(Caps.NET_CAPABILITY_VALIDATED) &&
            c.hasCapability(Caps.NET_CAPABILITY_INTERNET) && cm.defaultProxy == null &&
            cm.getLinkProperties(n)?.httpProxy == null &&
            cm.activeNetwork?.let { cm.getNetworkCapabilities(it)?.hasTransport(Caps.TRANSPORT_VPN) == false } == true &&
            cm.allNetworks.none { cm.getNetworkCapabilities(it)?.hasTransport(Caps.TRANSPORT_VPN) == true } &&
            (mode != PlaybackNetworkMode.MOBILE_ONLY || (!settings.askMobile &&
                c.hasCapability(Caps.NET_CAPABILITY_NOT_ROAMING) &&
                cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED))
    } catch (_: RuntimeException) { false }
    private fun check() {
        if (network?.let(::permitted) != true) {
            ArneDiagnostics.log.event(Event.BLOCK,purpose,Reason.POLICY_CHANGED)
            throw IOException("Selected network unavailable or blocked by policy")
        }
    }
    override fun open(spec: DataSpec): Long {
        transferInitializing(spec)
        if (!mode.strict || spec.httpMethod != DataSpec.HTTP_METHOD_GET || spec.httpBody != null)
            throw IOException("Strict mode supports GET media requests only")
        network = cm.activeNetwork?.takeIf(::permitted) ?: cm.allNetworks.firstOrNull(::permitted)
            ?: run { ArneDiagnostics.log.event(Event.BLOCK,purpose,Reason.UNAVAILABLE); throw IOException("Selected network unavailable; no fallback") }
        var url = URL(spec.uri.toString())
        try {
            repeat(6) { hop ->
                check()
                if (url.protocol !in listOf("https","http") || url.userInfo != null) throw IOException("Unsupported media address")
                stats=ArneDiagnostics.log.begin(if(mode==PlaybackNetworkMode.WIFI_ONLY)Route.WIFI else Route.MOBILE,purpose)
                val c = NetworkTransportPool.shared(network!!).openConnection(url) as? HttpURLConnection ?: throw IOException("Not HTTP")
                connection = c
                c.instanceFollowRedirects = false
                c.connectTimeout = 10_000; c.readTimeout = 10_000; c.useCaches = false
                (wishes + spec.httpRequestHeaders).forEach { (name,value) ->
                    if (!name.equals("Range",true) && !name.equals("Accept-Encoding",true)) c.setRequestProperty(name,value)
                }
                c.setRequestProperty("Accept-Encoding","identity")
                if (spec.position != 0L || spec.length != C.LENGTH_UNSET.toLong()) {
                    val end = if (spec.length == C.LENGTH_UNSET.toLong()) "" else Math.addExact(spec.position,spec.length-1).toString()
                    c.setRequestProperty("Range","bytes=${spec.position}-$end")
                }
                val code = c.responseCode
                responseCode = code
                check()
                if(adaptiveExactRange&&code!=206)throw RangeRejected()
                if (code in listOf(301,302,303,307,308)) {
                    val next = URL(url,c.getHeaderField("Location") ?: throw IOException("Missing redirect"))
                    if (hop == 5 || next.host != url.host || next.port != url.port || next.protocol != url.protocol)
                        throw IOException("Strict mode refuses cross-origin redirect")
                    c.disconnect(); connection = null; stats?.close();stats=null; url = next
                } else {
                    if (code !in listOf(200,206) || (spec.position > 0 && code != 206)) throw IOException("HTTP range refused: $code")
                    if (c.contentEncoding?.equals("identity",true) == false) throw if(adaptiveExactRange)RangeRejected() else IOException("Encoded range refused")
                    val length = c.getHeaderField("Content-Length")?.toLongOrNull() ?: C.LENGTH_UNSET.toLong()
                    if (code == 206) {
                        val m = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)").matchEntire(c.getHeaderField("Content-Range").orEmpty())
                            ?: throw if(adaptiveExactRange)RangeRejected() else IOException("Invalid Content-Range")
                        val first = m.groupValues[1].toLongOrNull() ?: throw if(adaptiveExactRange)RangeRejected() else IOException("Invalid start")
                        val last = m.groupValues[2].toLongOrNull() ?: throw if(adaptiveExactRange)RangeRejected() else IOException("Invalid end")
                        if (first != spec.position || last < first || last == Long.MAX_VALUE ||
                            (length >= 0 && length != last-first+1)) throw if(adaptiveExactRange)RangeRejected() else IOException("Wrong range")
                        val count = last-first+1
                        remaining = if(spec.length == C.LENGTH_UNSET.toLong()) count else minOf(spec.length,count)
                    } else {
                        remaining = if(spec.length == C.LENGTH_UNSET.toLong()) length else if(length >= 0) minOf(length,spec.length) else spec.length
                    }
                    input = c.inputStream
                    address = Uri.parse(url.toString())
                    opened = true; transferStarted(spec)
                    return remaining
                }
            }
            throw IOException("Too many redirects")
        } catch (e: Exception) { close(); throw if(e is IOException) e else IOException("Strict HTTP transfer failed",e) }
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        check()
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val n = input?.read(buffer,offset,if(remaining >= 0) minOf(length.toLong(),remaining).toInt() else length) ?: throw IOException("Not open")
        stats?.payload(n)
        check()
        if (n < 0) {
            if (remaining > 0) throw IOException("Media ended early")
            return C.RESULT_END_OF_INPUT
        }
        if (n > 0) { if(remaining >= 0) remaining -= n; bytesTransferred(n) }
        return n
    }
    override fun getUri(): Uri? = address
    override fun getResponseHeaders(): Map<String,List<String>> = connection?.headerFields?.entries
        ?.filter { it.key != null }?.associate { it.key!! to it.value } ?: emptyMap()
    override fun close() {
        runCatching { input?.close() }; input = null
        try { connection?.disconnect() } finally { stats?.close();stats=null }
        connection = null; network = null; address = null; responseCode = -1
        if (opened) { opened = false; transferEnded() }
    }
}
