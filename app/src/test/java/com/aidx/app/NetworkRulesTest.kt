package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRulesTest {
    @Test fun shareAddressesSurviveOddNames() {
        val s = SmbServer("nas.local", "My Videos", "naresh+tv")
        val uri = SmbPath.uri(s, "Films/50% off? #1/a+b é.mkv")
        val p = SmbPath.parse(uri)!!
        assertEquals("nas.local", p.host)
        assertEquals("My Videos", p.share)
        assertEquals("Films\\50% off? #1\\a+b é.mkv", p.path)
        assertEquals("naresh+tv", p.user)
        assertFalse(' ' in uri)
    }

    @Test fun incompleteShareAddressesAreRejected() {
        assertNull(SmbPath.parse("smb://nas/share"))
        assertNull(SmbPath.parse("https://nas/share/a.mp4"))
        assertEquals("", SmbPath.parse("smb://nas/share/a.mp4")!!.user)
    }

    @Test fun folderSteps() {
        assertEquals("a/b", SmbPath.join("a", "b"))
        assertEquals("b", SmbPath.join("", "b"))
        assertEquals("a", SmbPath.parent("a/b"))
        assertEquals("", SmbPath.parent("a"))
    }

    @Test fun videoTypes() {
        assertEquals("video/x-matroska", VideoFiles.mime("Film.MKV"))
        assertEquals("application/x-mpegURL", VideoFiles.mime("https://x.y/live.m3u8?k=1"))
        assertTrue(VideoFiles.isVideo("a.mp4"))
        assertFalse(VideoFiles.isVideo("live.m3u8"))
        assertFalse(VideoFiles.isVideo("notes.txt"))
    }

    private fun part(h: String, n: Long = 1000) = (HttpRules.range(h, n) as HttpRules.Range.Part).span

    @Test fun byteRanges() {
        assertEquals(ByteSpan(0, 999), part("bytes=0-"))
        assertEquals(ByteSpan(10, 19), part("bytes=10-19"))
        assertEquals(10L, part("bytes=10-19").size)
        assertEquals(ByteSpan(900, 999), part("bytes=-100"))
        assertEquals(ByteSpan(0, 999), part("bytes=-5000"))
        assertEquals(ByteSpan(5, 999), part("bytes=5-99999"))
        assertEquals(HttpRules.Range.Whole, HttpRules.range(null, 1000))
        assertEquals(HttpRules.Range.Whole, HttpRules.range("bytes=0-1,5-6", 1000))
        for (bad in listOf("bytes=1000-", "bytes=20-10", "bytes=x-", "bytes=-0", "bytes=-")) assertEquals(HttpRules.Range.Bad, HttpRules.range(bad, 1000))
    }

    @Test fun onlyTheSecretPathIsServed() {
        assertEquals("GET", HttpRules.allowed("GET /abc HTTP/1.1", "/abc"))
        assertEquals("HEAD", HttpRules.allowed("HEAD /abc HTTP/1.1", "/abc"))
        assertNull(HttpRules.allowed("GET /abc/../x HTTP/1.1", "/abc"))
        assertNull(HttpRules.allowed("GET / HTTP/1.1", "/abc"))
        assertNull(HttpRules.allowed("POST /abc HTTP/1.1", "/abc"))
        assertNull(HttpRules.allowed("junk", "/abc"))
    }

    @Test fun wifiAddressIsPreferredAndPublicOnesIgnored() {
        assertEquals("192.168.1.5", HttpRules.pickAddress(listOf("rmnet0" to "10.1.1.1", "wlan0" to "192.168.1.5")))
        assertEquals("172.20.0.4", HttpRules.pickAddress(listOf("ap0" to "172.20.0.4", "rmnet0" to "100.64.0.1")))
        assertNull(HttpRules.pickAddress(listOf("rmnet0" to "41.2.3.4", "x" to "172.32.0.1")))
    }

    @Test fun typedTimes() {
        assertEquals(90_000L, TypedTime.parse("90"))
        assertEquals(90_000L, TypedTime.parse(" 1:30 "))
        assertEquals(3_723_000L, TypedTime.parse("1:02:03"))
        for (bad in listOf("", "1:", "1:75", "a", "-5", "1:2:3:4")) assertNull(TypedTime.parse(bad))
    }

    @Test fun bookmarksAndFavourites() {
        val m = MarkRules.add(MarkRules.add(emptyList(), 5000), 1000)
        assertEquals(listOf(1000L, 5000L), m)
        assertEquals(m, MarkRules.add(m, 5400))
        assertEquals(m, MarkRules.decode(MarkRules.encode(m)))
        assertEquals(listOf(7L), MarkRules.decode("x,7,-3,"))
        assertEquals(setOf("a"), MarkRules.toggle(emptySet(), "a"))
        assertTrue(MarkRules.toggle(setOf("a"), "a").isEmpty())
    }
}
