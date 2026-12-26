package com.aidx.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessorsTest {
    @Test fun threadsFollowTheWorkload() {
        fun t(w: Int, h: Int, fps: Float, cores: Int = 9) = Processors.decoderThreads(cores, w, h, fps)
        assertEquals(2, t(1280, 720, 30f))
        assertEquals(3, t(1920, 1080, 30f))
        assertEquals("a 1440p film", 5, t(2560, 1440, 24f))
        assertEquals(5, t(1920, 1080, 60f))
        assertEquals(7, t(3840, 2160, 30f))
        assertEquals(7, t(3840, 2160, 60f))
        assertEquals(4, t(-1, -1, -1f))
    }

    @Test fun threadsLeaveRoomForTheRestOfThePhone() {
        assertEquals(1, Processors.decoderThreads(1, 3840, 2160, 60f))
        assertEquals(2, Processors.decoderThreads(4, 3840, 2160, 60f))
    }

    @Test fun frameTimeHandlesMissingRates() {
        assertEquals(40f, Processors.frameMs(-1f), 0f)
        assertEquals(40f, Processors.frameMs(Float.NaN), 0f)
        assertEquals(1000f / 60, Processors.frameMs(60f), 0.001f)
    }
}
