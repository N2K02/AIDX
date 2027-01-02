package com.aidx.app

import com.aidx.app.ArneTelemetry.*

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** How fast the network really is while something is being loaded, and how large the current file is. */
internal class NetMeter(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var active = 0
    private var since = 0L
    private var busyMs = 0L
    private var bytes = 0L
    /** Size of the file that is playing; 0 when unknown. */
    @Volatile var fileBytes = 0L
    @Volatile var demandKbps = 0L
    private var mobileBytes = 0L
    private var defaultBytes = 0L
    private var wifiBytes = 0L
    @Synchronized fun pathBytes(n:Int,mobile:Boolean,wifi:Boolean=false) { if(n>0) { if(mobile) mobileBytes+=n else if(wifi)wifiBytes+=n else defaultBytes+=n } }
    @Synchronized fun paths():Pair<Long,Long> = defaultBytes to mobileBytes
    @Synchronized fun routeBytes():Triple<Long,Long,Long> = Triple(defaultBytes,wifiBytes,mobileBytes)

    @Synchronized fun begin() { if (active++ == 0) since = clock() }
    @Synchronized fun end() { settle(); active = (active - 1).coerceAtLeast(0) }
    @Synchronized fun got(n: Int) { bytes += n; settle() }
    /** Kilobits a second; 0 while too little was loaded to tell. */
    @Synchronized fun speed(): Long { settle(); return if (busyMs < 400 || bytes < 400_000) 0 else bytes * 8 / busyMs }
    @Synchronized fun reset() { busyMs = 0; bytes = 0; fileBytes = 0; demandKbps = 0; mobileBytes = 0; defaultBytes = 0; wifiBytes = 0; since = clock() }

    private fun settle() {
        val now = clock()
        if (active > 0) busyMs += now - since
        since = now
        if (busyMs > 20_000) { busyMs /= 2; bytes /= 2 } // the last seconds count most
    }
}

/** How much must be loaded before playing, so that a slow connection means one wait instead of many. */
internal object WaitPlan {
    /** [speed] and [need] in kilobits a second, 0 when unknown. The answer is in milliseconds of video. */
    fun bufferMs(speed: Long, need: Long, leftMs: Long, again: Boolean): Long {
        val usual = if (again) 2_000L else 1_000L
        if (speed <= 0 || need <= 0 || leftMs <= 0) return usual
        val pace = speed * 0.9f / need
        if (pace >= 1.15f) return usual
        val most = if (again) 20_000L else 8_000L
        val room = MEMORY_BITS / need // milliseconds of video that fit
        return if (pace >= 1f) maxOf(usual, minOf(4_000L, leftMs, room)) else (leftMs * (1 - pace)).toLong().coerceIn(usual, maxOf(usual, minOf(most, room)))
    }
    private const val MEMORY_BITS = 640_000_000L // 80 MB
}

/**
 * Reads one stretch of a file over several connections at once and hands the bytes out in order.
 *
 * Far-away servers send little on a single connection, whatever the line could do. It starts with one, because
 * players first look around in a file, and adds the others once the reading goes on. A server that refuses them gets fewer.
 */
internal class SwiftReader(
    private val from: Long, private val end: Long, private val connections: Int = 4, private val piece: Int = 2_000_000,
    private val pauseMs: Long = 300, private val meter: NetMeter? = null,
    private val adapt: ((Int) -> Int)? = null, private val aligned: Boolean = false, private val fetch: Fetch,
) {
    /** Loads [length] bytes at [position], giving them to [take] until it returns false. Throws when it cannot. */
    fun interface Fetch { fun load(position: Long, length: Int, take: (ByteArray, Int) -> Boolean) }

    private class Piece(val at: Long, val size: Int) { val data = ByteArray(size); var filled = 0; var read = 0; var error: IOException? = null }

    private val lock = Object()
    private val pieces = ArrayDeque<Piece>()
    private var next = from
    private var allowed = 1
    private var running = 0
    private var passed = 0L
    private var closed = false
    private val pool: ExecutorService = Executors.newFixedThreadPool(connections) { Thread(it, "aidx net").apply { isDaemon = true } }

    init { synchronized(lock) { more() } }

    /** Up to [n] bytes; -1 at the end. */
    fun read(out: ByteArray, offset: Int, n: Int): Int {
        if (n == 0) return 0
        synchronized(lock) {
            while (true) {
                if (closed) throw IOException("closed")
                val p = pieces.firstOrNull()
                if (p == null && next >= end) return -1
                val here = if (p == null) 0 else minOf(n, p.filled - p.read) // no piece: the next one is about to start
                if (p != null && here > 0) {
                    System.arraycopy(p.data, p.read, out, offset, here)
                    p.read += here; passed += here
                    if (p.read == p.size) {
                        pieces.removeFirst()
                        if (!refused && passed >= WARM) allowed = adapt?.invoke(allowed)?.coerceIn(1, connections) ?: connections
                    }
                    more()
                    return here
                }
                p?.error?.let { throw it }
                try { lock.wait() } catch (e: InterruptedException) { throw InterruptedIOException() } // the player gave up on this place
            }
        }
    }
    private var refused = false

    fun close() {
        synchronized(lock) { closed = true; pieces.clear(); lock.notifyAll() }
        pool.shutdownNow()
    }

    /** Starts what is allowed; never more than two pieces per connection wait in memory. */
    private fun more() {
        while (!closed && next < end && running < allowed && pieces.size < allowed * 2) {
            val requested = if(aligned) RangeLayout.length(next,end,next==from,piece) else minOf(if(next==from) FIRST.coerceAtMost(piece) else piece,(end-next).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            val p = Piece(next, requested)
            next += p.size; pieces.addLast(p); running++
            pool.execute { work(p) }
        }
    }

    private fun work(p: Piece) {
        var tries = 0
        meter?.begin()
        try {
            while (true) {
                val before = p.filled
                try {
                    fetch.load(p.at + p.filled, p.size - p.filled) { b, n ->
                        synchronized(lock) {
                            val m = minOf(n, p.size - p.filled)
                            if (!closed) { System.arraycopy(b, 0, p.data, p.filled, m); p.filled += m; lock.notifyAll() }
                            meter?.got(m)
                            !closed && p.filled < p.size
                        }
                    }
                    if (p.filled == p.size) return
                    throw IOException("The server stopped early")
                } catch (e: Exception) {
                    synchronized(lock) {
                        if (closed) return
                        if (e is RangeRejected) { ArneDiagnostics.log.event(Event.BLOCK,Purpose.PLAYBACK,Reason.RANGE_REJECTED); refused = true; allowed = 1; p.error = e; lock.notifyAll(); return }
                        if (running > 1) { refused = true; allowed = (allowed / 2).coerceAtLeast(1) } // perhaps it was too much at once
                        if (p.filled > before) tries = 0
                        ArneDiagnostics.log.event(Event.FALLBACK,Purpose.PLAYBACK,Reason.RETRY)
                        if (++tries >= TRIES) { p.error = e as? IOException ?: IOException(e); lock.notifyAll(); return }
                    }
                    try { Thread.sleep(pauseMs * tries) } catch (_: InterruptedException) { return }
                }
            }
        } finally {
            meter?.end()
            synchronized(lock) { running--; more(); lock.notifyAll() }
        }
    }

    companion object {
        const val FIRST = 500_000
        const val WARM = 1_000_000L
        const val TRIES = 4
        /** The whole size from "bytes 0-99/1234"; null when the server does not tell. */
        fun total(contentRange: String?): Long? = contentRange?.substringAfterLast('/', "")?.trim()?.toLongOrNull()?.takeIf { it > 0 }
    }
}
