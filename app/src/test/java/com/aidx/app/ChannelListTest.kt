package com.aidx.app

import com.aidx.engine.ColourHelp
import com.aidx.engine.PictureLook
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Channel lists from the web: read, named, grouped, kept, and what is said when something is wrong. */
class ChannelListTest {
    private val free = """
        #EXTM3U x-tvg-url="https://guide.example/a.xml.gz, https://guide.example/b.xml.gz"
        #EXTINF:-1 tvg-name="One" tvg-logo="https://i.example/1.png" tvg-country="AL" group-title="Albania",One Ⓢ
        https://a.example/one/playlist.m3u8
        #EXTINF:-1 tvg-name="Two" group-title="Albania",Two Ⓣ
        https://www.twitch.tv/two
        #EXTINF:-1 tvg-name="Three" group-title="Italy",Three, the third
        http://b.example/stream.php?ch=3
        #EXTINF:-1 group-title="Italy",Four
        [NO PUBLIC STREAM]
        #EXTINF:-1 group-title="Italy",Five
        rtmp://c.example/five
        #EXTINF:-1 group-title="Albania",Six
        https://a.example/six.m3u8
        #EXTINF:-1 group-title="Italy",One again
        https://a.example/one/playlist.m3u8
    """.trimIndent()
    private val address = "https://raw.example/Free-TV/IPTV/master/playlist.m3u8"
    private fun cards(l: ChannelList) = ChannelRules.sorted(l.channels).map { LibraryVideo(it.uri, it.title, it.group, it.durationMs, 0, 0, 0) }

    @Test fun groupsNamesAndWhatIsLeftOut() {
        val l = M3u.parse(free, address)
        assertEquals(listOf("One Ⓢ", "Two Ⓣ", "Three, the third", "Six", "One again"), l.channels.map { it.title }); assertEquals(2, l.leftOut); assertFalse(l.cut)
        val c = cards(l)
        assertEquals("groups stand together, an address counts once", listOf("One Ⓢ", "Two Ⓣ", "Six", "Three, the third"), c.map { it.title })
        assertEquals(listOf("Albania" to 3, "Italy" to 1), ChannelRules.groups(c))
        assertEquals("News", M3u.parse("#EXTM3U\n#EXTGRP:News\n#EXTINF:-1,A\nhttp://a.b/1").channels[0].group)
        assertEquals("4 entries in IPTV. 2 without a stream were left out.", ChannelRules.summary("IPTV", l)); assertEquals("1 entry in x", ChannelRules.summary("x", ChannelList(l.channels.take(1))))
    }

    @Test fun rowsSearchAndNeighbours() {
        val c = cards(M3u.parse(free, address))
        assertEquals(listOf("group Albania", c[0].uri, c[1].uri, c[2].uri, "group Italy", c[3].uri), ChannelRules.rows(c, true).map { it.key }); assertEquals(c.map { it.uri }, ChannelRules.rows(c, false).map { it.key })
        assertEquals(listOf("Six"), ChannelRules.view(c, null, "albania SIX").map { it.title }); assertEquals(1, ChannelRules.view(c, "Italy", "").size); assertTrue(ChannelRules.view(c, "Italy", "six").isEmpty())
        assertEquals("the same group, without web pages", listOf("One Ⓢ", "Six"), ChannelRules.queue(c, c[2].uri).map { it.title })
        val many = (0 until 2000).map { LibraryVideo("https://a.example/$it.m3u8", "$it", "All", 0, 0, 0, 0) }
        for (i in listOf(0, 7, 1000, 1999)) ChannelRules.queue(many, many[i].uri).let { q -> assertEquals(ChannelRules.QUEUE, q.size); assertTrue(many[i] in q) }
        assertTrue(ChannelRules.queue(many, "https://other.example").isEmpty())
    }

