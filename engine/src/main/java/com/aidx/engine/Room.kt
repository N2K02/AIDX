package com.aidx.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.tanh

/** What the sound comes out of. Places in a room need to know that; anything unknown is left alone. */
enum class Listening(val label: String) {
    HEADPHONES("headphones"), SPEAKER("phone speakers"), OTHER("");

    companion object {
        /** From Android's AudioDeviceInfo types and names of all outputs that play at the moment. */
        fun of(outputs: List<Pair<Int, String>>): Listening {
            val kinds = outputs.map { (type, name) ->
                when (type) {
                    3, 4, 22, 26 -> HEADPHONES // wired headset and headphones, USB headset, Bluetooth LE headset
                    8 -> if (NOT_ON_A_HEAD.containsMatchIn(name)) OTHER else HEADPHONES // Bluetooth does not say what it is
                    2, 24 -> SPEAKER
                    else -> OTHER
                }
            }.distinct()
            return kinds.singleOrNull() ?: OTHER
        }

        /** Before Android 13 the phone only tells what is connected, not what plays. Whatever is plugged in wins over its own speaker. */
        fun connected(outputs: List<Pair<Int, String>>): Listening {
            val outside = outputs.filter { it.first !in OWN }
            return if (outside.isEmpty()) SPEAKER else of(outside)
        }

        private val OWN = setOf(1, 2, 18, 24, 25) // earpiece, speakers, telephony, and the phone's own remote mix
        private val NOT_ON_A_HEAD = Regex("speaker|soundbar|boom|\\bcar\\b|\\btv\\b|home|nest|echo", RegexOption.IGNORE_CASE)
    }
}

/**
 * Puts the sound of a film around the listener.
 *
 * Headphones: every channel gets a place, as loudspeakers in a room would have. What makes a place audible is that
 * sound reaches the far ear later and duller, and that walls send a little of it back. Surround channels go beside and
 * behind. The phone's own speakers are too close together, so there the difference between left and right grows.
 *
 * Voices stay as they are: what both channels share, and the centre channel, is passed on without any filter.
 * How much room is added follows the recording: little for talk, more for scenes with space, less where the recording has plenty.
 */
class Room {
    @Volatile var wanted = true
    @Volatile var listening = Listening.OTHER
    /** Android itself places the channels, for example with head tracking. Doing it twice would blur everything. */
    @Volatile var leaveToAndroid = false
    /** How far open the recording is, 0 for one voice in the middle to 1. */
    @Volatile var open = 0f; private set
    /** Somebody speaks, 0 to 1. Rooms make talk harder to follow, so there is less of it then. */
    @Volatile var talk = 0f
    val active get() = wanted && !leaveToAndroid && listening != Listening.OTHER

    private var rate = 48_000
    private var channels = 2
    private var mode = Listening.OTHER
    private var amount = 0f
    private var level = 0f
    private var middle = 0f
    private var side = 0f
    private var front = Place(48_000, 0.26f, 1f, 0.2f)
    private var sides = emptyArray<Place>()
    private var wallL = Line(1); private var wallR = Line(1)
    private var tapsL = IntArray(4); private var tapsR = IntArray(4)
    private val soft = FloatArray(4)
    private var smooth = 0f; private var low = 0f; private var cut = 0f
    private var bass = 0f; private var treble = 0f; private var bassK = 0f; private var trebleK = 0f

    fun configure(rate: Int, channels: Int) {
        this.rate = rate.coerceAtLeast(8000); this.channels = channels
        reset()
    }

