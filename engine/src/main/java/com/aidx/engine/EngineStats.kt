package com.aidx.engine

import java.util.concurrent.atomic.AtomicLong

/** Live figures from the AIDX pipeline, written by its threads and read by the interface. */
object EngineStats {
    private val nanos = AtomicLong()
    private val inputs = AtomicLong()
    private val corrupt = AtomicLong()
    @Volatile var stage = EnhanceStage.NONE
    @Volatile var threads = 0
    @Volatile var npuMs = 0f
    @Volatile var npuNote = ""
    @Volatile var gpuNote = ""

    fun reset() {
        nanos.set(0); inputs.set(0); corrupt.set(0)
        stage = EnhanceStage.NONE; npuMs = 0f; npuNote = ""; gpuNote = ""
    }
    fun decoded(ns: Long) { nanos.addAndGet(ns); inputs.incrementAndGet() }
    fun damaged() { corrupt.incrementAndGet() }

    val damagedFrames: Long get() = corrupt.get()
    /** Average milliseconds of work per frame on the decoding thread. */
    val decodeMs: Float get() = inputs.get().let { if (it == 0L) 0f else nanos.get() / 1e6f / it }
}
