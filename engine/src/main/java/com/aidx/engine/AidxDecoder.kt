@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.engine

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer

/**
 * Runs the native decoder on its own thread. Frames leave in display order with their own
 * timestamps, which Media3's SimpleDecoder (one output per input) cannot express.
 */
internal class AidxDecoder(
    codec: Int,
    private val format: Format,
    config: ByteArray?,
    threads: Int,
    private val enhance: () -> EnhanceMode,
) : Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {

    private val lock = Object()
    private val freeInputs = ArrayDeque<DecoderInputBuffer>()
    private val lent = ArrayDeque<DecoderInputBuffer>() // handed to the renderer, not queued yet
    private val inputs = ArrayDeque<DecoderInputBuffer>()
    private val outputs = ArrayDeque<VideoDecoderOutputBuffer>()
    private val frameMs = Processors.frameMs(format.frameRate)
    private val governor = NpuGovernor()
    private var handle = AidxNative.create(codec, threads, config)
    private var startUs = C.TIME_UNSET
    private var epoch = 0
    private var flushPending = false
    private var released = false
    private var skipped = 0
    private var framesOut = 0
    private var failure: DecoderException? = null

    // Used by the worker thread only.
    private var npu = 0L
    private var npuTried = false

    init { repeat(INPUTS) { freeInputs.add(DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)) } }

    private val worker = Thread(::work, "AIDX decoder").apply { priority = Thread.MAX_PRIORITY - 1; start() }

    override fun getName() = "AIDX"

    override fun setOutputStartTimeUs(outputStartTimeUs: Long) = synchronized(lock) { startUs = outputStartTimeUs }

    override fun dequeueInputBuffer(): DecoderInputBuffer? = synchronized(lock) {
        failure?.let { throw it }
        freeInputs.removeFirstOrNull()?.also { it.clear(); lent.addLast(it) }
    }

    override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) = synchronized(lock) {
        failure?.let { throw it }
        lent.remove(inputBuffer)
        inputs.addLast(inputBuffer)
        lock.notifyAll()
    }

    override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? = synchronized(lock) {
        failure?.let { throw it }
        outputs.removeFirstOrNull()
    }

    override fun flush() = synchronized(lock) {
        epoch++
        flushPending = true
        skipped = 0
        freeInputs.addAll(lent)
        freeInputs.addAll(inputs)
        lent.clear()
        inputs.clear()
        while (outputs.isNotEmpty()) outputs.removeFirst().release()
        lock.notifyAll()
    }

    override fun release() {
        synchronized(lock) {
            released = true
            while (outputs.isNotEmpty()) outputs.removeFirst().release()
            lock.notifyAll()
        }
        worker.join()
    }

    private fun recycle(buffer: VideoDecoderOutputBuffer) = synchronized(lock) {
        if (buffer.decoderPrivate != 0L) {
            AidxNative.freeFrame(buffer.decoderPrivate)
            buffer.decoderPrivate = 0L
            framesOut--
        }
        lock.notifyAll()
    }

    private fun work() {
        try {
            while (step()) { /* one input at a time */ }
        } catch (e: Throwable) {
            synchronized(lock) { failure = e as? DecoderException ?: DecoderException("AIDX decoder stopped", e) }
        } finally {
            if (npu != 0L) AidxNative.npuClose(npu)
            AidxNative.destroy(handle)
            handle = 0L
        }
    }

    private fun step(): Boolean {
        var input: DecoderInputBuffer? = null
        var mine = 0
        var flushNow = false
        synchronized(lock) {
            while (!released && !flushPending && (inputs.isEmpty() || framesOut >= MAX_FRAMES)) lock.wait()
            if (released) return false
            mine = epoch
            flushNow = flushPending
            flushPending = false
            if (!flushNow) input = inputs.removeFirst()
        }
        if (flushNow) { AidxNative.flush(handle); return true }
        val buffer = checkNotNull(input)
        val end = buffer.isEndOfStream
        if (end) {
            AidxNative.drain(handle)
        } else {
            val data = checkNotNull(buffer.data)
            val t = System.nanoTime()
            val ok = AidxNative.decode(handle, data, data.position(), data.remaining(), buffer.timeUs)
            EngineStats.decoded(System.nanoTime() - t)
            if (!ok) throw DecoderException("Not covered by AIDX: " + AidxNative.error(handle))
        }
        collect(mine)
        synchronized(lock) {
            if (mine == epoch && end) {
                outputs.addLast(newBuffer().apply { addFlag(C.BUFFER_FLAG_END_OF_STREAM); skippedOutputBufferCount = takeSkipped() })
            }
            freeInputs.addLast(buffer)
        }
        return true
    }

    private fun newBuffer() = VideoDecoderOutputBuffer(::recycle)
    private fun takeSkipped() = skipped.also { skipped = 0 }

    private fun collect(mine: Int) {
        val info = LongArray(4)
        while (true) {
            val frame = AidxNative.next(handle, info)
            if (frame == 0L) return
            val early = synchronized(lock) { mine != epoch || released || (startUs != C.TIME_UNSET && info[2] < startUs) }
            if (early) {
                AidxNative.freeFrame(frame)
                synchronized(lock) { if (mine == epoch) skipped++ }
                continue
            }
            if (info[3] != 0L) EngineStats.damaged()
            enhanceOnNpu(frame, info[0].toInt(), info[1].toInt())
            synchronized(lock) {
                if (mine != epoch || released) {
                    AidxNative.freeFrame(frame)
                } else {
                    outputs.addLast(newBuffer().apply {
                        init(info[2], C.VIDEO_OUTPUT_MODE_SURFACE_YUV, null)
                        val f = this@AidxDecoder.format
                        val (w, h) = DisplayShape.size(info[0].toInt(), info[1].toInt(), f.pixelWidthHeightRatio, f.rotationDegrees)
                        initForPrivateFrame(w, h)
                        format = this@AidxDecoder.format
                        decoderPrivate = frame
                        skippedOutputBufferCount = takeSkipped()
                    })
                    framesOut++
                }
            }
        }
    }

    private fun enhanceOnNpu(frame: Long, width: Int, height: Int) {
        val mode = enhance()
        if (mode == EnhanceMode.AUTO && !npuTried) {
            npuTried = true
            val why = arrayOfNulls<String>(1)
            npu = if (Processors.npuName.isEmpty()) 0L else AidxNative.npuOpen(width, height, why)
            EngineStats.npuNote = if (npu != 0L) "" else why[0] ?: "no neural processor reported by Android"
        }
        var stage = Processors.stage(mode, npu != 0L)
        if (stage == EnhanceStage.NPU) {
            val ms = AidxNative.npuRun(npu, frame)
            if (!governor.record(ms, frameMs)) {
                EngineStats.npuNote = if (ms < 0) "the NPU stopped responding" else "too slow for this video (%.1f ms)".format(governor.averageMs)
                AidxNative.npuClose(npu)
                npu = 0L
                if (ms < 0) stage = EnhanceStage.GPU
            }
            EngineStats.npuMs = governor.averageMs
        }
        EngineStats.stage = stage
    }

    private companion object {
        const val INPUTS = 8
        const val MAX_FRAMES = 8
    }
}