    /** After a seek nothing of the old place may be heard. */
    fun reset() {
        front = Place(rate, 0.26f, 1f, 0.2f)
        // Pairs in Android's order after left, right, centre and bass: two behind, then two beside. A 5.1 film has its pair in between.
        sides = when (channels) {
            4, 5, 6 -> arrayOf(Place(rate, 0.55f, 0.9f, 0.14f), Place(rate, 0.55f, 0.9f, 0.14f))
            7 -> arrayOf(Place(rate, 0.02f, 0.5f, 0.5f), Place(rate, 0.02f, 0.5f, 0.5f), Place(rate, 0.65f, 1.05f, 0.12f), Place(rate, 0.65f, 1.05f, 0.12f))
            8 -> arrayOf(Place(rate, 0.37f, 0.6f, 0.16f), Place(rate, 0.37f, 0.6f, 0.16f), Place(rate, 0.65f, 1.05f, 0.12f), Place(rate, 0.65f, 1.05f, 0.12f))
            else -> emptyArray()
        }
        wallL = Line(rate / 20); wallR = Line(rate / 20)
        for (i in 0..3) { tapsL[i] = (LEFT_MS[i] * rate / 1000).toInt(); tapsR[i] = (RIGHT_MS[i] * rate / 1000).toInt() }
        soft.fill(0f); bass = 0f; treble = 0f
        smooth = 1 - exp(-2 * PI * 4500 / rate).toFloat(); low = 1 - exp(-2 * PI * 180 / rate).toFloat()
        bassK = 1 - exp(-2 * PI * 300 / rate).toFloat(); trebleK = 1 - exp(-2 * PI * 6000 / rate).toFloat()
        cut = 1 - exp(-1.0 / (rate * 1.5)).toFloat()
        level = 0f; middle = 0f; side = 0f
    }

    /**
     * [film] holds [frames] frames with all channels, [out] the same in two channels, which this replaces.
     * [voice] is how far voices are lifted, as in [Voices.strength].
     */
    fun process(film: ShortArray, frames: Int, out: ShortArray, voice: Float) {
        val now = if (active) listening else Listening.OTHER
        if (amount == 0f && mode != now) { mode = now; reset() }
        if (mode == Listening.OTHER) return
        val goal = if (mode == now) 1f else 0f
        val step = 1f / (rate * 0.3f)
        val n = channels
        val surround = n > 2 && mode == Listening.HEADPHONES
        val c = if (n == 3 || n >= 5) 2 else -1
        val rest = if (c < 0) 2 else if (n >= 6) 4 else 3
        val k = voice.coerceIn(0f, 1f)
        val centre = HALF * (1 + 1.1f * k)
        val around = HALF * (1 - 0.45f * k)
        val total = if (n > 2) 1 / (1 + (if (c >= 0) HALF else 0f) * 0.5f + if (n > rest) HALF * 0.35f else 0f) else 1f
        for (f in 0 until frames) {
            val dryL = out[f * 2] / 32768f
            val dryR = out[f * 2 + 1] / 32768f
            if (amount != goal) amount = if (goal > amount) minOf(goal, amount + step) else maxOf(goal, amount - step)
            val i = f * n
            val l = if (surround) film[i] / 32768f * total else dryL
            val r = if (surround) film[i + 1] / 32768f * total else dryR
            val m = (l + r) * 0.5f
            val s = (l - r) * 0.5f
            middle += cut * (m * m - middle); side += cut * (s * s - side)
            var left: Float
            var right: Float
            if (mode == Listening.SPEAKER) {
                bass += bassK * (s - bass); treble += trebleK * (s - bass - treble)
                val wide = s + treble * WIDER
                left = m + wide; right = m - wide
            } else {
                // Left and right in front. Written for the difference alone, so what both share stays exactly as it is.
                val d = 0.35f * s + 0.75f * front.difference(s)
                left = m + d; right = m - d
                var echoL = s + m * 0.3f
                var echoR = -s + m * 0.3f
                if (surround) {
                    if (c >= 0) { val v = film[i + c] / 32768f * centre * total; left += v; right += v; echoL += v * 0.2f; echoR += v * 0.2f }
                    if (n >= 6) { val v = film[i + 3] / 32768f * BASS * total; left += v; right += v }
                    var at = rest; var p = 0
                    while (at < n) {
                        // One channel alone is straight behind and reaches both ears.
                        val alone = n - rest == 1 || n == 7 && at == 4
                        val a = film[i + at] / 32768f * around * total * if (alone) HALF else 1f
                        val b = if (alone) a else film[i + ++at] / 32768f * around * total
                        val x = sides[p]; val y = sides[p + 1]
                        x.push(a); y.push(b)
                        left += x.near + y.far; right += y.near + x.far
                        echoL += a; echoR += b
                        at++; p += 2
                    }
                }
                // The walls: a few soft repeats, different for each ear, without rumble.
                wallL.push(echoL); wallR.push(echoR)
                var a = 0f; var b = 0f
                for (t in 0..3) { a += (if (t % 2 == 0) wallR else wallL)[tapsL[t]] * FADE[t]; b += (if (t % 2 == 0) wallL else wallR)[tapsR[t]] * FADE[t] }
                soft[0] += smooth * (a - soft[0]); soft[1] += smooth * (b - soft[1])
                soft[2] += low * (soft[0] - soft[2]); soft[3] += low * (soft[1] - soft[3])
                level += cut * (walls(open, surround) * (1 - 0.6f * talk) - level)
                left += (soft[0] - soft[2]) * level; right += (soft[1] - soft[3]) * level
            }
            out[f * 2] = limit(dryL + (left - dryL) * amount)
            out[f * 2 + 1] = limit(dryR + (right - dryR) * amount)
        }
        open = if (middle + side < 1e-7f) 0f else side / (middle + side)
    }

