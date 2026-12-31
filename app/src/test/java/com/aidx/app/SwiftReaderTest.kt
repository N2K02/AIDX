package com.aidx.app

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwiftReaderTest {
    private val file = ByteArray(9_000_000) { (it * 31 + it / 977).toByte() }
    private fun send(at: Long, n: Int, step: Int = 50_000, wait: Long = 0, take: (ByteArray, Int) -> Boolean) {
        var i = at.toInt()
        while (i < at + n) { val k = minOf(step, (at + n - i).toInt()); if (wait > 0) Thread.sleep(wait); if (!take(file.copyOfRange(i, i + k), k)) return; i += k }
    }
    private fun SwiftReader.all(size: Int): ByteArray {
        val out = ByteArray(size); var at = 0
        while (true) { val n = read(out, at, minOf(70_001, size - at).coerceAtLeast(1).coerceAtMost(size - at).let { if (it == 0) return out else it }); if (n < 0) break; at += n }
        assertEquals(size, at); return out
    }

    @Test(timeout = 20_000) fun bytesComeInOrderFromManyConnections() {
        val most = AtomicInteger(); val now = AtomicInteger()
        val r = SwiftReader(1234, file.size.toLong(), 4, 300_000) { at, n, take ->
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            Thread.sleep(at % 7) // they finish in any order
            send(at, n, take = take); now.decrementAndGet()
        }
        assertArrayEquals(file.copyOfRange(1234, file.size), r.all(file.size - 1234))
        assertEquals(-1, r.read(ByteArray(1), 0, 1))
        assertTrue("${most.get()} at once", most.get() in 2..4)
        r.close()
    }

    @Test(timeout = 30_000) fun aFarServerGetsFaster() {
        // Every connection alone manages 50 kB in 5 ms.
        fun time(connections: Int): Long {
            val r = SwiftReader(0, file.size.toLong(), connections, 500_000) { at, n, take -> send(at, n, wait = 5, take = take) }
            val t = System.nanoTime(); r.all(file.size); r.close()
            return (System.nanoTime() - t) / 1_000_000
        }
        assertTrue(time(4) < time(1) * 0.6)
    }

    @Test(timeout = 20_000) fun brokenConnectionsContinueWhereTheyStopped() {
        val n = AtomicInteger()
        val r = SwiftReader(0, file.size.toLong(), 4, 400_000, pauseMs = 1) { at, len, take ->
            if (n.incrementAndGet() % 3 == 0) { send(at, minOf(len, 90_000), take = take); throw IOException("lost") }
            send(at, len, take = take)
        }
        assertArrayEquals(file, r.all(file.size)); r.close()
    }

    @Test(timeout = 20_000) fun aServerThatAllowsOnlyOneConnectionStillWorks() {
        val now = AtomicInteger()
        val r = SwiftReader(0, file.size.toLong(), 4, 400_000, pauseMs = 5) { at, len, take ->
            try { if (now.incrementAndGet() > 1) throw IOException("503"); send(at, len, take = take) } finally { now.decrementAndGet() }
        }
        assertArrayEquals(file, r.all(file.size)); r.close()
    }

    @Test(timeout = 20_000) fun aDeadServerIsReported() {
        val r = SwiftReader(0, 5_000_000, 4, pauseMs = 1) { _, _, _ -> throw IOException("gone") }
        try { r.read(ByteArray(10), 0, 10); throw AssertionError("no error") } catch (e: IOException) { assertEquals("gone", e.message) }
        r.close()
    }

    @Test(timeout = 20_000) fun waitingDataStaysWithinBounds() {
        val asked = AtomicInteger()
        val r = SwiftReader(0, 1_000_000_000_000, 4, 200_000) { _, n, take -> asked.incrementAndGet(); take(ByteArray(n), n) }
        var left = 2_000_000; val b = ByteArray(100_000)
        while (left > 0) left -= r.read(b, 0, b.size)
        Thread.sleep(200)
        assertTrue("${asked.get()}", asked.get() <= 2_000_000 / 200_000 + 9)
        r.close()
    }

    @Test(timeout = 20_000) fun closingWakesAWaitingReader() {
        val r = SwiftReader(0, 5_000_000) { _, _, _ -> Thread.sleep(60_000) }
        Thread { Thread.sleep(100); r.close() }.start()
        try { r.read(ByteArray(10), 0, 10); throw AssertionError("no error") } catch (_: IOException) { }
    }

    @Test fun sizeFromTheAnswer() {
        assertEquals(1234L, SwiftReader.total("bytes 0-1/1234"))
        for (bad in listOf(null, "", "bytes 0-1/*", "1234", "bytes 0-1/0")) assertEquals(null, SwiftReader.total(bad))
    }

    @Test fun speedCountsOnlyWhileLoading() {
        var t = 0L; val m = NetMeter { t }
        assertEquals(0L, m.speed())
        m.begin(); m.begin(); t = 1000; m.got(2_500_000); m.end(); m.got(2_500_000); m.end()
        t = 60_000
        assertEquals("the pause does not count", 40_000L, m.speed())
        m.reset(); assertEquals(0L, m.speed())
    }

    @Test fun aSlowConnectionWaitsOnceAndLongEnough() {
        assertEquals("fast", 1_000L, WaitPlan.bufferMs(100_000, 40_000, 30_000, false))
        assertEquals("unknown", 2_000L, WaitPlan.bufferMs(0, 40_000, 30_000, true))
        // The Pixel: 25 of 40 Mbit/s for a clip of 30 seconds
        val wait = WaitPlan.bufferMs(25_000, 40_000, 28_000, true)
        assertTrue("$wait", wait in 11_000..14_000)
        val r = 25.0 / 40
        assertTrue("lasts to the end", wait / (1 - r) >= 28_000)
        assertEquals("a first start does not wait for ever", 8_000L, WaitPlan.bufferMs(10_000, 40_000, 3_600_000, false))
        assertTrue("fits into memory", WaitPlan.bufferMs(50_000, 200_000, 600_000, true) <= 3_200)
        assertTrue(WaitPlan.bufferMs(46_000, 40_000, 600_000, true) in 3_000..4_000)
    }

    @Test(timeout = 20_000) fun anInterruptedReaderStopsAsPlayersExpect() {
        val r = SwiftReader(0, 5_000_000) { _, _, _ -> Thread.sleep(60_000) }
        Thread.currentThread().interrupt()
        try { r.read(ByteArray(10), 0, 10); throw AssertionError("no error") } catch (_: java.io.InterruptedIOException) { }
        r.close()
    }
}
