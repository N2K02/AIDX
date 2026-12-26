package com.aidx.engine

import java.util.concurrent.atomic.AtomicLong

/** Live figures from the AIDX pipeline, written by its threads and read by the interface. */
object EngineStats {
    data class Event(val atMs: Long, val text: String)

    private val nanos = AtomicLong()
    private val inputs = AtomicLong()
    private val corrupt = AtomicLong()
    private val events = ArrayDeque<Event>()
    /** Receives every processor decision, for Logcat. */
    @Volatile var listener: ((String) -> Unit)? = null
    @Volatile var stage = EnhanceStage.NONE
    @Volatile var threads = 0
    @Volatile var ready = 0
    @Volatile var switches = 0
    @Volatile var npuMs = 0f
    @Volatile var reason = ""
    @Volatile var gpuNote = ""
    /** False once the NPU refused or failed in this video. */
    @Volatile var npuUsable = true

    fun reset() {
        nanos.set(0); inputs.set(0); corrupt.set(0)
        stage = EnhanceStage.NONE; npuMs = 0f; reason = ""; gpuNote = ""; ready = 0; switches = 0; npuUsable = true
    }
    fun decoded(ns: Long) { nanos.addAndGet(ns); inputs.incrementAndGet() }
    fun damaged() { corrupt.incrementAndGet() }
    fun event(nowMs: Long, text: String) {
        synchronized(events) { events.addFirst(Event(nowMs, text)); while (events.size > 30) events.removeLast() }
        listener?.invoke(text)
    }
    /** Newest first. */
    fun history(): List<Event> = synchronized(events) { events.toList() }

    val damagedFrames: Long get() = corrupt.get()
    /** Average milliseconds of work per frame on the decoding thread. */
    val decodeMs: Float get() = inputs.get().let { if (it == 0L) 0f else nanos.get() / 1e6f / it }
}
