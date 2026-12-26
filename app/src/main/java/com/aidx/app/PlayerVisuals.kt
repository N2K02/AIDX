package com.aidx.app

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.LruCache
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource

/** Small pictures for the seek bar. Only the newest request is served, so fast dragging stays smooth. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class FramePreview(private val sources: DataSource.Factory, private val uri: String, private val show: (Bitmap?) -> Unit) : AutoCloseable {
    private val thread = HandlerThread("AIDX preview", Thread.MIN_PRIORITY + 1).apply { start() }
    private val work = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val cache = LruCache<Long, Bitmap>(40)
    private var reader: MediaMetadataRetriever? = null
    private var broken = Build.VERSION.SDK_INT < 27 || uri.startsWith("rtsp", true) || VideoFiles.mime(uri).orEmpty().startsWith("application/")
    @Volatile private var wanted = -1L

    fun request(ms: Long) {
        val slot = ms / STEP * STEP
        if (slot == wanted) return
        wanted = slot
        cache.get(slot)?.let { show(it); return }
        work.removeCallbacksAndMessages(null)
        work.post {
            if (broken || Build.VERSION.SDK_INT < 27) return@post
            val frame = runCatching {
                val r = reader ?: MediaMetadataRetriever().also { it.setDataSource(StreamSource(sources, Uri.parse(uri))); reader = it }
                r.getScaledFrameAtTime(slot * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
            }.onFailure { broken = true }.getOrNull() ?: return@post
            cache.put(slot, frame)
            main.post { if (wanted == slot) show(frame) }
        }
    }

    override fun close() {
        wanted = -1
        work.removeCallbacksAndMessages(null)
        work.post { runCatching { reader?.release() } }
        thread.quitSafely()
    }

    private companion object { const val STEP = 2_000L }
}

/** Soft light in the empty bars around the picture, taken from the picture's own edges. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class Ambient(private val view: androidx.media3.ui.PlayerView) {
    private val small = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    private val main = Handler(Looper.getMainLooper())
    private var now = Color.BLACK to Color.BLACK
    private var busy = false
    private var animator: ValueAnimator? = null
    private var on = false
    private var nextMs = 0L
    private var shown = GradientDrawable()

    fun update(enabled: Boolean, video: VideoSize) {
        val sides = AmbientRules.bars(view.width, view.height, video.width, video.height)
        if (!enabled || sides == null) { if (on) { on = false; glow(Color.BLACK to Color.BLACK, sides ?: true) }; return }
        on = true
        val surface = view.videoSurfaceView as? SurfaceView ?: return
        val time = android.os.SystemClock.elapsedRealtime()
        if (busy || time < nextMs || !surface.holder.surface.isValid) return
        nextMs = time + AmbientRules.EVERY_MS
        busy = true
        runCatching {
            PixelCopy.request(surface, small, { result ->
                busy = false
                if (result == PixelCopy.SUCCESS && on) {
                    val px = IntArray(W * H)
                    small.getPixels(px, 0, W, 0, 0, W, H)
                    glow(AmbientRules.edges(px, W, H, sides), sides)
                }
            }, main)
        }.onFailure { busy = false }
    }

    private fun glow(next: Pair<Int, Int>, sides: Boolean) {
        val from = now
        if (!AmbientRules.worthChanging(from, next)) return // every redraw wakes the whole screen pipeline
        animator?.cancel()
        // A few whole steps instead of sixty or more redraws a second.
        animator = ValueAnimator.ofInt(1, AmbientRules.STEPS).apply {
            duration = 900
            val mix = ArgbEvaluator()
            var last = 0
            addUpdateListener {
                val step = it.animatedValue as Int
                if (step == last) return@addUpdateListener
                last = step
                val part = step / AmbientRules.STEPS.toFloat()
                now = (mix.evaluate(part, from.first, next.first) as Int) to (mix.evaluate(part, from.second, next.second) as Int)
                shown.orientation = if (sides) GradientDrawable.Orientation.LEFT_RIGHT else GradientDrawable.Orientation.TOP_BOTTOM
                shown.colors = intArrayOf(now.first, now.second)
                if (view.background !== shown) view.background = shown
            }
            start()
        }
    }

    private companion object { const val W = 32; const val H = 18 }
}
