package com.aidx.app

import kotlin.math.abs

/** Playback decisions without Android classes, so every rule can be tested directly. */

internal enum class DragKind { SEEK, BRIGHTNESS, VOLUME }

internal object GestureRules {
    private const val EDGE = 0.07f
    private const val FULL_WIDTH_SEEK_MS = 90_000f

    /** Null while the finger has not moved far enough, or when it started on a system gesture edge. */
    fun classify(startX: Float, startY: Float, dx: Float, dy: Float, width: Int, height: Int, slop: Float): DragKind? {
        if (width <= 0 || height <= 0 || maxOf(abs(dx), abs(dy)) < slop) return null
        if (startY < height * EDGE || startY > height * (1 - EDGE)) return null
        return if (abs(dx) > abs(dy)) DragKind.SEEK else if (startX < width / 2f) DragKind.BRIGHTNESS else DragKind.VOLUME
    }

    /** One swipe ends at the phone's full volume; only the next one goes louder, so nobody is surprised by it. */
    fun loudest(start: Float, canBoost: Boolean) = if (canBoost && start > 0.99f) 2f else 1f

    /** [most] above 1 lets the volume go on into the boost. */
    fun level(start: Float, dy: Float, height: Int, most: Float = 1f): Float = (start - dy / (height * 0.7f)).coerceIn(0f, most)

    fun seekTarget(startMs: Long, dx: Float, width: Int, durationMs: Long): Long {
        val target = startMs + (dx / width * FULL_WIDTH_SEEK_MS).toLong()
        return target.coerceIn(0, if (durationMs > 0) durationMs else Long.MAX_VALUE)
    }

    /** -1 rewinds, 1 forwards, 0 plays or pauses. */
    fun doubleTap(x: Float, width: Int): Int = if (x < width / 3f) -1 else if (x > width * 2 / 3f) 1 else 0
}

/** [ratio]: a fixed shape, for videos that state a wrong one. */
internal enum class Aspect(val label: String, val ratio: Float? = null) { FIT("Fit"), CROP("Crop"), STRETCH("Stretch"), TV("4:3", 4 / 3f), WIDE("16:9", 16 / 9f), DOUBLE("2:1", 2f), CINEMA("2.39:1", 2.39f);
    fun next(): Aspect = entries[(ordinal + 1) % entries.size]
}

internal object LeaveRules {
    /** A video that still loads, or whose connection is being made again, belongs to the ones that play. [state] is Media3's: 2 loads, 3 is ready. */
    fun underway(wanted: Boolean, state: Int, reconnecting: Boolean): Boolean = wanted && (state == 2 || state == 3 || reconnecting)
}

internal object PipRules {
    /** Android accepts shapes between 1:2.39 and 2.39:1 only. Returned as width to height in thousandths. */
    fun shape(width: Int, height: Int, pixelRatio: Float): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 16 to 9
        val r = (width * (if (pixelRatio > 0) pixelRatio else 1f) / height).coerceIn(0.42f, 2.38f)
        return (r * 1000).toInt() to 1000
    }

    fun autoEnter(enabled: Boolean, playing: Boolean, locked: Boolean): Boolean = enabled && playing && !locked
}

internal class AbRepeat {
    var a: Long? = null; private set
    var b: Long? = null; private set

    /** First press marks A, second marks B, third clears. A point before A moves A instead. */
    fun press(positionMs: Long) {
        val start = a
        LocalMediaNative.rule(1,start?:0,positionMs,flags=(if(start!=null)1 else 0) or (if(b!=null)2 else 0))?.let {
            when(it){0L->a=positionMs;1L->b=positionMs;2L->clear()}
            return
        }
        when {
            start == null -> a = positionMs
            b != null -> clear()
            positionMs < start + 500 -> a = positionMs
            else -> b = positionMs
        }
    }
    fun clear() { a = null; b = null }
    fun jump(positionMs: Long): Long? {
        val start = a ?: return null
        val end = b ?: return null
        LocalMediaNative.rule(2,start,end,positionMs)?.let{return it.takeIf{v->v>=0}}
        return if (positionMs >= end || positionMs < start - 1_000) start else null
    }
    val label: String get() = if (a == null) "Off" else if (b == null) "A set, press again for B" else "On"
}

internal class SleepTimer {
    var deadlineMs: Long? = null; private set
    fun start(nowMs: Long, minutes: Int) {
        val native=LocalMediaNative.rule(3,nowMs,minutes.toLong())
        deadlineMs=if(native!=null)native.takeIf{it>=0}else if(minutes>0)nowMs+minutes*60_000L else null
    }
    fun fired(nowMs: Long): Boolean = deadlineMs?.let { LocalMediaNative.rule(4,it,nowMs)?.let{v->v==1L}?: (nowMs>=it) }
        .also{if(it==true)deadlineMs=null}==true
    fun minutesLeft(nowMs: Long): Int? = deadlineMs?.let { LocalMediaNative.rule(5,it,nowMs)?.toInt()?: ((it-nowMs+59_999)/60_000).toInt().coerceAtLeast(0) }
}

internal object SubtitleFiles {
    fun mimeOf(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        "srt" -> "application/x-subrip"
        "vtt" -> "text/vtt"
        "ass", "ssa" -> "text/x-ssa"
        "ttml", "xml", "dfxp" -> "application/ttml+xml"
        else -> null
    }
}

internal object StreamLink {
    private val schemes = setOf("http", "https", "rtsp")

    /** A cleaned-up address, or null when AIDX cannot open it. */
    fun parse(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        val full = if ("://" in t) t else "https://$t"
        val host = full.substringAfter("://").substringBefore('/').substringAfterLast('@').substringBefore(':')
        return full.takeIf { it.substringBefore("://").lowercase() in schemes && (host == "localhost" || '.' in host || host.startsWith("[")) }
    }

    fun title(url: String): String {
        val path = url.substringAfter("://").substringBefore('?').substringBefore('#')
        return path.substringAfterLast('/').ifEmpty { path.substringBefore('/') }
    }
}

internal object TimeText {
    fun clock(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        val tail = "%02d:%02d".format(java.util.Locale.ROOT, s / 60 % 60, s % 60)
        return if (s >= 3600) "${s / 3600}:$tail" else tail
    }
    fun signed(ms: Long): String = (if (ms < 0) "-" else "+") + clock(abs(ms))
}
