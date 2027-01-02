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
    fun transcribe(pcm: FloatArray, count: Int, offsetMs: Long, threads: Int, language: String, translate: Boolean): Result? {
        if (!SpeechRules.validInput(pcm.size,count,offsetMs,threads,language)) return null
        return SpeechNative.transcribe(handle, pcm, count, threads, language, translate)
            ?.takeIf { it.size<=SpeechRules.MAX_TEXT }
            ?.let { SpeechRules.parse(String(it, Charsets.UTF_8), offsetMs, count / 16L) }
    }
    fun cancel() = SpeechNative.cancel(handle)
    override fun close() = SpeechNative.close(handle)

    companion object {
        val available: Boolean get() = SpeechNative.available
        fun open(model: File): SpeechEngine? = if (!available || !model.isFile) null else SpeechNative.open(model.path).takeIf { it != 0L }?.let(::SpeechEngine)
    }
}

object SpeechRules {
    internal const val MAX_PCM=24*16000
    internal const val MAX_TEXT=200_000
    const val MAX_POSITION_MS=30L*24*60*60*1000
    fun mayListen(thermal:Int, privatePlayback:Boolean) = !privatePlayback && thermal in 0..2
    private val lang = Regex("^[a-z]{2,3}$|^auto$")
    internal fun validInput(size:Int,count:Int,offsetMs:Long,threads:Int,language:String):Boolean =
        count in 1..minOf(size,MAX_PCM) && offsetMs in 0..MAX_POSITION_MS-count/16L &&
            threads in 1..5 && lang.matches(language)
    private val nonSpeech = Regex("^[\\[(♪*].*[\\])♪*]$")

    /** Threads for listening. [busy]: AIDX's own decoder needs most of the processor at the same time. */
    fun threads(cores: Int, thermal: Int, busy: Boolean): Int = when {
        thermal >= 2 || busy -> 2
        else -> cores / 2 + 1
    }.coerceIn(1, cores.coerceIn(1,5))

    fun capable(cpuInfo: String): Boolean =
        cpuInfo.lineSequence().filter { it.startsWith("Features") }.toList().let { l -> l.isNotEmpty() && l.all { row -> val features=row.substringAfter(':').trim().split(Regex("\\s+")); "asimddp" in features && "asimdhp" in features } }

    fun parse(text: String, offsetMs: Long, lengthMs: Long): SpeechEngine.Result {
        if (text.length>MAX_TEXT || lengthMs !in 1..24_000 || offsetMs !in 0..MAX_POSITION_MS-lengthMs)
            return SpeechEngine.Result("auto",emptyList())
        val rows = text.lineSequence().take(1025).toList()
        val lines = rows.drop(1).mapNotNull { row ->
            val f = row.split('\t', limit = 4)
            val a = f.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val b = f.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            val silence = f.getOrNull(2)?.toIntOrNull() ?: return@mapNotNull null
            val words = f.getOrNull(3)?.trim().orEmpty()
            if (silence !in 0..70 || !isSpeech(words) || a !in 0 until lengthMs || b<=a) null
            else SpokenLine(offsetMs+a,offsetMs+b.coerceIn(minOf(a+300,lengthMs),lengthMs),words)
        }
        return SpeechEngine.Result(rows.first().trim().takeIf(lang::matches) ?: "auto",withoutLoops(lines))
    }

    /** Drops sound descriptions such as "[Music]" and lines without a single letter. */
    fun isSpeech(text:String):Boolean = text.any(Char::isLetterOrDigit) && !nonSpeech.matches(text)

    /** Recognisers sometimes repeat one phrase over silence; keep it at most twice in a row. */
    fun withoutLoops(lines: List<SpokenLine>): List<SpokenLine> =
        lines.filterIndexed { i, l -> i < 2 || lines[i - 1].text != l.text || lines[i - 2].text != l.text }

    /**
     * Where to cut a block of sound so no word is split: the quietest 200 ms in its last third.
     * Samples are 16 kHz.
     */
    fun cut(pcm: FloatArray, count: Int): Int {
        val n=count.coerceIn(0,minOf(pcm.size,MAX_PCM))
        if(n<3200*6) return n
        return LearnerNative.cut(pcm,n) ?: cutReference(pcm,n)
    }

    internal fun cutReference(pcm:FloatArray,count:Int):Int {
        val n=count.coerceIn(0,minOf(pcm.size,MAX_PCM))
        val step=3200; val hop=step/2
        if(n<step*6)return n
        var at=n*2/3
        if(at+step>n)return n
        var sum=0.0;var bad=0
        fun change(v:Float,sign:Int){
            if(!v.isFinite())bad+=sign else sum += sign*v.toDouble()*v
        }
        for(k in at until at+step)change(pcm[k],1)
        var best=n;var quiet=Double.MAX_VALUE
        while(true){
            val energy=sum.coerceAtLeast(0.0)
            if(bad==0&&energy<=quiet){quiet=energy;best=at+hop}
            val next=at+hop
            if(next+step>n)break
            for(k in at until next)change(pcm[k],-1)
            for(k in at+step until next+step)change(pcm[k],1)
            at=next
        }
        return best
    }
}

/** Pure pause state: thermal cancellation of a live native inference makes that
 * context disposable; only the worker may close/reopen it after cooling. */
class SpeechPauseGate {
    private var running=false
    private var restart=false
    @Synchronized fun begin(thermal:Int,privatePlayback:Boolean):Boolean {
        if(running||restart||!SpeechRules.mayListen(thermal,privatePlayback))return false
        running=true;return true
    }
    @Synchronized fun restrict(thermal:Int):Boolean {
        if(!running||restart||SpeechRules.mayListen(thermal,false))return false
        restart=true;return true
    }
    @Synchronized fun end(){running=false}
    @Synchronized fun restartRequested()=restart
    @Synchronized fun takeRestart():Boolean {
        if(running||!restart)return false
        restart=false;return true
    }
}
