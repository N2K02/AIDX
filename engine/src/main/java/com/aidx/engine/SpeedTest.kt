package com.aidx.engine

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.nio.ByteBuffer

/** Decodes public test clips as fast as possible. Runs on the caller's thread and takes some seconds per clip. */
object SpeedTest {
    private class Sample(val data: ByteBuffer, val timeUs: Long)

    fun run(clip: SpeedClips.Clip): SpeedResult {
        check(AidxNative.available) { "AIDX's decoder is not available on this phone" }
        val samples = ArrayList<Sample>()
        val x = MediaExtractor()
        val format: MediaFormat
        try {
            x.setDataSource(clip.url)
            val track = (0 until x.trackCount).first { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
            format = x.getTrackFormat(track)
            x.selectTrack(track)
            val room = ByteBuffer.allocateDirect(8 shl 20)
            var total = 0L
            while (samples.size < PICTURES && total < MOST_BYTES) {
                room.clear()
                val n = x.readSampleData(room, 0)
                if (n < 0) break
                room.position(0).limit(n)
                samples += Sample(ByteBuffer.allocateDirect(n).put(room), x.sampleTime)
                total += n
                if (!x.advance()) break
            }
        } finally { x.release() }
        check(samples.isNotEmpty()) { "The clip could not be read" }
        val codec = checkNotNull(AidxVideoRenderer.codecOf(format.getString(MediaFormat.KEY_MIME))) { "Not a format AIDX decodes" }
        val config = listOf("csd-0", "csd-1").mapNotNull { format.getByteBuffer(it) }.map { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
            .takeIf { it.isNotEmpty() }?.reduce { a, b -> a + b }
        val free = decode(codec, config, samples, Placement.ANYWHERE)
        val fast = decode(codec, config, samples, Placement.ALL_FAST)
        return SpeedResult(format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT), SpeedClips.rate(samples.map { it.timeUs }), free.first, fast.first, free.second + fast.second)
    }

    /** Pictures a second, and how many were damaged. */
    private fun decode(codec: Int, config: ByteArray?, samples: List<Sample>, placement: Placement): Pair<Float, Int> {
        val threads = Processors.maxThreads(Runtime.getRuntime().availableProcessors())
        val decoder = AidxNative.create(codec, threads, config)
        val boost = AidxNative.boostCreate()
        try {
            AidxNative.setThreads(decoder, threads)
            val info = LongArray(5)
            var pictures = 0
            var damaged = 0
            fun take() { while (true) { val f = AidxNative.next(decoder, info); if (f == 0L) return; AidxNative.freeFrame(f); pictures++; if (info[3] != 0L) damaged++ } }
            val start = SystemClock.elapsedRealtimeNanos()
            for (s in samples) {
                AidxNative.boost(boost, decoder, placement.ordinal, 5_000_000L, 20_000_000L) // as fast as it can
                check(AidxNative.decode(decoder, s.data, 0, s.data.capacity(), s.timeUs)) { AidxNative.error(decoder) }
                take()
            }
            AidxNative.drain(decoder)
            take()
            return pictures * 1e9f / (SystemClock.elapsedRealtimeNanos() - start) to damaged
        } finally {
            AidxNative.boostDestroy(boost)
            AidxNative.destroy(decoder)
        }
    }

    private const val PICTURES = 240
    private const val MOST_BYTES = 48_000_000L
}
