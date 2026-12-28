package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentCodecTest {
    private fun v(n: Int, pos: Long = 0) = RecentVideo("content://v/$n", "Video $n", pos, 100_000)

    @Test fun roundTripKeepsEverythingAndCleansSeparators() {
        val list = listOf(v(1, 5), RecentVideo("content://x", "a\tb\nc", 7, 9))
        val back = RecentCodec.decode(RecentCodec.encode(list))
        assertEquals(list[0], back[0])
        assertEquals("a b c", back[1].title)
        assertEquals(2, back.size)
    }

    @Test fun damagedLinesAreIgnored() {
        assertTrue(RecentCodec.decode("").isEmpty())
        assertEquals(1, RecentCodec.decode("junk\nu\tt\tx\t1\nu\tt\t1\t2").size)
        assertEquals(0L, RecentCodec.decode("u\tt\t-5\t2").single().positionMs)
    }

    @Test fun reopeningMovesToFrontWithoutDuplicates() {
        val list = RecentCodec.touch(listOf(v(1), v(2)), v(2, 50))
        assertEquals(listOf(v(2, 50), v(1)), list)
    }

    @Test fun listIsLimited() {
        var list = emptyList<RecentVideo>()
        repeat(600) { list = RecentCodec.touch(list, v(it)) }
        assertEquals(RecentCodec.LIMIT, list.size)
        assertEquals(v(599), list.first())
        assertTrue("positions outlive the short list", RecentCodec.LIMIT > 10 * RecentCodec.SHOWN)
    }

    @Test fun finishedVideosRestart() {
        assertEquals(0L, v(1, 95_000).resumeMs)
        assertEquals(50_000L, v(1, 50_000).resumeMs)
        assertEquals(500L, RecentVideo("u", "t", 500, 0).resumeMs)
        assertEquals(0.5f, v(1, 50_000).progress, 0f)
    }
}
