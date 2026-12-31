package com.aidx.app
import org.junit.Assert.*
import org.junit.Test
class OfflineVideoTest {
    @Test fun supportedDirectVideoOnly() {
        assertTrue(OfflineVideo.supported("https://example.org/video.mp4"))
        assertFalse(OfflineVideo.supported("http://example.org/video.mp4"))
        assertFalse(OfflineVideo.supported("https://example.org/live.m3u8"))
        assertFalse(OfflineVideo.supported("https://example.org/manifest.mpd"))
        assertFalse(OfflineVideo.supported("https://example.org/video.mp4?token=abc"))
        assertFalse(OfflineVideo.supported("https://u:p@example.org/video.mp4"))
        assertFalse(OfflineVideo.supported("https://192.168.0.3/video.mp4"))
    }
}
