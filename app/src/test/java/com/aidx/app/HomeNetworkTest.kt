package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
