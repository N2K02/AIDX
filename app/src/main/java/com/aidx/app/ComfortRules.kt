package com.aidx.app

import kotlin.math.floor

/** When to try again after the connection broke, in growing steps, for about four minutes. */
internal class Reconnect {
    private var tries = 0
    val trying: Boolean get() = tries > 0
    /** Milliseconds to wait before the next try, or null when it is time to ask the user. */
    fun next(): Long? = STEPS.getOrNull(tries++)
    fun worked() { tries = 0 }

    companion object {
        private val STEPS = listOf(500L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 30_000L, 30_000L, 60_000L, 60_000L)
        /** [code] is Media3's error number, [status] the web server's answer if there was one. */
        fun worthIt(uri: String, code: Int, status: Int?): Boolean {
            val scheme = uri.substringBefore("://", "").lowercase()
            if (scheme !in setOf("http", "https", "smb", "rtsp")) return false
            return when (code) {
                2004 -> status != null && (status >= 500 || status == 408 || status == 429)
                2000, 2001, 2002 -> true
                else -> false
            }
        }
    }
}

/** Two fingers enlarge the picture; it can be moved but never leaves the screen. */
internal data class Zoom(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    val on: Boolean get() = scale > 1f
}

internal object ZoomRules {
    const val MOST = 6f
    /** [factor] by the fingers around the point [fx], [fy] and moved by [dx], [dy], all in pixels from the middle of the picture. */
    fun pinch(z: Zoom, factor: Float, fx: Float, fy: Float, dx: Float, dy: Float, w: Int, h: Int): Zoom {
        if (!(factor > 0f) || w <= 0 || h <= 0) return z
        val s = (z.scale * factor).coerceIn(1f, MOST)
        val real = s / z.scale
        return hold(Zoom(s, fx - (fx - z.x) * real + dx, fy - (fy - z.y) * real + dy), w, h)
    }
    fun hold(z: Zoom, w: Int, h: Int): Zoom {
        val a = w * (z.scale - 1) / 2; val b = h * (z.scale - 1) / 2
        return Zoom(z.scale, z.x.coerceIn(-a, a), z.y.coerceIn(-b, b))
    }
    /** Almost the normal size becomes exactly the normal size. */
    fun settle(z: Zoom): Zoom = if (z.scale < 1.06f) Zoom() else z
}

/** Moves picture by picture, counted from the picture that is really on the screen. */
internal object FrameStep {
    /** Where to go so that the neighbour of the picture at [shownUs] appears: the player shows the first one at or after that time. */
    fun target(shownUs: Long, fps: Float, forward: Boolean): Long {
        if (forward) return shownUs / 1000 + 1
        val us = 1_000_000.0 / if (fps in 1f..480f) fps else 25f
        return floor((shownUs - 1.5 * us) / 1000).toLong().coerceAtLeast(0)
    }
}

/** What other apps hand over when something is shared with AIDX. */
internal object SharedText {
    private val address = Regex("""(?i)\b(?:https?|rtsp)://[^\s<>"']+""")
    /** The address in a shared text, preferring one that is clearly a video. */
    fun link(text: String?): String? {
        val all = address.findAll(text.orEmpty()).map { it.value.trimEnd('.', ',', ')', ';', '!', '?', ']') }.mapNotNull(StreamLink::parse).toList()
        return all.firstOrNull { VideoFiles.mime(it.substringBefore('#')) != null } ?: all.firstOrNull()
    }
}