    @Test fun whatAServerWantsToBeTold() {
        val t = "#EXTM3U\n#EXTINF:-1 http-referrer=\"https://site.example/live\" http-user-agent=\"Mozilla/5.0 (X; Y)\" group-title=\"News;Weather\",A\n#EXTVLCOPT:http-origin=x\nhttps://a.example/a.m3u8?k=1\n#EXTINF:-1,B\n#EXTVLCOPT:http-referrer=https://b.example/\nhttps://a.example/b.m3u8\n#EXTINF:-1,C\nhttps://a.example/c.m3u8\n"
        val l = M3u.parse(t).channels
        assertEquals("News", l[0].group); assertEquals(mapOf("Referer" to "https://site.example/live", "User-Agent" to "Mozilla/5.0 (X; Y)"), WebAddress.wishes(l[0].uri)); assertEquals("https://a.example/a.m3u8?k=1", WebAddress.plain(l[0].uri))
        assertEquals(mapOf("Referer" to "https://b.example/"), WebAddress.wishes(l[1].uri)); assertEquals("the next channel starts afresh", "https://a.example/c.m3u8", l[2].uri)
        assertEquals("kept in AIDX's own copy", l, M3u.parse(M3u.write(ChannelList(l)), own = true).channels)
        assertEquals("written by another player", mapOf("User-Agent" to "VLC/3"), WebAddress.wishes("http://a.example/x|User-Agent=VLC/3&Cookie=a&Host=evil")); assertTrue("no second line in a header", WebAddress.wishes("http://a.example/x|Referer=a%0D%0AHost:b").values.none { '\n' in it || '\r' in it })
        assertEquals("content://media/1|2", WebAddress.plain("content://media/1|2")); assertNull(ChannelRules.page("https://www.dailymotion.com/a.m3u8|Referer=x"))
    }

    @Test fun webPagesAreNoStreams() {
        for ((u, s) in listOf("https://www.youtube.com/@a/live" to "YouTube", "https://youtu.be/x" to "YouTube", "https://www.twitch.tv/a" to "Twitch", "https://www.dailymotion.com/video/x2" to "Dailymotion")) assertEquals(u, s, ChannelRules.page(u))
        for (u in listOf("https://cdndirector.dailymotion.com/cdn/live/video/x9.m3u8?sec=a", "https://notyoutube.com/a", "https://a.example/youtube.com", "rtsp://youtube.com/a", "content://media/1")) assertNull(u, ChannelRules.page(u))
    }

    @Test fun namesThatSaySomething() {
        assertEquals("IPTV", M3u.name("https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8")); assertEquals("fr", M3u.name("https://iptv.example/countries/fr.m3u"))
        assertEquals("a.example", M3u.name("http://a.example:8080/get.php?user=x&type=m3u_plus")); assertEquals("playlist", M3u.name("playlist.m3u8")); assertEquals("Playlist", M3u.name(""))
        assertTrue(M3u.maybe("http://a.example/get.php?type=m3u_plus") && M3u.maybe("content://x/1", "tv.m3u8") && M3u.maybe("content://x/1", "x", "audio/x-mpegurl")); assertFalse(M3u.maybe("https://a.example/film.mp4", "film.mp4", "video/mp4"))
    }

    @Test fun anOwnListKeepsGroupsAndItsAddress() {
        val l = M3u.parse(free, address).copy(source = address)
        val back = M3u.parse(M3u.write(l), own = true)
        assertEquals(l.channels, back.channels); assertEquals(address, back.source); assertEquals("", M3u.parse(M3u.write(l)).source); assertEquals("", M3u.source("#EXTM3U\n#x-aidx-source=\"no\""))
        assertEquals("quotes cannot break out", "a 'b'", M3u.parse(M3u.write(ChannelList(listOf(Channel("http://a.b/1", "t", "a \"b\"")))), own = true).channels[0].group)
        val long = M3u.parse("http://a.org/1\n".repeat(M3u.MOST + 10)); assertTrue(long.cut && long.channels.size == M3u.MOST)
    }

    @Test fun listStreamOrNeither() {
        assertTrue(ListOpener.judge(free, "IPTV", address).let { it is Opened.Listed && it.list.source == address && it.name == "IPTV" })
        assertEquals(Opened.Stream, ListOpener.judge("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\na.m3u8", "x", address))
        assertTrue((ListOpener.judge("\n<!DOCTYPE html><html>", "x", address) as Opened.Failed).why.contains("web page")); assertTrue(ListOpener.judge("#EXTM3U\n", "x", address) is Opened.Failed)
    }

