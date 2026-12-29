package com.aidx.app

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteTest {
    private var last = ""
    private val host = object : RemoteHost {
        override fun state() = RemoteDesk.json(mapOf("title" to "A \"b\" </script>\n", "at" to 5L, "list" to listOf(true, null)))
        override fun library() = "[]"
        override fun act(what: String, value: String): Boolean { last = "$what=$value"; return what != "bad" }
    }
    private var clock = 0L
    private val desk = RemoteDesk(host, "<p>page</p>") { clock }
    private fun ask(method: String, path: String, body: String = "", token: String? = "none", from: String = "192.168.1.9", name: String = "192.168.1.2:8420") =
        desk.answer(RemoteDesk.Ask(method, path, listOfNotNull("host" to name, token?.let { "x-aidx" to it }).toMap(), body, from))
    private fun ok(a: RemoteDesk.Answer) = a.status.startsWith("2")

    @Test fun nothingWithoutTheCode() {
        assertTrue(ok(ask("GET", "/", token = null)))
        for (p in listOf("/state", "/library")) { assertEquals("401 Unauthorized", ask("GET", p).status); assertEquals("403 Forbidden", ask("GET", p, token = null).status) }
        assertFalse(ok(ask("POST", "/do", "what=toggle"))); assertEquals("", last)
        val token = ask("POST", "/pair", desk.code).body
        assertTrue(ok(ask("GET", "/state", token = token)) && ok(ask("POST", "/do", "what=seek&value=12%2B1", token))); assertEquals("seek=12+1", last)
        assertEquals("409 Conflict", ask("POST", "/do", "what=bad&value=", token).status); assertEquals("404 Not Found", ask("GET", "/etc", token = token).status)
        assertFalse("another method", ok(ask("GET", "/do", "what=toggle", token)))
    }
    @Test fun aCodeWorksOnceAndCannotBeGuessed() {
        val first = desk.code
        assertTrue(ok(ask("POST", "/pair", first))); assertNotEquals(first, desk.code); assertEquals(1, desk.paired)
        val now = desk.code; val wrong = if (now == "000000") "000001" else "000000"
        repeat(5) { assertEquals("401 Unauthorized", ask("POST", "/pair", wrong).status) }
        assertEquals("429 Too Many Requests", ask("POST", "/pair", desk.code).status)
        clock += 30_000; assertTrue(ok(ask("POST", "/pair", desk.code)))
        repeat(12) { ask("POST", "/pair", desk.code) }; assertEquals("old browsers make room", 8, desk.paired)
    }
    @Test fun onlyFromHome() {
        assertEquals("403 Forbidden", ask("GET", "/", from = "8.8.8.8").status)
        assertEquals("a foreign name pointing here", "403 Forbidden", ask("GET", "/", name = "evil.example").status); assertEquals("403 Forbidden", ask("GET", "/", name = "10.evil.example").status)
        assertTrue(HttpRules.atHome("10.0.0.1") && HttpRules.atHome("172.20.1.1")); assertFalse(HttpRules.atHome("172.32.1.1") || HttpRules.atHome("10.evil.example") || HttpRules.atHome(""))
    }
    @Test fun textsStayTexts() {
        assertEquals("{\"title\":\"A \\\"b\\\" \\u003c/script>\\u000a\",\"at\":5,\"list\":[true,null]}", host.state())
        assertEquals(mapOf("a" to "1 2", "b" to ""), RemoteDesk.form("a=1+2&b=&junk"))
    }
    @Test fun aRealBrowserGetsThrough() {
        RemoteServer(desk, 0).use { s ->
            fun web(path: String, token: String?, body: String? = null): Pair<Int, String> {
                val c = URL("http://127.0.0.1:${s.port}$path").openConnection() as HttpURLConnection
                token?.let { c.setRequestProperty("X-AIDX", it) }
                if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body.toByteArray()) } }
                val code = c.responseCode
                return code to ((if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty())
            }
            assertEquals(200 to "<p>page</p>", web("/", null))
            val (code, token) = web("/pair", "none", desk.code)
            assertEquals(200, code); assertEquals(200, web("/state", token).first); assertEquals(204, web("/do", token, "what=next&value=").first); assertEquals("next=", last); assertEquals(401, web("/state", "x").first)
        }
    }
    @Test fun thePageLoadsNothingFromElsewhere() {
        val page = listOf("app", ".").map { File(it, "src/main/assets/remote.html") }.first { it.isFile }.readText()
        assertFalse(page.contains("http://") || page.contains("https://") || page.contains("innerHTML"))
    }
}