    /** One loudspeaker: the ear on its side hears it first, the other [ms] later and duller. */
    private class Place(rate: Int, ms: Float, private val bright: Float, private val dull: Float) {
        private val line = Line(rate / 1000 + 4)
        private val late = ms * rate / 1000
        private val whole = late.toInt(); private val part = late - whole
        private val k = 2f * rate; private val w = 2 * 343f / 0.0875f
        private val pole = (w - k) / (w + k)
        private var nx = 0f; private var fx = 0f
        var near = 0f; private set
        var far = 0f; private set
        fun push(x: Float) {
            line.push(x)
            val d = line[whole] * (1 - part) + line[whole + 1] * part
            near = shelf(x, nx, near, bright); nx = x
            far = shelf(d, fx, far, dull); fx = d
        }
        fun difference(x: Float): Float { push(x); return near - far }
        private fun shelf(x: Float, before: Float, y: Float, high: Float) = ((w + high * k) * x + (w - high * k) * before) / (w + k) - pole * y
    }

    private class Line(length: Int) {
        private val data = FloatArray(Integer.highestOneBit(length + 1) * 2)
        private var at = 0
        fun push(x: Float) { at = (at + 1) and (data.size - 1); data[at] = x }
        operator fun get(back: Int) = data[(at - back) and (data.size - 1)]
    }

    companion object {
        private const val HALF = 0.7071f
        private const val BASS = 0.6f
        private const val WIDER = 0.8f
        private val LEFT_MS = floatArrayOf(11.3f, 17.9f, 26.7f, 37.1f)
        private val RIGHT_MS = floatArrayOf(13.1f, 19.7f, 29.3f, 41.3f)
        private val FADE = floatArrayOf(0.6f, 0.45f, 0.35f, 0.25f)

        /** Strength of the walls for a recording that is [open] so far. */
        fun walls(open: Float, surround: Boolean): Float = when {
            open < 0.02f -> 0.12f
            open < 0.15f -> 0.12f + (open - 0.02f) / 0.13f * 0.33f
            open < 0.4f -> 0.45f
            else -> (0.45f - (open - 0.4f)).coerceAtLeast(0.2f)
        } * if (surround) 0.8f else 1f

        /** Straight up to 80 %, then bending, so loud moments never crack. */
        internal fun limit(x: Float): Short {
            val m = abs(x)
            val y = if (m <= KNEE) x else (KNEE + (1 - KNEE) * tanh((m - KNEE) / (1 - KNEE))) * if (x < 0) -1 else 1
            return Math.round(y * 32767f).coerceIn(-32768, 32767).toShort()
        }
        private const val KNEE = 0.8f
    }
}
