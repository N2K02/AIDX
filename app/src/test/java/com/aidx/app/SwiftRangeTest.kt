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
