@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.inspector.MediaExtractorCompat
import androidx.media3.extractor.DefaultExtractorsFactory
import com.aidx.engine.SoundDecoder
import com.aidx.engine.SoundFormats
import com.aidx.engine.SpeechEngine
import com.aidx.engine.SpeechRules
import com.aidx.engine.SpeechPauseGate
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest

internal enum class SpeechModel(val label: String, val file: String, val megabytes: Int) {
    FAST("Fast", "ggml-tiny-q5_1.bin", 32), BALANCED("Balanced", "ggml-base-q5_1.bin", 60), PRECISE("Precise", "ggml-small-q5_1.bin", 190);
    val url: String get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$file"
}

/** Free Whisper models. Downloaded once when the user asks, then everything stays on the phone. */
internal class SpeechModels(context: Context) {
    private val folder = File(context.applicationContext.filesDir, "speech").apply { mkdirs() }
    fun file(m: SpeechModel) = File(folder, m.file)
    fun ready(m: SpeechModel) = file(m).isFile
    fun remove(m: SpeechModel) = file(m).delete()

    /** Blocks. The download is checked against the checksum the model host publishes. */
    fun download(m: SpeechModel, progress: (Int) -> Unit, cancelled: () -> Boolean) {
        val part = File(folder, m.file + ".part")
        try {
            var sum: String? = null
            var address = m.url
            repeat(6) {
                val c = (URL(address).openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 30_000 }
                try {
                    c.getHeaderField("X-Linked-ETag")?.trim('"')?.takeIf { it.length == 64 }?.let { sum = it }
                    if (c.responseCode in 300..399) {
                        address = URL(URL(address), c.getHeaderField("Location") ?: throw IOException("Bad redirect")).toString()
                        if (!address.startsWith("https://")) throw IOException("Unsafe redirect")
                        return@repeat
                    }
                    if (c.responseCode != 200) throw IOException("Server answered ${c.responseCode}")
                    val digest = MessageDigest.getInstance("SHA-256")
                    val total = c.contentLengthLong
                    var done = 0L
                    c.inputStream.use { input ->
                        part.outputStream().use { out ->
                            val b = ByteArray(128 * 1024)
                            while (true) {
                                if (cancelled()) throw IOException("Cancelled")
                                val n = input.read(b)
                                if (n < 0) break
                                out.write(b, 0, n); digest.update(b, 0, n)
                                done += n
                                if (total > 0) progress((done * 100 / total).toInt())
                            }
                        }
                    }
                    if (total > 0 && done != total) throw IOException("Download was cut short")
                    val got = digest.digest().joinToString("") { "%02x".format(it) }
                    if (sum == null || !sum.equals(got, true)) throw IOException("The file did not pass its checksum")
                    if (!part.renameTo(file(m))) throw IOException("Could not save the model")
                    return
                } finally { c.disconnect() }
            }
            throw IOException("Too many redirects")
        } finally { part.delete() }
    }
}

/** Lets Android's extractor and frame reader use any address AIDX can play, network shares included. */
internal class StreamSource(private val sources: DataSource.Factory, private val uri: Uri) : MediaDataSource() {
    private var source: DataSource? = null
    private var at = -1L
    private var length = -1L

    @Synchronized override fun getSize(): Long {
        if (length < 0) { val s = sources.createDataSource(); length = try { s.open(DataSpec(uri)) } finally { s.close() }; if (length == C.LENGTH_UNSET.toLong()) length = -1 }
        return length
    }
    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (getSize() in 0..position) return -1
        val ahead = position - at
        if (source == null || ahead != 0L) {
            source?.close()
            source = sources.createDataSource().also { it.open(DataSpec.Builder().setUri(uri).setPosition(position).build()) }
            at = position
        }
        val n = checkNotNull(source).read(buffer, offset, size)
        if (n < 0) return -1
        at += n
        return n
    }
    @Synchronized override fun close() { source?.close(); source = null; at = -1 }
}

/** Packets of a file's sound track. Android's reader is quick; Media3's also knows the formats Android leaves out. */
private interface Packets : AutoCloseable {
    val count: Int
    fun format(i: Int): MediaFormat
    fun select(i: Int)
    fun unselect(i: Int)
    fun seek(us: Long)
    fun read(to: ByteBuffer): Int
    val timeUs: Long
    fun advance()
}

