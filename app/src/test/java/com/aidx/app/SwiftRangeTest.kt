package com.aidx.app

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SwiftRangeTest {
    private val headers = mapOf("Content-Range" to listOf("bytes 0-1/100"), "Content-Length" to listOf("2"), "ETag" to listOf("\"v1\""))
    @Test fun exactRangeAndStrongIdentity() {
        assertEquals(RangeIdentity(100, "\"v1\""), RangeIdentity.inspect(206, headers, 0, 2))
        assertNull(RangeIdentity.inspect(200, headers, 0, 2))
        assertNull(RangeIdentity.inspect(206, headers, 1, 2))
        assertNull(RangeIdentity.inspect(206, headers, Long.MAX_VALUE, 2))
        assertNull(RangeIdentity.inspect(206, headers + ("ETag" to listOf("W/\"v1\"")), 0, 2))
        assertNull(RangeIdentity.inspect(206, headers - "ETag", 0, 2))
        assertNull(RangeIdentity.inspect(206, headers + ("etag" to listOf("\"other\"")), 0, 2))
        assertNull(RangeIdentity.inspect(206, headers + ("Content-Length" to listOf("3")), 0, 2))
        assertNull(RangeIdentity.inspect(206, headers + ("Content-Encoding" to listOf("gzip")), 0, 2))
        assertNull(RangeIdentity.inspect(206, headers + ("Transfer-Encoding" to listOf("chunked")), 0, 2))
        assertNull(RangeIdentity.inspect(206, headers + ("Content-Range" to listOf("bytes 0-1/1")), 0, 2))
        assertNotEquals(RangeIdentity.inspect(206, headers, 0, 2),
            RangeIdentity.inspect(206, headers + ("ETag" to listOf("\"v2\"")), 0, 2))
    }
    @Test fun onlyTrustedOriginalMediaMayUseExactBenignIcyNegotiation() {
        val internal=mapOf("Icy-MetaData" to "1")
        assertTrue(ProgressiveRequestPolicy.permitted(true,internal,false,false))
        assertTrue(ProgressiveRequestPolicy.permitted(true,emptyMap(),false,false))
        assertFalse(ProgressiveRequestPolicy.permitted(false,internal,false,false)) // another URI/source/subtitle
        assertFalse(ProgressiveRequestPolicy.permitted(false,emptyMap(),false,false))
        assertFalse(ProgressiveRequestPolicy.permitted(true,internal,true,false))
        assertFalse(ProgressiveRequestPolicy.permitted(true,internal,false,true))
        for (extra in listOf("Authorization", "Cookie", "Referer", "Origin", "If-Range", "Range", "X-Private"))
            assertFalse(ProgressiveRequestPolicy.permitted(true,internal+(extra to "synthetic"),false,false))
        assertFalse(ProgressiveRequestPolicy.permitted(true,mapOf("Icy-MetaData" to "0"),false,false))
        assertFalse(ProgressiveRequestPolicy.permitted(true,mapOf("icy-metadata" to "1"),false,false))
    }
    @Test fun markOnlyOriginalProgressiveNonDrmMediaAndExactUri() {
        val original="https://media.example.org/movie.mp4"
        assertTrue(ProgressiveRequestPolicy.mayMarkOriginal(true,false,false,true))
        assertFalse(ProgressiveRequestPolicy.mayMarkOriginal(false,false,false,true))
        assertFalse(ProgressiveRequestPolicy.mayMarkOriginal(true,true,false,true))
        assertFalse(ProgressiveRequestPolicy.mayMarkOriginal(true,false,true,true))
        assertFalse(ProgressiveRequestPolicy.mayMarkOriginal(true,false,false,false))
        assertTrue(ProgressiveRequestPolicy.exactOriginal(original,original))
        for(request in listOf("https://media.example.org/subtitle.vtt","https://media.example.org/live.m3u8",original+"?key=x","https://cdn.example.org/movie.mp4"))
            assertFalse(ProgressiveRequestPolicy.exactOriginal(original,request))
        assertFalse(ProgressiveRequestPolicy.exactOriginal(null,original))
    }
    @Test fun finiteExactRangeWithAnyIcyResponseMustRemainOrdinary() {
        for(name in listOf("icy-metaint","Icy-Name","ICY-BR","icy-genre","icy-url","icy-pub")) {
            val icy=headers+(name to listOf("1"))
            assertFalse(ProgressiveRequestPolicy.nonIcy(icy))
            assertNull(RangeIdentity.inspect(206,icy,0,2))
        }
        assertTrue(ProgressiveRequestPolicy.nonIcy(headers))
        assertNotNull(RangeIdentity.inspect(206,headers,0,2))
    }
    @Test(timeout=5000) fun permanentRejectionIsNotRetried() {
        val calls=AtomicInteger()
        val reader=SwiftReader(0,100,pauseMs=1) { _,_,_ -> calls.incrementAndGet(); throw RangeRejected() }
        try {
            try { reader.read(ByteArray(1),0,1); fail("Expected rejection") }
            catch (_: RangeRejected) {}
            assertEquals(1,calls.get())
        } finally { reader.close() }
    }
}