class MediaServerTest {
    private val place = "http://192.168.1.4:8200/desc/root.xml"
    private fun description(control: String, base: String = "") = """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0">$base<device><friendlyName>NAS &amp; Co</friendlyName><serviceList>
        <service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType><controlURL>/no</controlURL></service>
        <service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType><controlURL>$control</controlURL></service></serviceList></device></root>"""

    @Test fun serversAreFoundOnlyWhereTheyAnswered() {
        val answer = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLocation: $place\r\n\r\n"
        assertEquals(place, DlnaText.location(answer, "192.168.1.4")); assertNull(DlnaText.location(answer, "192.168.1.5")); assertNull(DlnaText.location(answer.replace("192.168.1.4", "8.8.8.8"), "8.8.8.8")); assertNull(DlnaText.location("nothing", "192.168.1.4"))
        assertEquals(MediaServer("NAS & Co", "http://192.168.1.4:8200/ctl/ContentDir"), DlnaText.server(description("/ctl/ContentDir"), place))
        assertEquals("http://192.168.1.4:9000/ctl", DlnaText.server(description("ctl", "<URLBase>http://192.168.1.4:9000/</URLBase>"), place)?.control)
        assertNull("another device", DlnaText.server(description("http://192.168.1.1/reset"), place)); assertNull(DlnaText.server("no xml", place)); assertNull(DlnaText.server("<!DOCTYPE a [<!ENTITY b \"c\">]>" + description("/c"), place))
    }
    @Test fun foldersAndVideosAreRead() {
        val list = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
            <container id="64&#36;1" parentID="0"><dc:title>Films</dc:title><upnp:class>object.container.storageFolder</upnp:class></container>
            <item id="7"><dc:title>A &amp;amp; B</dc:title><upnp:class>object.item.videoItem.movie</upnp:class><res protocolInfo="http-get:*:video/x-matroska:*" size="1000" duration="1:02:03.500">http://192.168.1.4:8200/7.mkv</res><res protocolInfo="http-get:*:image/jpeg:*">http://192.168.1.4/7.jpg</res></item>
            <item id="8"><dc:title>Photo</dc:title><upnp:class>object.item.imageItem</upnp:class><res protocolInfo="http-get:*:image/jpeg:*">http://x/8.jpg</res></item>
            <item id="9"><dc:title>Odd</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo="http-get:*:video/mp4:*">file:///etc/hosts</res></item></DIDL-Lite>"""
        val soap = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1"><Result>${list.replace("&", "&amp;").replace("<", "&lt;")}</Result><NumberReturned>4</NumberReturned><TotalMatches>240</TotalMatches></u:BrowseResponse></s:Body></s:Envelope>"""
        val (found, total) = DlnaText.entries(soap)
        assertEquals(240, total); assertEquals(listOf("Films", "A &amp; B"), found.map { it.title }); assertEquals("64\$1", found[0].id); assertTrue(found[0].folder)
        assertEquals(ServerEntry("7", "A &amp; B", false, "http://192.168.1.4:8200/7.mkv", 1000, 3_723_500), found[1])
        assertTrue(DlnaText.question("a<&b", 200).let { it.contains("<ObjectID>a&lt;&amp;b</ObjectID>") && it.contains("<StartingIndex>200<") }); assertEquals(0, DlnaText.time("x"))
    }
}
