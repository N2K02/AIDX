@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.media3.datasource.DataSource
import com.aidx.engine.SoundPrint
import java.io.File
import java.nio.ByteBuffer

/** Videos that may be read a second time in the background without costing network volume. */
internal fun nearby(uri: String) = uri.startsWith("content:", true) || uri.startsWith("file:", true)

/** Compares the sound of an episode with its neighbours and notes the opening of both. Runs beside the video with the lowest priority. */
internal class IntroFinder(context: Context, private val sources: DataSource.Factory, private val settings: AppSettings) : AutoCloseable {
    private val prints = File(context.applicationContext.cacheDir, "prints")
    @Volatile private var stopped = false
    private var worker: Thread? = null

    fun start(uri: String, neighbours: List<String>) {
        if (worker != null || neighbours.isEmpty() || IntroBook.find(settings.intros, videoKey(uri)) != null) return
        worker = Thread({ runCatching { look(uri, neighbours) }.onFailure { if (!stopped) AppLog.add("intro", "stopped: ${it.javaClass.simpleName} ${it.message}") } }, "AIDX intro").apply { priority = Thread.MIN_PRIORITY; start() }
    }

    private fun look(uri: String, neighbours: List<String>) {
        val began = android.os.SystemClock.elapsedRealtime()
        val mine = print(uri) ?: return
        var compared = 0
        for (other in neighbours.take(2)) {
            val theirs = print(other) ?: if (stopped) return else continue
            compared++
            val m = SoundPrint.shared(mine, theirs) ?: continue
            if (stopped) return
            synchronized(LOCK) { settings.intros = IntroBook.add(IntroBook.add(settings.intros, videoKey(other), m.bMs), videoKey(uri), m.aMs) }
            AppLog.add("intro", "opening of ${(m.aMs.last - m.aMs.first) / 1000} s found in ${(android.os.SystemClock.elapsedRealtime() - began) / 1000} s")
            return
        }
        if (compared == 2) synchronized(LOCK) { settings.intros = IntroBook.add(settings.intros, videoKey(uri), null) }
        AppLog.add("intro", "no common opening, $compared compared")
    }

    private fun print(uri: String): IntArray? {
        val file = File(prints, videoKey(uri))
        if (file.isFile && file.length() in 0..(SoundPrint.MAX_ENTRIES*4L) && file.length() % 4 == 0L) {
            // Read exactly the bounded entry count; do not allocate from a
            // corrupt cache length or trust a file that grew during the read.
            val count = (file.length()/4).toInt()
            if (count in 0..SoundPrint.MAX_ENTRIES) {
                val cached = runCatching {
                    java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                        IntArray(count) { input.readInt() }.takeIf { input.read() == -1 }
                    }
                }.getOrNull()
                if (cached != null) return cached
            }
        }
        val maker = SoundPrint.Maker()
        SoundReader(sources, Uri.parse(uri)).use { sound ->
            if (!sound.hasSound) return null
            val pcm = FloatArray(PIECE_SEC * SoundPrint.RATE)
            for (k in 0 until FIRST_SEC / PIECE_SEC) {
                val n = sound.read(k * PIECE_SEC * 1000L, pcm) { stopped }
                if (stopped) return null
                maker.add(pcm, n)
                if (n < pcm.size) break
            }
        }
        val p = maker.print()
        prints.mkdirs()
        prints.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(60).forEach { it.delete() }
        file.writeBytes(ByteBuffer.allocate(p.size * 4).also { it.asIntBuffer().put(p) }.array())
        return p
    }

    override fun close() { stopped = true; worker = null }

    private companion object { const val FIRST_SEC = 600; const val PIECE_SEC = 60; val LOCK = Any() }
}

/** A scene with a small picture of it. */
internal data class Scene(val atMs: Long, val picture: Bitmap?)

/** Looks through a film in the background and keeps the scenes it found for the next time. */
internal class SceneFinder(context: Context, private val sources: DataSource.Factory, private val uri: String, private val keep: Boolean) : AutoCloseable {
    private val folder = File(context.applicationContext.cacheDir, "scenes")
    private val key = videoKey(uri)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var stopped = false
    private var worker: Thread? = null
    val busy: Boolean get() = worker?.isAlive == true

    /** [show] gets the scenes on the main thread; an empty list means that there are none. [progress] in percent. */
    fun start(durationMs: Long, progress: (Int) -> Unit, show: (List<Scene>) -> Unit) {
        if (worker != null || durationMs <= 0 || Build.VERSION.SDK_INT < 27) return
        worker = Thread({
            val found = runCatching { saved() ?: look(durationMs, progress) }.onFailure { AppLog.add("scenes", "stopped: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
            if (!stopped) main.post { if (!stopped) show(found.orEmpty()) }
        }, "AIDX scenes").apply { priority = Thread.MIN_PRIORITY; start() }
    }

    private fun saved(): List<Scene>? {
        val list = File(folder, "$key.txt")
        if (!list.isFile) return null
        list.setLastModified(System.currentTimeMillis())
        return list.readText().split(',').mapNotNull { it.toLongOrNull() }.map { Scene(it, BitmapFactory.decodeFile(File(folder, "$key-$it.jpg").path)) }
    }

    private fun look(durationMs: Long, progress: (Int) -> Unit): List<Scene> {
        if (Build.VERSION.SDK_INT < 27) return emptyList()
        val began = android.os.SystemClock.elapsedRealtime()
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(StreamSource(sources, Uri.parse(uri)))
            val step = SceneRules.step(durationMs)
            val seen = ArrayList<Pair<Long, FloatArray>>()
            var at = 0L; var missing = 0
            while (at < durationMs && !stopped) {
                val b = r.getScaledFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 64, 36)
                if (b == null) { if (++missing > 20) break } else {
                    val soft = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
                    val px = IntArray(soft.width * soft.height); soft.getPixels(px, 0, soft.width, 0, 0, soft.width, soft.height)
                    seen += at to SceneRules.describe(px, soft.width, soft.height)
                }
                at += step
                val percent = (at * 100 / durationMs).toInt().coerceAtMost(99)
                main.post { if (!stopped) progress(percent) }
            }
            if (stopped) return emptyList()
            val scenes = SceneRules.starts(seen, durationMs).map { t -> Scene(t, r.getScaledFrameAtTime((t + step / 2) * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)) }
            if (keep && !stopped) store(scenes)
            AppLog.add("scenes", "${scenes.size} found in ${seen.size} pictures, ${(android.os.SystemClock.elapsedRealtime() - began) / 1000} s")
            return scenes
        } finally { runCatching { r.release() } }
    }

    private fun store(scenes: List<Scene>) {
        folder.mkdirs()
        // The oldest films make room.
        folder.listFiles { f -> f.name.endsWith(".txt") }.orEmpty().sortedByDescending { it.lastModified() }.drop(40).forEach { old -> folder.listFiles { f -> f.name.startsWith(old.nameWithoutExtension) }?.forEach { it.delete() } }
        scenes.forEach { s -> s.picture?.let { p -> File(folder, "$key-${s.atMs}.jpg").outputStream().use { p.compress(Bitmap.CompressFormat.JPEG, 80, it) } } }
        File(folder, "$key.txt").writeText(scenes.joinToString(",") { it.atMs.toString() })
    }

    override fun close() { stopped = true }
}
