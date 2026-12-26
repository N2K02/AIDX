@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import com.aidx.engine.AidxRenderersFactory
import com.aidx.engine.DecoderOrder
import com.aidx.engine.EngineStats
import com.aidx.engine.FallbackPolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Full-screen player. Starts with the chosen decoder and switches to Android's when AIDX cannot keep up. */
class PlayerActivity : ComponentActivity() {
    private lateinit var settings: AppSettings
    private lateinit var recents: RecentVideos
    private lateinit var view: PlayerView
    private lateinit var stats: TextView
    private val policy = FallbackPolicy()
    private var player: ExoPlayer? = null
    private var uri: Uri = Uri.EMPTY
    private var title = ""
    private var forceAndroid = false
    private var decoder = ""
    private var positionMs = C.TIME_UNSET
    private var playWhenReady = true
    @Volatile private var enhance = com.aidx.engine.EnhanceMode.AUTO

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        recents = RecentVideos(this)
        view = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            setShowNextButton(false)
            setShowPreviousButton(false)
        }
        stats = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            textSize = 12f
            val p = (8 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
            visibility = View.GONE
        }
        setContentView(FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(-1, -1))
            addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                val m = (24 * resources.displayMetrics.density).toInt()
                setMargins(m, m, m, m)
            })
        })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, view).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        open(intent)
        lifecycleScope.launch { while (isActive) { tick(); delay(1000) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        stop()
        forceAndroid = false
        open(intent)
        start()
    }

    private fun open(intent: Intent) {
        uri = intent.data ?: run { finish(); return }
        title = displayName(this, uri)
        positionMs = recents.find(uri.toString())?.resumeMs ?: 0L
        playWhenReady = true
    }

    override fun onStart() { super.onStart(); if (!isFinishing) start() }
    override fun onStop() { stop(); super.onStop() }

    private val usingAidx get() = !forceAndroid && settings.order == DecoderOrder.AIDX_FIRST

    private fun start() {
        if (player != null) return
        enhance = settings.enhance
        policy.reset()
        decoder = ""
        val p = ExoPlayer.Builder(this, AidxRenderersFactory(this, usingAidx) { enhance }).build()
        p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        p.setHandleAudioBecomingNoisy(true)
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                AppLog.add("player", "${error.errorCodeName} with ${decoder.ifEmpty { "no decoder" }}: ${error.cause?.message}")
                if (usingAidx) switchToAndroid(R.string.switched_error)
                else Toast.makeText(this@PlayerActivity, getString(R.string.cannot_play, error.errorCodeName), Toast.LENGTH_LONG).show()
            }
        })
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
            ) {
                decoder = decoderName
                AppLog.add("player", "video decoder $decoderName")
            }
        })
        view.player = p
        p.setMediaItem(MediaItem.fromUri(uri))
        if (positionMs != C.TIME_UNSET) p.seekTo(positionMs)
        p.playWhenReady = playWhenReady
        p.prepare()
        player = p
    }

    private fun stop() {
        val p = player ?: return
        positionMs = p.currentPosition
        playWhenReady = p.playWhenReady
        val length = p.duration
        view.player = null
        p.release()
        player = null
        if (recents.find(uri.toString()) != null) recents.save(RecentVideo(uri.toString(), title, positionMs, if (length == C.TIME_UNSET) 0 else length))
    }

    private fun switchToAndroid(message: Int) {
        stop()
        forceAndroid = true
        start()
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun tick() {
        val p = player ?: return
        val counters = p.videoDecoderCounters?.apply { ensureUpdated() }
        val shown = counters?.renderedOutputBufferCount ?: 0
        val dropped = counters?.droppedBufferCount ?: 0
        val aidx = decoder == "AIDX"
        stats.visibility = if (settings.showStats && counters != null) View.VISIBLE else View.GONE
        stats.text = PlaybackText.stats(aidx, decoder, EngineStats.decodeMs, EngineStats.stage, EngineStats.npuMs,
            EngineStats.npuNote, EngineStats.gpuNote, shown, dropped, EngineStats.damagedFrames)
        if (!p.isPlaying) { policy.reset(); return }
        if (aidx && settings.autoSwitch && policy.tooSlow(SystemClock.elapsedRealtime(), shown.toLong(), dropped.toLong())) {
            switchToAndroid(R.string.switched_slow)
        }
    }

    companion object {
        fun intent(context: Context, uri: Uri) = Intent(context, PlayerActivity::class.java).setData(uri)

        fun displayName(context: Context, uri: Uri): String = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment ?: "Video"
    }
}
