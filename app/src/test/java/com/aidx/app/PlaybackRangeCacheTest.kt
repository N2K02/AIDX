package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
class PlaybackRangeCacheTest {
    @Test fun cacheIdentityIncludesEveryRangeParameter() {
        val k=PlaybackRangeCache.key("https://example.org/v.mp4","\"a\"",100,0,20)
        assertEquals(64,k.length)
        assertNotEquals(k,PlaybackRangeCache.key("https://example.org/v.mp4","\"b\"",100,0,20))
        assertNotEquals(k,PlaybackRangeCache.key("https://example.org/v.mp4","\"a\"",100,1,20))
        assertNotEquals(k,PlaybackRangeCache.key("https://example.org/v.mp4","\"a\"",101,0,20))
        assertNotEquals(k,PlaybackRangeCache.key("https://example.org/v.mp4","\"a\"",100,0,21))
    }
}
