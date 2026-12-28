package com.aidx.engine

import java.util.concurrent.atomic.AtomicLong

/** Live figures from the AIDX pipeline, written by its threads and read by the interface. */
object EngineStats {
    data class Event(val atMs: Long, val text: String)

    private val corrupt = AtomicLong()
    private val events = ArrayDeque<Event>()
    /** Receives every processor decision, for Logcat. */
    @Volatile var listener: ((String) -> Unit)? = null
    @Volatile var stage = EnhanceStage.NONE
    @Volatile var threads = 0
    /** Processor time per picture, all threads together. */
    @Volatile var workMs = 0f
    /** Real time per picture: reading the data, drawing it, and handing it to the screen. */
    @Volatile var readMs = 0f
    @Volatile var drawMs = 0f
    @Volatile var screenMs = 0f
    @Volatile var placement = Placement.ANYWHERE
    @Volatile var video = ""
    /** Pictures a second as measured from their time stamps; 0 when nothing is known yet. */
    @Volatile var fps = 0f
    /** What the forecast expects for the pictures that come next. */
    @Volatile var expectedMs = 0f
    /** How much work the decoder saves, see [Effort.ease]. */
    @Volatile var ease = 0
    @Volatile var ready = 0
    @Volatile var switches = 0
    @Volatile var npuMs = 0f
    @Volatile var reason = ""
    @Volatile var gpuNote = ""
    @Volatile var npuTask = NpuTask.SHARPEN
    /** Size of the picture on the screen, kept from video to video. */
    @Volatile var screenWidth = 0
    @Volatile var screenHeight = 0
    /** Black borders inside the video: left, top, right, bottom, and 1 when known. */
    @Volatile var bars: FloatArray? = null
    /** What AI colour measured in the current scene. */
    @Volatile var scene: FloatArray? = null
    /** What AIDX adds to the video chip's pictures; null while the chip draws by itself or does not play. */
    @Volatile var chip: ChipWork? = null
    /** Strength of the clean-up (-1: not judged yet), milliseconds the judge needed, and 1 when the NPU did it. */
    @Volatile var judge = floatArrayOf(-1f, 0f, 0f)
    /** Milliseconds the NPU needs to enlarge one picture of the video chip; 0 while it does not. */
    @Volatile var upscaleMs = 0f
    /** What AI colour measures and corrects right now, for finding problems. */
    @Volatile var colour: FloatArray? = null
    fun colours(): String {
        val s = scene; val c = colour
        if (s == null || c == null || s.size < 11 || c.size < 11) return ""
        return "colours: light %.2f %.2f %.2f %.2f %.2f, mean %.2f, colourful %.3f, greys %.2f | black %.3f white %.3f cast %.3f %.3f gamma %.2f saturation %.2f clarity %.2f vivid %.2f haze %.2f%s".format(
            java.util.Locale.ROOT, s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[10], c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8], if (c[10] > 0f) ", P3" else "")
    }
    /** False once the NPU refused or failed in this video. */
    @Volatile var npuUsable = true

    fun reset() {
        corrupt.set(0); workMs = 0f; expectedMs = 0f; ease = 0
        readMs = 0f; drawMs = 0f; screenMs = 0f; placement = Placement.ANYWHERE; video = ""
        stage = EnhanceStage.NONE; npuMs = 0f; reason = ""; gpuNote = ""; ready = 0; switches = 0; npuUsable = true
        npuTask = NpuTask.SHARPEN; scene = null; colour = null; upscaleMs = 0f; bars = null; fps = 0f; judge = floatArrayOf(-1f, 0f, 0f)
    }
    fun damaged() { corrupt.incrementAndGet() }
    fun event(nowMs: Long, text: String) {
        synchronized(events) { events.addFirst(Event(nowMs, text)); while (events.size > 30) events.removeLast() }
        listener?.invoke(text)
    }
    /** One line for Logcat: where the time goes. */
    fun stages() = "%s, %.4g pictures a second, reading %.1f ms, drawing %.1f ms, screen %.1f ms a picture, %s".format(java.util.Locale.ROOT, video, fps, readMs, drawMs, screenMs, placement.label)
    /** Newest first. */
    fun history(): List<Event> = synchronized(events) { events.toList() }

    val damagedFrames: Long get() = corrupt.get()
}