private class PhonePackets(sources: DataSource.Factory, uri: Uri) : Packets {
    private val input = StreamSource(sources, uri)
    private val x = MediaExtractor().apply { try { setDataSource(input) } catch (e: Exception) { release(); input.close(); throw e } }
    override val count get() = x.trackCount
    override fun format(i: Int) = x.getTrackFormat(i)
    override fun select(i: Int) = x.selectTrack(i)
    override fun unselect(i: Int) = x.unselectTrack(i)
    override fun seek(us: Long) = x.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    override fun read(to: ByteBuffer) = x.readSampleData(to, 0)
    override val timeUs get() = x.sampleTime
    override fun advance() { x.advance() }
    override fun close() { x.release(); input.close() }
}

private class PlayerPackets(sources: DataSource.Factory, uri: Uri) : Packets {
    private val x = MediaExtractorCompat(DefaultExtractorsFactory(), sources).apply { setDataSource(uri, 0) }
    override val count get() = x.trackCount
    override fun format(i: Int) = x.getTrackFormat(i)
    override fun select(i: Int) = x.selectTrack(i)
    override fun unselect(i: Int) = x.unselectTrack(i)
    override fun seek(us: Long) = x.seekTo(us, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
    override fun read(to: ByteBuffer) = x.readSampleData(to, 0)
    override val timeUs get() = x.sampleTime
    override fun advance() { x.advance() }
    override fun close() = x.release()
}

/** Reads a stretch of the sound track as 16 kHz mono samples. Dolby and DTS go through AIDX's own decoder. */
internal class SoundReader(sources: DataSource.Factory, uri: Uri) : AutoCloseable {
    private val input: Packets
    private val track: Int?
    init {
        val phone = runCatching { PhonePackets(sources, uri) }.getOrNull()
        val first = phone?.let(::sound)
        if (phone != null && first != null) { input = phone; track = first }
        else { phone?.close(); input = PlayerPackets(sources, uri); track = sound(input) }
    }
    val hasSound: Boolean get() = track != null

    private fun mime(p: Packets, i: Int) = p.format(i).getString(MediaFormat.KEY_MIME).orEmpty()
    private fun phoneCan(mime: String) = runCatching { MediaCodec.createDecoderByType(mime).release() }.isSuccess
    private fun playable(mime: String) = SoundDecoder.can(mime) || phoneCan(mime)
    private fun sound(p: Packets): Int? = (0 until p.count).filter { mime(p, it).startsWith("audio/") }.firstOrNull { playable(mime(p, it)) }

    /** Fills [out] from [startMs]; returns the number of samples. Fewer than requested means the sound ended. */
    fun read(startMs: Long, out: FloatArray, stop: () -> Boolean): Int {
        val index = track ?: return 0
        input.select(index)
        input.seek(startMs * 1000)
        val mixer = SoundMixer(out, startMs * 1000)
        try {
            val format = input.format(index)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (SoundFormats.ours(mime) || !phoneCan(mime)) own(format, mixer, stop) else phone(format, mixer, stop)
        } finally { input.unselect(index) }
        return mixer.count
    }

    private fun own(format: MediaFormat, mixer: SoundMixer, stop: () -> Boolean) {
        val config = format.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
        val decoder = SoundDecoder.open(format.getString(MediaFormat.KEY_MIME), config, format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) ?: throw IOException("The sound could not be opened")
        decoder.use { d ->
            val packet = ByteBuffer.allocateDirect(1 shl 18)
            var sound = ByteBuffer.allocateDirect(1 shl 16)
            while (!stop() && !mixer.full) {
                packet.clear()
                val n = input.read(packet)
                if (n < 0) break
                val time = input.timeUs
                input.advance()
                val size = d.decode(packet, 0, n)
                if (size == 0) continue
                if (sound.capacity() < size) sound = ByteBuffer.allocateDirect(size)
                d.take(sound)
                mixer.add(sound, 0, size, d.channels, d.rate, false, time)
            }
        }
    }

