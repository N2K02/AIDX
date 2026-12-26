package com.aidx.engine

import java.io.Closeable
import java.io.File

/** One spoken phrase. Times are positions in the video. */
data class SpokenLine(val startMs: Long, val endMs: Long, val text: String)

internal object SpeechNative {
    /** The library uses 16-bit float and dot-product instructions; loading it on an older chip would crash. */
    val available: Boolean by lazy {
        val x86 = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "x86_64"
        val cpu = runCatching { File("/proc/cpuinfo").readText() }.getOrDefault("")
        (x86 || SpeechRules.capable(cpu)) && runCatching { System.loadLibrary("aidx_speech") }.isSuccess
    }
    external fun open(path: String): Long
    external fun close(speech: Long)
    external fun cancel(speech: Long)
    external fun transcribe(speech: Long, pcm: FloatArray, count: Int, threads: Int, language: String, translate: Boolean): ByteArray?
}

/** Offline speech recognition. Not thread-safe except for [cancel]. */
class SpeechEngine private constructor(private val handle: Long) : Closeable {
    data class Result(val language: String, val lines: List<SpokenLine>)

    /** Null when cancelled or failed. [language] is a code such as "en", or "auto". */
    fun transcribe(pcm: FloatArray, count: Int, offsetMs: Long, threads: Int, language: String, translate: Boolean): Result? =
        SpeechNative.transcribe(handle, pcm, count, threads, language, translate)?.let { SpeechRules.parse(String(it, Charsets.UTF_8), offsetMs, count / 16L) }
    fun cancel() = SpeechNative.cancel(handle)
    override fun close() = SpeechNative.close(handle)

    companion object {
        val available: Boolean get() = SpeechNative.available
        fun open(model: File): SpeechEngine? = if (!available || !model.isFile) null else SpeechNative.open(model.path).takeIf { it != 0L }?.let(::SpeechEngine)
    }
}

object SpeechRules {
    /** Threads for listening. [busy]: AIDX's own decoder needs most of the processor at the same time. */
    fun threads(cores: Int, thermal: Int, busy: Boolean): Int = when {
        thermal >= 2 || busy -> 2
        else -> cores / 2 + 1
    }.coerceIn(1, 5.coerceAtMost(cores))

    fun capable(cpuInfo: String): Boolean =
        cpuInfo.lineSequence().filter { it.startsWith("Features") }.toList().let { l -> l.isNotEmpty() && l.all { "asimddp" in it && "asimdhp" in it } }

    fun parse(text: String, offsetMs: Long, lengthMs: Long): SpeechEngine.Result {
        val rows = text.split('\n')
        val lines = rows.drop(1).mapNotNull { row ->
            val f = row.split('\t', limit = 4)
            val a = f.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val b = f.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            val silence = f.getOrNull(2)?.toIntOrNull() ?: return@mapNotNull null
            val words = f.getOrNull(3)?.trim().orEmpty()
            if (silence > 70 || !isSpeech(words) || a >= lengthMs) null
            else SpokenLine(offsetMs + a, offsetMs + b.coerceIn(a + 300, maxOf(a + 300, lengthMs)), words)
        }
        return SpeechEngine.Result(rows.first().trim(), withoutLoops(lines))
    }

    /** Drops sound descriptions such as "[Music]" and lines without a single letter. */
    fun isSpeech(text: String): Boolean = text.any(Char::isLetterOrDigit) && !Regex("^[\\[(♪*].*[\\])♪*]$").matches(text)

    /** Recognisers sometimes repeat one phrase over silence; keep it at most twice in a row. */
    fun withoutLoops(lines: List<SpokenLine>): List<SpokenLine> =
        lines.filterIndexed { i, l -> i < 2 || lines[i - 1].text != l.text || lines[i - 2].text != l.text }

    /**
     * Where to cut a block of sound so no word is split: the quietest 200 ms in its last third.
     * Samples are 16 kHz.
     */
    fun cut(pcm: FloatArray, count: Int): Int {
        val step = 3200
        if (count < step * 6) return count
        var best = count
        var quiet = Float.MAX_VALUE
        var at = count * 2 / 3
        while (at + step <= count) {
            var sum = 0f
            for (i in at until at + step) sum += pcm[i] * pcm[i]
            if (sum <= quiet) { quiet = sum; best = at + step / 2 }
            at += step / 2
        }
        return best
    }
}
