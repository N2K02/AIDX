package com.aidx.app

import com.aidx.engine.PlaylistNative
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class NativePlaylistIndexTest {
    private fun fixture(seed: Int): String {
        val rng=Random(seed)
        val lines=listOf("#EXTINF:1.5 group-title=\"News, audio;More\" tvg-logo=\"https://example.test/i\",Title, second",
            "#extınf:-1,\"Café🧪\"", "#EXTINF:-1 group-title=\"dangling,", "#EXTGRP: Group",
            "#EXTVLCOPT:http-user-agent=Test player", "#comment", " ", "\u00a0https://example.test/live\u2000",
            "relative name", "content://media/1", "smb://example.test/test", "rtmp://bad.test/", "\u0085",
            "#EXTINF:", "#EXTINF:-1,,")
        return "\uFEFF" + (0..500).joinToString(listOf("\r","\n","\r\n").random(rng)) { lines.random(rng) }
    }

    private fun referenceIndex(text: String): IntArray {
        val result=ArrayList<Int>()
        var pos=if(text.startsWith("\uFEFF")) 1 else 0
        while(pos<text.length) {
            var end=pos
            while(end<text.length && text[end]!='\r' && text[end]!='\n')end++
            var a=pos;var b=end
            while(a<b && text[a].isWhitespace())a++
            while(b>a && text[b-1].isWhitespace())b--
            val line=text.substring(a,b)
            val type=when {
                line.startsWith("#EXTINF:",true)->1
                line.startsWith("#EXTVLCOPT:",true)->2
                line.startsWith("#EXTGRP:",true)->3
                line.isNotEmpty()&&!line.startsWith("#")->4
                else->0
            }
            if(type!=0) {
                var comma=-1
                if(type==1) {
                    var quoted=false
                    for(i in 8 until line.length) {
                        if(line[i]=='"')quoted=!quoted
                        else if(line[i]==','&&!quoted){comma=i-8;break}
                    }
                }
                result.addAll(listOf(a,b,type,comma))
            }
            pos=end+1
            if(text.getOrNull(end)=='\r'&&text.getOrNull(pos)=='\n')pos++
        }
        return result.toIntArray()
    }

    @Test fun generatedIndexAndManagedParserAgree() {
        for(seed in 0..100) {
            val s=fixture(seed)
            val expected=referenceIndex(s)
            val actual=PlaylistNative.index(s)
            if(System.getProperty("aidx.requireNativePlaylist")=="true") assertArrayEquals(expected,actual)
            for(own in listOf(false,true)) {
                val base="https://example.test/path/list.m3u"
                assertEquals(M3u.parseIndexed(s,base,own,null), M3u.parseIndexed(s,base,own,actual?:expected))
            }
        }
    }
    @Test fun capAndBoundsKeepOriginalSemantics() {
        val s=(0..20_001).joinToString("\r\n"){"#EXTINF:-1,Item $it\nhttps://example.test/$it"}
        val native=PlaylistNative.index(s)
        if(System.getProperty("aidx.requireNativePlaylist")=="true")assertNotNull(native)
        val expected=M3u.parseIndexed(s,"",false,null)
        assertEquals(20_000,expected.channels.size)
        assertTrue(expected.cut)
        assertEquals(expected,M3u.parseIndexed(s,"",false,native?:referenceIndex(s)))
        assertNull(PlaylistNative.index("https://example.test"))
        assertNull(PlaylistNative.index("a".repeat(8_000_001)))
        if(System.getProperty("aidx.requireNativePlaylist")=="true")assertNull(PlaylistNative.index("a\n".repeat(100_001)))
    }
}