    private fun phone(format: MediaFormat, mixer: SoundMixer, stop: () -> Boolean) {
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME).orEmpty())
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var fed = false
            while (!stop() && !mixer.full) {
                if (!fed) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = input.read(checkNotNull(codec.getInputBuffer(i)))
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                        else { codec.queueInputBuffer(i, 0, n, input.timeUs, 0); input.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o >= 0) {
                    if (info.size > 0) {
                        val f = codec.outputFormat
                        val float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        mixer.add(checkNotNull(codec.getOutputBuffer(o)), info.offset, info.size, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), f.getInteger(MediaFormat.KEY_SAMPLE_RATE), float, info.presentationTimeUs)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    override fun close() = input.close()
}

/** Mixes any channel layout down to mono and resamples to 16 kHz by averaging. */
internal class SoundMixer(private val out: FloatArray, private val startUs: Long) {
    var count = 0; private set
    val full: Boolean get() = count >= out.size
    private var sum = 0.0
    private var parts = 0

    fun add(data: ByteBuffer, offset: Int, size: Int, channels: Int, rate: Int, float: Boolean, timeUs: Long) {
        if(channels !in 1..32||rate !in 1..384000||offset<0||size<0||
            offset>data.limit()-size)return
        val delta=runCatching{Math.subtractExact(timeUs,startUs)}.getOrNull()?:return
        // Avoid overflowing decoded timestamps. Far-ahead slots fill only the
        // bounded output; far-behind slots are skipped.
        if(delta < -1_000_000_000_000L)return
        val base=(delta.toDouble()*16_000/1_000_000).toLong()
        val b = data.duplicate().order(java.nio.ByteOrder.nativeOrder())
        val step = channels * if (float) 4 else 2
        for (i in 0 until size / step) {
            val slot = base + i*16_000L/rate
            if (slot < 0) continue
            while (slot > count && !full) flush()
            if (full) return
            var v = 0f
            for (c in 0 until channels) {
                val sample=if(float)b.getFloat(offset+i*step+c*4) else b.getShort(offset+i*step+c*2)/32768f
                if(sample.isFinite())v+=sample.coerceIn(-1f,1f)
            }
            sum += v / channels
            parts++
        }
    }
    private fun flush() {
        val v = if (parts > 0) (sum / parts).toFloat() else if (count > 0) out[count - 1] else 0f // low source rates repeat the last sample
        out[count++] = v
        sum = 0.0; parts = 0
    }
}

/** Listens ahead of playback and writes subtitles. Everything happens on the phone. */
internal class AutoSubtitles(context: Context, private val sources: DataSource.Factory, private val uri: String) {
    private val cache = File(context.applicationContext.cacheDir, "spoken").apply { mkdirs() }
        .let { File(it, MessageDigest.getInstance("SHA-256").digest(uri.toByteArray()).joinToString("") { b -> "%02x".format(b) }) }
    @Volatile var track = SpokenTrack(); private set
    @Volatile var positionMs = 0L
    @Volatile var durationMs = 0L
    private val pause=SpeechPauseGate()
    @Volatile var thermal = 0
        set(value) {
            field=value
            synchronized(this) {
                if(pause.restrict(value))engine?.cancel()
            }
        }
    /** AIDX's decoder needs most of the processor right now. While the video chip decodes, there is plenty of room. */
    @Volatile var busy = false
    @Volatile var status = ""; private set
    @Volatile private var stopped = false
    @Volatile private var engine: SpeechEngine? = null
    @Volatile private var worker: Thread? = null
    val active: Boolean get()=worker?.isAlive==true&&!stopped&&SpeechRules.mayListen(thermal,Incognito.on)

    fun start(model: File, translate: Boolean) {
        if (worker != null || stopped || Incognito.on) return
        val saved = File(cache.path + if (translate) ".en" else "")
        runCatching { if (saved.isFile && saved.length()<=MAX_CACHE && !Incognito.on) track = SpokenTrack.load(saved.readText()) }
        worker = Thread({ runCatching { listen(model, translate, saved) }.onFailure { if (!stopped) { status = "Automatic subtitles stopped"; if (!Incognito.on) AppLog.add("speech", "automatic recognition stopped") } } }, "AIDX speech").apply {
            priority = Thread.MIN_PRIORITY + 1 // playback always comes first
            start()
        }
    }

    private fun listen(model: File, translate: Boolean, saved: File) {
        while(!stopped && !Incognito.on && !SpeechRules.mayListen(thermal,false)) {
            status="Paused while the phone cools"; Thread.sleep(500)
        }
        if(stopped||Incognito.on)return
        status = "Preparing…"
        var current: SpeechEngine? = SpeechEngine.open(model) ?: run { status="This phone cannot run the speech model";return }
        synchronized(this){engine=current}
        var language="auto"
        try {
            while(!stopped&&!Incognito.on&&!SpeechRules.mayListen(thermal,false)) {
                status="Paused while the phone cools";Thread.sleep(500)
            }
            if(stopped||Incognito.on)return
            SoundReader(sources,Uri.parse(uri)).use { sound ->
                if(!sound.hasSound){status="This video has no sound";return}
                val pcm=FloatArray(16_000*BLOCK_SEC)
                while(!stopped&&!Incognito.on){
                    // Cancellation of a native inference is terminal for that context.
                    // Only this worker closes it; reuse normal results while cool.
                    if(pause.takeRestart()) synchronized(this) {
                        engine=null;current?.close();current=null
                    }
                    if(!SpeechRules.mayListen(thermal,false)){
                        status="Paused while the phone cools";Thread.sleep(500);continue
                    }
                    if(current==null){
                        current=SpeechEngine.open(model) ?: break
                        synchronized(this){engine=current}
                    }
                    val e=current ?: break
                    val total=durationMs
                    val from=track.nextGap(positionMs)
                    val start=if(total>0&&from>=total-1000){
                        if(track.complete(total)){status="";break}
                        val early=track.nextGap(0)
                        if(early>=total-1000){status="";break}
                        status="Listening to earlier scenes";early
                    }else{
                        if(from-positionMs>AHEAD_MS){status="";Thread.sleep(500);continue}
                        status=if(from-positionMs<2000)"Listening…" else "";from
                    }
                    val next=block(e,sound,pcm,start,total,language,translate,saved)
                    if(next==null){
                        if(pause.restartRequested()&&!stopped&&!Incognito.on)continue
                        break
                    }
                    language=next
                }
            }
        }finally{
            synchronized(this){engine=null;current?.close()}
        }
    }

    /** Returns the language, or null when stopped. */
    private fun block(e: SpeechEngine, sound: SoundReader, pcm: FloatArray, from: Long, total: Long, language: String, translate: Boolean, saved: File): String? {
        if(stopped||Incognito.on||from !in 0..SpeechRules.MAX_POSITION_MS-24_000)return null
        if(!SpeechRules.mayListen(thermal,false))return language
        val got = sound.read(from, pcm) { stopped || Incognito.on || !SpeechRules.mayListen(thermal,false) }
        if (stopped || Incognito.on) return null
        if(!SpeechRules.mayListen(thermal,false))return language
        val end = track.gapEnd(from, if (total > 0) total else Long.MAX_VALUE)
        if (got < 1600) { track.add(from..maxOf(from, minOf(end, if (total > 0) total else from + 1000)), emptyList()); return language }
        val finished = got < pcm.size
        val use = if (finished) got else SpeechRules.cut(pcm, got)
        val t = android.os.SystemClock.elapsedRealtime()
        synchronized(this) {
            if(stopped||Incognito.on)return null
            if(!pause.begin(thermal,false))return language
        }
        val r=try {e.transcribe(pcm,use,from,threads(),language,translate)}
              finally {synchronized(this){pause.end()}}
        if(r==null||stopped||Incognito.on||pause.restartRequested())return null
        val until = if (finished && total > 0) maxOf(total, from + use / 16) else from + use / 16
        track.add(from until until, r.lines)
        AppLog.add("speech", "${use / 16000} s heard in ${(android.os.SystemClock.elapsedRealtime() - t) / 1000} s, ${r.lines.size} lines")
        runCatching {
            val text=track.save()
            if(!Incognito.on && !stopped && text.length<=MAX_CACHE) {
                val tmp=File.createTempFile("spoken-", ".tmp", saved.parentFile)
                try {
                    java.io.FileOutputStream(tmp).use { it.write(text.toByteArray(Charsets.UTF_8));it.fd.sync() }
                    if(!Incognito.on&&!stopped&&tmp.length()<=MAX_CACHE)tmp.renameTo(saved)
                } finally {tmp.delete()}
            }
        }
        // Trust the detected language once a block contained real speech; detecting again costs time.
        return if (language == "auto" && r.lines.size >= 3) r.language else language
    }

    private fun threads() = SpeechRules.threads(Runtime.getRuntime().availableProcessors(), thermal, busy)

    /** Returns at once; the native engine closes itself when its current step ends. */
    fun stop() { stopped = true; synchronized(this) { engine?.cancel() }; worker?.interrupt(); worker = null; status = "" }

    private companion object { const val BLOCK_SEC = 24; const val AHEAD_MS = 180_000L; const val MAX_CACHE=2*1024*1024L }
}
