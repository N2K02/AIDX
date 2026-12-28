@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.engine

import android.os.SystemClock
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
    private val codec: Int,
    private val format: Format,
    config: ByteArray?,
    threads: Int,
    private val maxThreads: Int,
    private val tuning: Tuning,
) : Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {

    private val lock = Object()
    private val freeInputs = ArrayDeque<DecoderInputBuffer>()
    private val lent = ArrayDeque<DecoderInputBuffer>() // handed to the renderer, not queued yet
    private val inputs = ArrayDeque<DecoderInputBuffer>()
    private val outputs = ArrayDeque<VideoDecoderOutputBuffer>()
    private val pictureClock = FrameClock(format.frameRate)
    private val frameMs get() = pictureClock.frameMs
    private val scheduler = StageScheduler(frameMs)
    private val effort = Effort(threads, maxThreads, frameMs)
    private val forecast = Forecast(frameMs)
    private val chooser = CoreChooser(if (AidxNative.available && codec != AidxNative.CODEC_AV1) AidxNative.fastCores() else 0)
    private val store = Pace.store(format.width, format.height, (format.colorInfo?.lumaBitdepth ?: 8) > 8)
    private val boost = AidxNative.boostCreate()
    private var handle = AidxNative.create(codec, maxThreads, config).also { AidxNative.setThreads(it, threads) }
    private var startUs = C.TIME_UNSET
    private var epoch = 0
    private var flushPending = false
    private var released = false
    private var skipped = 0
    private var dropping = false // pictures before the seek position are being thrown away
    private var framesOut = 0
    private var failure: DecoderException? = null

    /** A decoded picture (or the end of the video when [frame] is 0) on its way to the screen. */
    private class Item(val frame: Long, val info: LongArray, val epoch: Int, val skippedBefore: Int)
    private val enhancing = ArrayDeque<Item>()

    // Used by the enhancement thread only.
    private var npu = 0L
    private var npuTried = false
    private var npuTask = NpuTask.SHARPEN
    private var nextCheckMs = 0L

    init { EngineStats.video = "${format.sampleMimeType?.substringAfter('/')} ${format.width}x${format.height}"; EngineStats.fps = if (format.frameRate >= 1f) 1000f / frameMs else 0f }
    init { repeat(INPUTS) { freeInputs.add(DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)) } }

    private val worker = Thread(::work, "AIDX decoder").apply { priority = Thread.MAX_PRIORITY - 1 }
    private val enhancer = Thread(::enhanceLoop, "AIDX enhance").apply { priority = Thread.MAX_PRIORITY - 1 }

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
        dropEnhancing()
        while (outputs.isNotEmpty()) outputs.removeFirst().release()
        lock.notifyAll()
    }

    override fun release() {
        synchronized(lock) {
            released = true
            dropEnhancing()
            while (outputs.isNotEmpty()) outputs.removeFirst().release()
            lock.notifyAll()
        }
        worker.join()
        enhancer.join()
    }

    private fun dropEnhancing() {
        while (enhancing.isNotEmpty()) enhancing.removeFirst().let { if (it.frame != 0L) { AidxNative.freeFrame(it.frame); framesOut-- } }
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
            AidxNative.boostDestroy(boost)
            AidxNative.destroy(handle)
            handle = 0L
        }
    }

    private fun step(): Boolean {
        var input: DecoderInputBuffer? = null
        var mine = 0
        var flushNow = false
        synchronized(lock) {
            while (!released && !flushPending && (inputs.isEmpty() || framesOut >= store)) lock.wait()
            if (released) return false
            mine = epoch
            flushNow = flushPending
            flushPending = false
            if (!flushNow) input = inputs.removeFirst()
        }
        // After a seek nothing is ready yet; that is not the decoder being slow.
        if (flushNow) { AidxNative.flush(handle); forecast.forget(); pictureClock.pause(); nextBalanceMs = SystemClock.elapsedRealtime() + 150; if (effort.catchUp()) tell(SystemClock.elapsedRealtime()); return true }
        balance()
        val buffer = checkNotNull(input)
        val end = buffer.isEndOfStream
        if (end) {
            AidxNative.drain(handle)
        } else {
            val data = checkNotNull(buffer.data)
            forecast.fed(data.remaining())
            fedBytes += data.remaining(); fedPictures++
            val ok = AidxNative.decode(handle, data, data.position(), data.remaining(), buffer.timeUs)
            if (!ok) throw DecoderException("Not covered by AIDX: " + AidxNative.error(handle))
        }
        hurry()
        collect(mine)
        synchronized(lock) {
            if (mine == epoch && end) { enhancing.addLast(Item(0L, LongArray(5), mine, takeSkipped())); lock.notifyAll() }
            freeInputs.addLast(buffer)
        }
        return true
    }

    private fun newBuffer() = VideoDecoderOutputBuffer(::recycle)
    private fun takeSkipped() = skipped.also { skipped = 0 }

    private fun collect(mine: Int) {
        val info = LongArray(5)
        while (true) {
            val frame = AidxNative.next(handle, info)
            if (frame == 0L) return
            val early = synchronized(lock) { mine != epoch || released || (startUs != C.TIME_UNSET && info[2] < startUs) }
            if (early) {
                AidxNative.freeFrame(frame)
                synchronized(lock) { if (mine == epoch) { skipped++; dropping = true } }
                continue
            }
            if (info[3] != 0L) EngineStats.damaged()
            if (effort.ease == 2) pictureClock.pause()
            else if (pictureClock.picture(info[2])) {
                effort.frameMs = frameMs; scheduler.frameMs = frameMs
                EngineStats.fps = 1000f / frameMs
                EngineStats.event(SystemClock.elapsedRealtime(), "This video shows %.4g pictures a second".format(java.util.Locale.ROOT, 1000f / frameMs))
            }
            synchronized(lock) {
                if (mine != epoch || released) AidxNative.freeFrame(frame)
                else { enhancing.addLast(Item(frame, info.copyOf(), mine, takeSkipped())); framesOut++; lock.notifyAll() }
            }
        }
    }

    /** Four times a second: threads for the measured work, and less work when even all threads are too slow. */
    private fun balance() {
        val now = SystemClock.elapsedRealtime()
        if (now < nextBalanceMs) return
        val first = nextBalanceMs == 0L
        nextBalanceMs = now + 1000L / Effort.PER_SECOND
        AidxNative.work(handle, spent)
        val pictures = spent[1] - seenPictures
        if (pictures >= 3) {
            val ms = (spent[0] - seenNanos) / 1e6f / pictures
            forecast.measured(pictures.toInt(), ms)
            EngineStats.workMs = if (EngineStats.workMs == 0f) ms else EngineStats.workMs * 0.8f + ms * 0.2f
            seenNanos = spent[0]; seenPictures = spent[1]
            AidxNative.pace(handle, stages)
            EngineStats.readMs = (stages[0] - seenRead) / 1e6f / pictures
            EngineStats.drawMs = (stages[1] - seenDraw) / 1e6f / pictures
            seenRead = stages[0]; seenDraw = stages[1]
            // Pictures handed in lately are about the ones that were just finished.
            val lately = if (fedPictures == 0) 0f else fedBytes.toFloat() / fedPictures
            usual = if (usual == 0f) lately else usual * 0.9f + lately * 0.1f
            fedBytes = 0; fedPictures = 0
            if (chooser.update(effort.threads >= CoreChooser.HEAVY && !effort.catching, maxOf(EngineStats.readMs, EngineStats.drawMs), if (usual > 0f) 0.5f + 0.5f * lately / usual else 1f, tuning.thermal)) {
                EngineStats.placement = chooser.placement
                applyThreads()
                EngineStats.event(now, "Cores: ${chooser.placement.label}: ${chooser.reason}")
            }
            if (++measured % 8 == 0 && tuning.thermal < 3 && effort.ease == 0) tuning.costs.learn(codec, format.width, format.height, usual, EngineStats.workMs)
        }
        if (first) return
        val early = synchronized(lock) { dropping.also { dropping = false } }
        if (early) { if (effort.catchUp()) tell(now); return }
        var ready = 0
        var coming = emptyList<Int>()
        synchronized(lock) { ready = outputs.size + enhancing.size; coming = inputs.mapNotNull { if (it.isEndOfStream) null else it.data?.remaining() } }
        val expected = forecast.next(coming, EngineStats.workMs)
        EngineStats.expectedMs = expected
        if (!effort.update(ready, store, coming.size, expected, tuning.thermal, EngineStats.readMs > frameMs * 0.95f)) return
        tell(now)
    }
    private fun tell(now: Long) {
        applyThreads()
        AidxNative.setEase(handle, effort.ease)
        // The AV1 engine shares its work among a fixed team, whose members sleep when there is nothing to do.
        val threads = if (codec == AidxNative.CODEC_AV1) maxThreads else effort.threads
        EngineStats.threads = threads
        EngineStats.ease = effort.ease
        val saving = arrayOf("", ", no smoothing on side pictures", ", side pictures left out")[effort.ease]
        EngineStats.event(now, "CPU: $threads threads$saving: ${effort.reason}")
    }
    /** On fast cores only, more threads than cores would just take turns. */
    private fun applyThreads() {
        val few = chooser.placement == Placement.ALL_FAST
        AidxNative.setThreads(handle, if (few) effort.threads.coerceAtMost(AidxNative.fastCores() + 1) else effort.threads)
    }

    /** After every piece of video: lets Android choose the clock speed before pictures run late. */
    private fun hurry() {
        AidxNative.work(handle, spent)
        val pictures = spent[1] - hintPictures
        if (pictures <= 0) return
        AidxNative.pace(handle, stages)
        val actual = maxOf(stages[0] - hintRead, stages[1] - hintDraw) / pictures
        hintPictures = spent[1]; hintRead = stages[0]; hintDraw = stages[1]
        val ready = synchronized(lock) { outputs.size + enhancing.size }
        val target = Pace.targetMs(frameMs, ready, store, tuning.thermal)
        AidxNative.boost(boost, handle, chooser.placement.ordinal, (target * 1e6f).toLong(), actual)
    }
    private val spent = LongArray(2)
    private val stages = LongArray(2)
    private var seenRead = 0L
    private var seenDraw = 0L
    private var hintPictures = 0L
    private var hintRead = 0L
    private var hintDraw = 0L
    private var fedBytes = 0
    private var fedPictures = 0
    private var usual = 0f
    private var measured = 0
    private var seenNanos = 0L
    private var seenPictures = 0L
    private var nextBalanceMs = 0L

    private fun enhanceLoop() {
        try {
            while (true) {
                var item: Item? = null
                synchronized(lock) {
                    while (!released && enhancing.isEmpty()) lock.wait()
                    if (released) return
                    item = enhancing.removeFirst()
                }
                val it = checkNotNull(item)
                if (it.frame != 0L) enhance(it.frame, it.info[0].toInt(), it.info[1].toInt(), it.info[4] > 8)
                synchronized(lock) { publish(it) }
            }
        } catch (e: Throwable) {
            synchronized(lock) { failure = e as? DecoderException ?: DecoderException("AIDX enhancement stopped", e) }
        } finally {
            if (npu != 0L) AidxNative.npuClose(npu)
            npu = 0L
        }
    }

    private fun publish(item: Item) {
        if (item.epoch != epoch || released) {
            if (item.frame != 0L) { AidxNative.freeFrame(item.frame); framesOut-- }
            lock.notifyAll()
            return
        }
        outputs.addLast(newBuffer().apply {
            skippedOutputBufferCount = item.skippedBefore
            if (item.frame == 0L) { addFlag(C.BUFFER_FLAG_END_OF_STREAM); return@apply }
            init(item.info[2], C.VIDEO_OUTPUT_MODE_SURFACE_YUV, null)
            val f = this@AidxDecoder.format
            val (w, h) = DisplayShape.size(item.info[0].toInt(), item.info[1].toInt(), f.pixelWidthHeightRatio, f.rotationDegrees)
            initForPrivateFrame(w, h)
            format = f
            decoderPrivate = item.frame
            skippedOutputBufferCount = item.skippedBefore
        })
        EngineStats.ready = outputs.size
    }

    /** The NPU filter works on 8-bit samples; deeper pictures are sharpened by the GPU. */
    private fun enhance(frame: Long, width: Int, height: Int, deep: Boolean) {
        val planned = tuning.planned
        val mode = StageScheduler.mode(tuning.enhance, tuning.saveBattery || tuning.rest, planned)
        val now = SystemClock.elapsedRealtime()
        // The right job depends on how much the screen enlarges the picture, known after the first ones.
        if (EngineStats.screenWidth == 0) return
        val task = JOBS.pick(width, height, deep, EngineStats.screenWidth, EngineStats.screenHeight, npuTask)
        if (task != npuTask) {
            npuTask = task
            if (npu != 0L) AidxNative.npuClose(npu)
            npu = 0L; npuTried = false
            scheduler.newJob()
        }
        EngineStats.npuTask = npuTask
        if (npuTask == NpuTask.DETAIL && mode == EnhanceMode.AUTO && !npuTried && !deep) {
            npuTried = true
            val why = arrayOfNulls<String>(1)
            npu = if (Processors.npuName.isEmpty()) 0L else AidxNative.npuOpen(width, height, npuTask == NpuTask.DETAIL, why)
            if (npu == 0L) EngineStats.event(now, "NPU, ${npuTask.label}: ${why[0] ?: "not offered to apps by this phone"}")
            if (npu == 0L && npuTask == NpuTask.DETAIL) { JOBS.tooSlow(width, height); return } // the next picture asks for sharpening
            if (npu == 0L) EngineStats.npuUsable = false
        }
        if (deep) EngineStats.npuUsable = false
        val before = scheduler.switches
        // Cleaning and sharpening belong together, and only the GPU does both in one step.
        val stage = scheduler.decide(now, if (npuTask == NpuTask.SHARPEN && mode == EnhanceMode.AUTO) EnhanceMode.GPU else mode, npu != 0L && !deep, tuning.thermal, synchronized(lock) { outputs.size },
            if (tuning.saveBattery) "saving battery" else if (tuning.rest) tuning.restWhy else if (npuTask == NpuTask.SHARPEN && mode == EnhanceMode.AUTO) "one step with the clean-up" else if (planned != null) tuning.plannedWhy else "")
        if (stage == EnhanceStage.NPU) {
            val ms = AidxNative.npuRun(npu, frame)
            if (ms < 0f) EngineStats.npuUsable = false
            if (scheduler.npuTook(ms, SystemClock.elapsedRealtime()) && npuTask == NpuTask.DETAIL) {
                JOBS.tooSlow(width, height)
                EngineStats.event(now, "NPU: upscaling is too slow for this size, %.0f ms".format(java.util.Locale.ROOT, ms))
            }
            EngineStats.npuMs = scheduler.npuAverageMs
        }
        EngineStats.stage = scheduler.stage
        EngineStats.reason = scheduler.reason
        EngineStats.switches = scheduler.switches
        if (scheduler.switches != before || nextCheckMs == 0L) {
            nextCheckMs = now
            val name = if (scheduler.stage == EnhanceStage.NONE) "Sharpening off" else if (scheduler.stage == EnhanceStage.NPU) "NPU ${npuTask.label}" else "Sharpening on ${scheduler.stage}"
            EngineStats.event(now, "$name: ${scheduler.reason}")
        }
    }

    // Last, so the threads never see a field that is not set yet.
    init { worker.start(); enhancer.start() }

    private companion object {
        val JOBS = NpuJobs.shared
        const val INPUTS = 8
    }
}
