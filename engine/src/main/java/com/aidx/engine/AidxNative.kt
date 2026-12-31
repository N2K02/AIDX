package com.aidx.engine

import android.view.Surface
import java.nio.ByteBuffer

/** Raw bridge to the C++ core. Handles are native pointers owned by the caller. */
internal object AidxNative {
    val available: Boolean = runCatching { System.loadLibrary("aidx") }.isSuccess

    const val CODEC_H264 = 0
    const val CODEC_MJPEG = 1
    const val CODEC_HEVC = 2
    const val CODEC_VP9 = 3
    const val CODEC_AV1 = 4
    const val CODEC_MPEG2 = 5
    const val CODEC_MPEG4 = 6

    external fun create(codec: Int, threads: Int, config: ByteArray?): Long
    external fun destroy(decoder: Long)
    external fun decode(decoder: Long, data: ByteBuffer, offset: Int, size: Int, timeUs: Long): Boolean
    external fun setThreads(decoder: Long, threads: Int)
    /** Saves work: 0 nothing, 1 no smoothing on side pictures, 2 leaves side pictures out. */
    external fun setEase(decoder: Long, level: Int)
    /** Fills [out] with processor nanoseconds spent and pictures finished since the start. */
    external fun work(decoder: Long, out: LongArray)
    /** Fills [out] with the real nanoseconds spent reading and drawing since the start. */
    external fun pace(decoder: Long, out: LongArray)
    external fun boostCreate(): Long
    external fun boostDestroy(boost: Long)
    /** Tells Android how long a picture may take and took, and which cores to use, see [Placement]. */
    external fun boost(boost: Long, decoder: Long, placement: Int, targetNanos: Long, actualNanos: Long)
    external fun fastCores(): Int
    external fun drain(decoder: Long)
    external fun flush(decoder: Long)
    external fun error(decoder: Long): String
    external fun next(decoder: Long, info: LongArray): Long
    external fun freeFrame(frame: Long)
    external fun probeH264(config: ByteArray): String?
    external fun probeHevc(config: ByteArray): String?
    external fun probeAv1(config: ByteArray): String?

    external fun screenCreate(): Long
    external fun screenDestroy(screen: Long)
    /** [showAtNs] is the moment the picture is due on the clock of System.nanoTime, or 0 for at once. */
    external fun screenDraw(screen: Long, frame: Long, surface: Surface, sharpen: Float, degrees: Int, look: FloatArray, space: Int, transfer: Int, showAtNs: Long): String?

    /** The texture that receives the video chip's pictures, or 0. All chip calls belong to one thread. */
    external fun chipOpen(screen: Long): Int
    external fun chipDraw(screen: Long, texture: Int, place: FloatArray, width: Int, height: Int, surface: Surface, sharpen: Float, look: FloatArray, showAtNs: Long, extras: Boolean, enlarge: Int): String?
    /** Fills [out] with the state of the NPU's upscaler (0 idle, 1 testing, 2 ready, 3 refused), its milliseconds per picture and the tests so far. */
    external fun screenUpscaler(screen: Long, out: FloatArray)
    external fun chipPark(screen: Long)
    /** Fills [out] with the strength of the clean-up (-1: not judged yet), the milliseconds judging took, and 1 when the NPU did it. */
    external fun screenJudge(screen: Long, out: FloatArray)

    /** Fills [out] with the four numbers of the colour repair and how soft the video is. */
    external fun screenColour(screen: Long, out: FloatArray)

    /** The picture's size on the screen, what was measured in the scene (false: nothing yet), and the black [bars] inside the video. */
    external fun screenSeen(screen: Long, size: IntArray, scene: FloatArray, bars: FloatArray): Boolean

    external fun npuName(): String
    external fun npuOpen(): Long
    external fun npuState(npu: Long, out: FloatArray)
    external fun npuTest(npu: Long, frame: Long)
    external fun npuClose(npu: Long)
    external fun npuRun(npu: Long, frame: Long): Float
}
