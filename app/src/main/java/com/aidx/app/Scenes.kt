package com.aidx.app

import kotlin.math.abs

/** Finds where a film moves to another place or mood, from small pictures taken at regular moments. Free of Android. */
internal object SceneRules {
    const val MOST = 24

    /** Time between two pictures: enough of them, but not more than a phone reads in about a minute. */
    fun step(durationMs: Long): Long = (durationMs / 480).coerceIn(4_000, 15_000)

    /** Colours of a picture and roughly where they are: 4 x 4 x 4 colours, and the brightness of 3 x 2 areas. */
    fun describe(px: IntArray, w: Int, h: Int): FloatArray =
        SceneNative.describe(px,w,h) ?: describeReference(px,w,h)

    internal fun describeReference(px: IntArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(70)
        val areas = IntArray(6)
        for (y in 0 until h) for (x in 0 until w) {
            val p = px[y * w + x]
            val r = p shr 16 and 255; val g = p shr 8 and 255; val b = p and 255
            out[(r shr 6) * 16 + (g shr 6) * 4 + (b shr 6)] += 1f / (w * h)
            val a = y * 2 / h * 3 + x * 3 / w
            out[64 + a] += (r * 0.21f + g * 0.72f + b * 0.07f) / 255f; areas[a]++
        }
        for (a in 0 until 6) out[64 + a] = out[64 + a] / areas[a].coerceAtLeast(1) * 0.5f
        return out
    }

    /** Beginnings of scenes in milliseconds, 0 first. Quick cuts within a scene do not count, because several pictures are compared. */
    fun starts(pictures: List<Pair<Long, FloatArray>>, durationMs: Long): List<Long> =
        SceneNative.starts(pictures,durationMs) ?: startsReference(pictures,durationMs)

    internal fun startsReference(pictures: List<Pair<Long, FloatArray>>, durationMs: Long): List<Long> {
        if (pictures.size < 12) return emptyList()
        val n = pictures.size
        val change = FloatArray(n)
        for (i in 2 until n - 1) {
            val before = mean(pictures, maxOf(0, i - SPAN), i); val after = mean(pictures, i, minOf(n, i + SPAN))
            var d = 0f
            for (k in before.indices) d += abs(before[k] - after[k])
            // The moment itself must change too, not only the surroundings.
            var here = 0f
            for (k in before.indices) here += abs(pictures[i].second[k] - pictures[i - 1].second[k])
            change[i] = d + 0.5f * here
        }
        val usual = change.average().toFloat()
        val spread = kotlin.math.sqrt(change.map { (it - usual) * (it - usual) }.average()).toFloat()
        val gap = maxOf(75_000L, durationMs / (MOST + 6)).coerceAtMost(durationMs / 4)
        val picked = ArrayList<Long>()
        for (i in change.indices.sortedByDescending { change[it] }) {
            if (picked.size >= MOST - 1 || change[i] < usual + 0.6f * spread || change[i] < 0.25f) break
            val at = pictures[i].first
            if (at >= gap && durationMs - at >= gap / 2 && picked.none { abs(it - at) < gap }) picked += at
        }
        return if (picked.isEmpty()) emptyList() else listOf(0L) + picked.sorted()
    }

    private fun mean(p: List<Pair<Long, FloatArray>>, from: Int, to: Int): FloatArray {
        val m = FloatArray(p[0].second.size)
        for (i in from until to) for (k in m.indices) m[k] += p[i].second[k] / (to - from)
        return m
    }
    private const val SPAN = 5
}
