package com.aidx.app

import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** A media server at home (UPnP / DLNA), such as a NAS, a router with a disk, or Plex and Jellyfin. */
internal data class MediaServer(val name: String, val control: String)
internal data class ServerEntry(val id: String, val title: String, val folder: Boolean, val address: String = "", val bytes: Long = 0, val durationMs: Long = 0)

/** Reading what media servers say, free of Android and the network so it can be tested directly. */
internal object DlnaText {
    const val SERVICE = "urn:schemas-upnp-org:service:ContentDirectory:"
    const val SEARCH = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: ${SERVICE}1\r\n\r\n"

    /** Address of the description, only when it belongs to the device that answered. */
    fun location(answer: String, from: String): String? = answer.lineSequence().firstOrNull { it.startsWith("location:", true) }?.substringAfter(':')?.trim()
        ?.takeIf { l -> runCatching { URI(l).let { it.scheme.equals("http", true) && it.host == from && HttpRules.atHome(from) } }.getOrDefault(false) }

    fun server(xml: String, location: String): MediaServer? = runCatching {
        val root = parse(xml)
        val service = root.all("service").firstOrNull { it.first("serviceType").startsWith(SERVICE) } ?: return null
        val control = URI(root.first("URLBase").ifEmpty { location }).resolve(service.first("controlURL"))
        // The description must not send AIDX to some other device.
        if (control.host != URI(location).host || !control.scheme.equals("http", true)) return null
        MediaServer(root.first("friendlyName").ifEmpty { control.host }, control.toString())
    }.getOrNull()

    fun question(id: String, start: Int): String = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Browse xmlns:u="${SERVICE}1"><ObjectID>${escape(id)}</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter><StartingIndex>$start</StartingIndex><RequestedCount>200</RequestedCount><SortCriteria></SortCriteria></u:Browse></s:Body></s:Envelope>"""
    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** The entries of one answer and how many there are in all. */
    fun entries(soap: String): Pair<List<ServerEntry>, Int> {
        val answer = parse(soap)
        val list = parse(answer.first("Result").ifEmpty { "<x/>" })
        val found = ArrayList<ServerEntry>()
        val nodes = list.childNodes
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as? Element ?: continue
            val title = e.first("title")
            if (e.local() == "container") found += ServerEntry(e.getAttribute("id"), title, true)
            else if (e.local() == "item") {
                val kind = e.first("class")
                if (!kind.contains("videoItem") && !kind.contains("audioItem")) continue
                // The first address is the file itself; servers list converted versions behind it.
                val res = e.all("res").firstOrNull { it.getAttribute("protocolInfo").startsWith("http-get") } ?: continue
                val url = res.textContent.trim()
                if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
                found += ServerEntry(e.getAttribute("id"), title, false, url, res.getAttribute("size").toLongOrNull() ?: 0, time(res.getAttribute("duration")))
            }
        }
        return found to (answer.first("TotalMatches").toIntOrNull() ?: found.size)
    }

    /** "1:02:03.500" in milliseconds. */
    fun time(s: String): Long { val p = s.split(':').map { it.toDoubleOrNull() ?: return 0 }; return if (p.size != 3) 0 else ((p[0] * 3600 + p[1] * 60 + p[2]) * 1000).toLong() }

    private fun parse(xml: String): Element {
        // Definitions inside a document could make it endless or read files; media servers have no use for them.
        require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true)) { "Unexpected answer" }
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(ByteArrayInputStream(xml.trim().toByteArray())).documentElement
    }
    private fun Element.local() = localName ?: tagName
    private fun Element.all(name: String): List<Element> { val n = getElementsByTagNameNS("*", name); return (0 until n.length).map { n.item(it) as Element } }
    private fun Element.first(name: String): String = all(name).firstOrNull()?.textContent?.trim().orEmpty()
}

/** Talks to media servers. Call from a background thread. */
internal object Dlna {
    fun find(waitMs: Int = 3_000): List<MediaServer> {
        val places = LinkedHashSet<String>()
        DatagramSocket().use { s ->
            val ask = DlnaText.SEARCH.toByteArray()
            repeat(2) { s.send(DatagramPacket(ask, ask.size, InetAddress.getByName("239.255.255.250"), 1900)) }
            val end = System.nanoTime() + waitMs * 1_000_000L
            while (places.size < 20) {
                val left = ((end - System.nanoTime()) / 1_000_000).toInt()
                if (left <= 0) break
                s.soTimeout = left
                val p = DatagramPacket(ByteArray(4096), 4096)
                if (runCatching { s.receive(p) }.isFailure) break
                DlnaText.location(String(p.data, 0, p.length), p.address.hostAddress.orEmpty())?.let(places::add)
            }
        }
        return places.mapNotNull { l -> runCatching { DlnaText.server(web(l, null), l) }.getOrNull() }.distinctBy { it.control }
    }

    fun list(server: MediaServer, id: String): List<ServerEntry> {
        val all = ArrayList<ServerEntry>()
        var asked = 0
        while (all.size < 5000) {
            val (some, total) = DlnaText.entries(web(server.control, DlnaText.question(id, asked)))
            all += some; asked += 200
            if (asked >= total) break
        }
        return all
    }

    private fun web(address: String, question: String?): String {
        val c = URL(address).openConnection() as HttpURLConnection
        c.connectTimeout = 5_000; c.readTimeout = 15_000; c.instanceFollowRedirects = false
        try {
            if (question != null) {
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                c.setRequestProperty("SOAPACTION", "\"${DlnaText.SERVICE}1#Browse\"")
                c.outputStream.use { it.write(question.toByteArray()) }
            }
            if (c.responseCode != 200) throw java.io.IOException("The server answered ${c.responseCode}")
            val out = java.io.ByteArrayOutputStream(); val b = ByteArray(16 * 1024)
            c.inputStream.use { while (true) { val n = it.read(b); if (n < 0) break; out.write(b, 0, n); if (out.size() > 8_000_000) throw java.io.IOException("The answer is too long") } }
            return out.toString("UTF-8")
        } finally { c.disconnect() }
    }
}