    @Test fun loadingFromAServer() {
        val s = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        fun answer(path: String, status: Int, body: ByteArray, vararg headers: Pair<String, String>) = s.createContext(path) { x -> headers.forEach { (k, v) -> x.responseHeaders.add(k, v) }; x.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong()); if (body.isNotEmpty()) x.responseBody.write(body); x.close() }
        answer("/tv.m3u8", 200, free.toByteArray()); answer("/moved.m3u8", 302, ByteArray(0), "Location" to "/tv.m3u8"); answer("/gone.m3u8", 404, "no".toByteArray()); answer("/round.m3u8", 302, ByteArray(0), "Location" to "/round.m3u8")
        answer("/film.m3u8", 200, ByteArray(5000) { (it % 7).toByte() })
        s.start()
        try {
            val told = ArrayList<String>(); fun web(url: String) = ListOpener.web(url) { told += it }
            val at = "http://127.0.0.1:${s.address.port}"
            for (p in listOf("/tv.m3u8", "/moved.m3u8")) assertEquals(p, 5, (web(at + p) as Opened.Listed).list.channels.size)
            assertTrue((web("$at/gone.m3u8") as Opened.Failed).why.contains("(404)")); assertTrue(web("$at/round.m3u8") is Opened.Failed); assertEquals(Opened.Stream, web("$at/film.m3u8"))
            assertTrue("the log helps to find a fault and names no server", told.any { "404" in it } && told.none { "127.0" in it || "http" in it })
        } finally { s.stop(0) }
        assertTrue(ListOpener.why(java.net.UnknownHostException("a"), "a.example").startsWith("a.example cannot be found")); assertTrue(ListOpener.why(java.net.SocketTimeoutException(), "h").contains("does not answer"))
        assertTrue(ListOpener.why(java.net.SocketTimeoutException(), "192.168.1.9").contains("Devices at home")); assertFalse(ListOpener.why(java.net.SocketTimeoutException(), "a.example").contains("at home"))
    }

    @Test fun theLookSurvivesAndNeverBreaksThePicture() {
        for (l in listOf(PictureLook(), PictureLook(automatic = true), PictureLook(0.1f, 1.2f, 0.8f, 1.5f, false, -0.4f, 0.3f, ColourHelp.entries.last()))) assertEquals(l, Looks.load(Looks.save(l)))
        assertEquals("", Looks.save(PictureLook())); for (bad in listOf("", "x", "1 1 1 1 0 0 1", "NaN 1 1 1 0 0 1 NONE", "a b c d e f 1 NONE")) assertEquals(bad, PictureLook(), Looks.load(bad))
        assertEquals(0.5f, Looks.load("9 1 1 1 0 0 0 NOTHING").brightness)
    }

    @Test fun logos() {
        assertEquals("https://i.example/1.png", M3u.parse(free, address).channels[0].logo); assertEquals("", M3u.parse(free, address).channels[1].logo)
        assertTrue(LogoRules.usable("HTTPS://a/b.png")); assertFalse(LogoRules.usable("file:///data/x") || LogoRules.usable("") || LogoRules.usable("data:image/png;base64,x"))
        assertEquals(1, LogoRules.smaller(500, 200)); assertEquals(4, LogoRules.smaller(200, 2000)); assertEquals(1, LogoRules.smaller(-1, -1))
        assertTrue(LogoRules.surplus((1..LogoRules.FILES).toList()) { it.toLong() }.isEmpty()); assertEquals("the oldest go", (1..1001).toList(), LogoRules.surplus((1..LogoRules.FILES + 1).toList()) { it.toLong() })
    }

    @Test fun whyNothingPlays() {
        fun why(code: Int, status: Int? = null, uri: String = "https://a.example/1.m3u8", online: Boolean = true, played: Boolean = false) = Problems.text(uri, code, "ERROR_X", status, online, played)
        assertTrue(why(2004, 404).startsWith("Off air")); assertTrue(why(2004, 403).contains("some countries")); assertTrue(why(2004, 503).contains("(503)")); assertTrue(why(2001).contains("Nothing answers"))
        assertEquals("There is no internet connection.", why(2001, online = false)); assertEquals("The connection is gone.", why(2001, played = true)); assertTrue(why(3002).contains("web page"))
        assertTrue(why(2005, uri = "content://media/1", online = false).contains("moved or deleted")); assertTrue(why(4001).contains("ERROR_X")); assertTrue(why(6000).contains("protected"))
    }

    @Test fun whatNeverPlayedIsNotTriedForMinutes() {
        val r = Reconnect(); assertEquals(500L, r.next(false)); assertNull(r.next(false)); r.worked()
        assertTrue(generateSequence { r.next(true) }.take(20).toList().size == 10)
    }

    @Test fun everyWayInKnowsLists() {
        fun src(p: String) = listOf(File(p), File("../$p")).first { it.isFile }.readText()
        val player = src("app/src/main/java/com/aidx/app/PlayerActivity.kt"); val home = src("app/src/main/java/com/aidx/app/HomePage.kt")
        assertTrue(player.contains("M3u.maybe(uri, name, intent.type)) look(") && player.contains("startActivity(MainActivity.list("))
        assertTrue(home.contains("web(url)") && home.contains("ListOpener.file(context, uri, name)"))
        // Video permission must not block either imported playlists or independently permitted music.
        assertTrue(home.contains("if (!allowed && !music && playlist == null)"))
        assertEquals("open and share", 4, src("app/src/main/AndroidManifest.xml").split("application/vnd.apple.mpegurl").size)
        assertTrue("moving on after an error wakes the player", player.substringAfter("private fun go(").substringBefore("override fun retry").contains("p.prepare()"))
    }
}
