package com.aidx.engine

import android.view.Surface
import java.nio.ByteBuffer

/** Raw bridge to the C++ core. Handles are native pointers owned by the caller. */
internal object AidxNative {
    val available: Boolean = runCatching { System.loadLibrary("aidx") }.isSuccess

    const val CODEC_H264 = 0
    const val CODEC_MJPEG = 1

    external fun create(codec: Int, threads: Int, config: ByteArray?): Long
    external fun destroy(decoder: Long)
    external fun decode(decoder: Long, data: ByteBuffer, offset: Int, size: Int, timeUs: Long): Boolean
    external fun setThreads(decoder: Long, threads: Int)
    external fun drain(decoder: Long)
    external fun flush(decoder: Long)
    external fun error(decoder: Long): String
    external fun next(decoder: Long, info: LongArray): Long
    external fun freeFrame(frame: Long)
    external fun probeH264(config: ByteArray): String?

    external fun screenCreate(): Long
    external fun screenDestroy(screen: Long)
    external fun screenDraw(screen: Long, frame: Long, surface: Surface, sharpen: Float, degrees: Int, look: FloatArray): String?

    external fun npuName(): String
    external fun npuOpen(width: Int, height: Int, why: Array<String?>): Long
    external fun npuClose(npu: Long)
    external fun npuRun(npu: Long, frame: Long): Float
}
