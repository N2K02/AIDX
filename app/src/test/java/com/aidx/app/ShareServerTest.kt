package com.aidx.app

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Talks to the real server over a socket, the way a Cast device does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ShareServerTest {
    private val data = ByteArray(200_000) { (it * 31).toByte() }
    private val server = ShareServer(DataSource.Factory { ByteArrayDataSource(data) }, Uri.parse("content://x/1"), "video/mp4")
    private val url = server.localUrl()

    @After fun close() = server.close()

    private fun get(range: String?, method: String = "GET") = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        range?.let { setRequestProperty("Range", it) }
    }

    @Test fun wholeFile() {
        val c = get(null)
        assertEquals(200, c.responseCode)
        assertEquals("video/mp4", c.contentType)
        assertArrayEquals(data, c.inputStream.readBytes())
    }

    @Test fun seekingReadsTheRightBytes() {
        val c = get("bytes=150000-150999")
        assertEquals(206, c.responseCode)
        assertEquals("bytes 150000-150999/200000", c.getHeaderField("Content-Range"))
        assertArrayEquals(data.copyOfRange(150_000, 151_000), c.inputStream.readBytes())
    }

    @Test fun headAndBadRanges() {
        val h = get(null, "HEAD")
        assertEquals(200, h.responseCode)
        assertEquals("200000", h.getHeaderField("Content-Length"))
        assertEquals(416, get("bytes=200000-").responseCode)
    }

    @Test fun strangersGetNothing() {
        val port = URL(url).port
        assertEquals(404, (URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection).responseCode)
        Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write("GET /../../etc HTTP/1.1\r\n\r\n".toByteArray())
            assertEquals("HTTP/1.1 404 Not Found", s.getInputStream().bufferedReader().readLine())
        }
    }
}
