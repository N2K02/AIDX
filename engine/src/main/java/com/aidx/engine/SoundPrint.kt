package com.aidx.engine

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * Finds the opening that two episodes of a series share, by its sound. Each sixteenth of a second becomes 32 bits
 * that say how the energy moves between 33 bands. Encoding, loudness and equalizers hardly change them.
 */
object SoundPrint {
    const val RATE = 16_000
    private const val FRAME = 4096
    private const val HOP = 1024
    private const val BANDS = 33
    const val MAX_ENTRIES = 10_000
    /** Milliseconds one entry stands for. */
    const val STEP_MS = HOP * 1000.0 / RATE

    /** Turns sound that arrives in pieces into a print. */
    class Maker {
        private val window = FloatArray(FRAME) { (0.5 - 0.5 * cos(2 * PI * it / FRAME)).toFloat() }
        private val keep = FloatArray(FRAME)
        private var filled = 0
        private var before: FloatArray? = null
        private var bits = IntArray(1024)
        private var count = 0
        private val re = FloatArray(FRAME); private val im = FloatArray(FRAME)
        private val edges = IntArray(BANDS + 1) { (300.0 * (3400.0 / 300).pow(it.toDouble() / BANDS) * FRAME / RATE).toInt() }

        fun add(sound: FloatArray, n: Int) {
            var at = 0
            while (at < n) {
                val m = minOf(FRAME - filled, n - at)
                System.arraycopy(sound, at, keep, filled, m)
                at += m; filled += m
                if (filled == FRAME) { frame(); System.arraycopy(keep, HOP, keep, 0, FRAME - HOP); filled = FRAME - HOP }
            }
        }

        private fun frame() {
            for (i in 0 until FRAME) { re[i] = keep[i] * window[i]; im[i] = 0f }
            fft(re, im)
            var loud = 0f
            val e = FloatArray(BANDS) { b ->
                var s = 0f
                for (k in edges[b] until maxOf(edges[b + 1], edges[b] + 1)) s += re[k] * re[k] + im[k] * im[k]
                loud += s
                ln(s + 1e-6f)
            }
            val old = before
            var v = 0
            if (old != null && loud > QUIET) for (b in 0 until 32) if ((e[b] - e[b + 1]) - (old[b] - old[b + 1]) > 0) v = v or (1 shl b)
            before = e
            if (count == bits.size) bits = bits.copyOf(count * 2)
            bits[count++] = v // 0 marks silence, which matches nothing
        }
        fun print(): IntArray = bits.copyOf(count)
    }

    data class Match(val aMs: LongRange, val bMs: LongRange)

    /** The longest stretch both contain, or null when they share nothing that could be an opening. */
    fun shared(a: IntArray, b: IntArray, minMs: Long = 12_000, maxMs: Long = 180_000): Match? {
        if (minMs >= STEP_MS && maxMs >= 0 && a.size <= MAX_ENTRIES && b.size <= MAX_ENTRIES) {
            val native = LearnerNative.introMatch(a,b,(minMs/STEP_MS).toInt(),(maxMs/STEP_MS).toInt())
            if (native == 0L) return null
            if (native > 0L) {
                val packed = native - 1
                val startA = (packed ushr 28).toInt()
                val startB = ((packed ushr 14) and 0x3fffL).toInt()
                val length = (packed and 0x3fffL).toInt()
                if (packed ushr 42 == 0L && startA in a.indices && startB in b.indices &&
                    length >= (minMs/STEP_MS).toInt() && length <= a.size-startA &&
                    length <= b.size-startB && length * STEP_MS <= maxMs) {
                    fun range(at: Int) = (at*STEP_MS).toLong()..((at+length)*STEP_MS).toLong()
                    return Match(range(startA), range(startB))
                }
            }
        }
        return sharedReference(a,b,minMs,maxMs)
    }

    internal fun sharedReference(a:IntArray,b:IntArray,minMs:Long=12_000,maxMs:Long=180_000):Match? {
        val need = (minMs / STEP_MS).toInt()
        var best = 0; var bestA = 0; var bestB = 0
        val wrong = IntArray(WINDOW)
        for (shift in -(b.size - need)..(a.size - need)) { // a[i] against b[i - shift]
            val from = maxOf(0, shift); val to = minOf(a.size, b.size + shift)
            if (to - from < maxOf(need, best)) continue
            var sum = 0; var seen = 0; var start = -1
            for (i in from until to) {
                val x = a[i]; val y = b[i - shift]
                val w = if (x == 0 || y == 0) 16 else Integer.bitCount(x xor y)
                val slot = seen % WINDOW
                if (seen >= WINDOW) sum -= wrong[slot]
                wrong[slot] = w; sum += w; seen++
                val alike = seen >= WINDOW && sum < WINDOW * 32 * ALIKE
                if (alike && start < 0) start = i - WINDOW + 1
                if (start >= 0 && (!alike || i == to - 1)) {
                    val length = i - start - if (alike) 0 else WINDOW / 4
                    if (length > best) { best = length; bestA = start; bestB = start - shift }
                    start = -1
                }
            }
        }
        if (best < need || best * STEP_MS > maxMs) return null
        fun range(at: Int) = (at * STEP_MS).toLong()..((at + best) * STEP_MS).toLong()
        return Match(range(bestA), range(bestB))
    }

    private const val WINDOW = 48 // three seconds
    private const val ALIKE = 0.35f
    private const val QUIET = 0.02f

    internal fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val t = re[i]; re[i] = re[j]; re[j] = t; val u = im[i]; im[i] = im[j]; im[j] = u }
        }
        var len = 2
        while (len <= n) {
            val half = len / 2; val turn = n / len
            for (k in 0 until half) {
                val wr = COS[k * turn * (FRAME / n)]; val wi = -SIN[k * turn * (FRAME / n)]
                var i = k
                while (i < n) {
                    val q = i + half
                    val r = re[q] * wr - im[q] * wi; val m = re[q] * wi + im[q] * wr
                    re[q] = re[i] - r; im[q] = im[i] - m; re[i] += r; im[i] += m
                    i += len
                }
            }
            len *= 2
        }
    }
    private val COS = FloatArray(FRAME) { cos(2 * PI * it / FRAME).toFloat() }
    private val SIN = FloatArray(FRAME) { sin(2 * PI * it / FRAME).toFloat() }
}
