@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Rational
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.aidx.engine.AidxRenderersFactory
import com.aidx.engine.DecoderOrder
import com.aidx.engine.EngineStats
import com.aidx.engine.PictureLook
import com.aidx.engine.Tuning
import com.aidx.engine.FallbackPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Full-screen player. Starts with the chosen decoder and switches to Android's when AIDX cannot keep up. */
class PlayerActivity : ComponentActivity() {
    private lateinit var settings: AppSettings
    private lateinit var recents: RecentVideos
    private lateinit var view: GestureVideoView
    private lateinit var audio: AudioManager
    private val ui = PlayerUi()
    private val policy = FallbackPolicy()
    private val ab = AbRepeat()
    private val sleep = SleepTimer()
    private var player: ExoPlayer? = null
    private var session: MediaSession? = null
    private var effects: AudioEffects? = null
    private var queue: List<RecentVideo> = emptyList()
    private var index = 0
    private var remember = false
    private val subtitles = HashMap<String, Pair<Uri, String>>()
    private var forceAndroid = false
    private var decoder = ""
    private var positionMs = 0L
    private var lengthMs = 0L
    private var playWhenReady = true
    private var ticks = 0
    private val tuning = Tuning()
    private lateinit var marks: Marks
    private var cast: CastControl? = null
    private var onNetworkAllowed: (() -> Unit)? = null
    private val canPip by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) }

    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) attachSubtitle(uri) }
    private val askNetwork = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onNetworkAllowed?.invoke() else ui.castNote = getString(R.string.network_blocked)
        onNetworkAllowed = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        recents = RecentVideos(this)
        marks = Marks(this)
        audio = getSystemService(AudioManager::class.java)
        view = GestureVideoView(this, touch).apply {
            setBackgroundColor(Color.BLACK)
            setShowSubtitleButton(true)
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { ui.controls = it == View.VISIBLE })
        }
        setContentView(FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(-1, -1))
            addView(ComposeView(this@PlayerActivity).apply { setContent { AidxTheme { PlayerOverlay(ui, canPip, actions) } } }, FrameLayout.LayoutParams(-1, -1))
        })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, view).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        onBackPressedDispatcher.addCallback(this) { if (ui.locked) ui.controls = true else finish() }
        ui.preset = settings.preset
        actions.subtitlePercent(settings.subtitlePercent)
        open(intent)
        lifecycleScope.launch { while (isActive) { tick(); delay(250) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_RETURN && player != null) return
        setIntent(intent)
        endCast()
        stop()
        forceAndroid = false
        ab.clear(); ui.abLabel = ab.label
        open(intent)
        start()
    }

    private fun open(intent: Intent) {
        val uri = intent.data?.toString() ?: run { finish(); return }
        val waiting = PlayQueue.take(uri)
        remember = waiting != null || recents.find(uri) != null // also true when Android restores the screen
        queue = waiting?.first ?: listOf(RecentVideo(uri, displayName(this, intent.data!!)))
        index = waiting?.second ?: 0
        positionMs = if (settings.resume) recents.find(uri)?.resumeMs ?: 0L else 0L
        playWhenReady = true
        ui.title = queue[index].title
        ui.bookmarks = marks.bookmarks(uri)
    }

    // ---- Lifecycle
    override fun onStart() {
        super.onStart()
        val p = player
        if (cast?.active == true) return
        if (p != null) showVideo(p, true) else if (!isFinishing) start()
    }

    override fun onStop() {
        val p = player
        if (cast?.active == true && !isFinishing) { super.onStop(); return } // the TV keeps playing
        if (p != null && settings.background && p.isPlaying && !isFinishing) showVideo(p, false) else stop()
        super.onStop()
    }

    override fun onDestroy() {
        endCast()
        stop()
        super.onDestroy()
    }

    /** In the background only the sound continues, so nothing is decoded for an invisible picture. */
    private fun showVideo(p: ExoPlayer, on: Boolean) {
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !on).build()
    }

    // ---- Player
    private val usingAidx get() = !forceAndroid && settings.order == DecoderOrder.AIDX_FIRST

    private fun start() {
        if (player != null || queue.isEmpty()) return
        tuning.enhance = settings.enhance
        policy.reset()
        decoder = ""
        val p = ExoPlayer.Builder(this, AidxRenderersFactory(this, usingAidx, tuning))
            .setMediaSourceFactory(DefaultMediaSourceFactory(RoutingDataSource.Factory(this)))
            .setSeekBackIncrementMs(SEEK_MS).setSeekForwardIncrementMs(SEEK_MS).build()
        p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        p.setHandleAudioBecomingNoisy(true)
        p.setWakeMode(C.WAKE_MODE_NETWORK)
        val id = audio.generateAudioSessionId()
        if (id > 0) {
            p.setAudioSessionId(id)
            effects = AudioEffects(id).also {
                ui.presets = it.presets
                ui.canBoost = it.canBoost
                it.preset(ui.preset)
                it.boost(ui.boost)
            }
        }
        p.addListener(listener)
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
            ) {
                decoder = decoderName
                AppLog.add("player", "video decoder $decoderName")
            }
        })
        view.player = p
        val several = queue.size > 1
        view.setShowNextButton(several)
        view.setShowPreviousButton(several)
        p.setMediaItems(queue.map(::item), index, positionMs)
        p.repeatMode = if (ui.repeatOne) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        p.pauseAtEndOfMediaItems = ui.stopAtEnd || !settings.autoNext
        p.setPlaybackSpeed(ui.speed)
        p.playWhenReady = playWhenReady
        p.prepare()
        player = p
        val open = PendingIntent.getActivity(this, 0, Intent(this, PlayerActivity::class.java).setData(Uri.parse(queue[index].uri))
            .setAction(ACTION_RETURN), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, p).setSessionActivity(open).build().also { SessionHolder.session = it }
        if (settings.background) runCatching { startService(Intent(this, PlaybackService::class.java)) }
    }

    private fun item(v: RecentVideo): MediaItem {
        val b = MediaItem.Builder().setUri(v.uri).setMediaId(v.uri).setMediaMetadata(MediaMetadata.Builder().setTitle(v.title).build())
        subtitles[v.uri]?.let { (uri, mime) ->
            b.setSubtitleConfigurations(listOf(MediaItem.SubtitleConfiguration.Builder(uri).setMimeType(mime)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).setLabel("Added file").build()))
        }
        return b.build()
    }

    private val listener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            AppLog.add("player", "${error.errorCodeName} with ${decoder.ifEmpty { "no decoder" }}: ${error.cause?.message}")
            // Network and missing-file errors are not the decoder's fault.
            val decoding = error.errorCode in 4000..4999 || error.errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED
            if (usingAidx && decoding) switchToAndroid(R.string.switched_error)
            else Toast.makeText(this@PlayerActivity, getString(R.string.cannot_play, error.errorCodeName), Toast.LENGTH_LONG).show()
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            if (old.mediaItemIndex == new.mediaItemIndex) return
            save(old.mediaItemIndex, old.positionMs, lengthMs)
            index = new.mediaItemIndex
            lengthMs = 0
            ui.title = queue.getOrNull(index)?.title.orEmpty()
            ui.bookmarks = queue.getOrNull(index)?.let { marks.bookmarks(it.uri) }.orEmpty()
            ab.clear(); ui.abLabel = ab.label
            policy.reset()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) = updatePip()
        override fun onVideoSizeChanged(videoSize: VideoSize) = updatePip()
    }

    private fun save(at: Int, position: Long, length: Long) {
        val v = queue.getOrNull(at) ?: return
        if (remember) recents.save(v.copy(positionMs = position, durationMs = length.coerceAtLeast(0)))
    }

    private fun stop() {
        val p = player ?: return
        positionMs = p.currentPosition
        playWhenReady = p.playWhenReady
        if (p.duration != C.TIME_UNSET) lengthMs = p.duration
        save(index, positionMs, lengthMs)
        stopService(Intent(this, PlaybackService::class.java))
        SessionHolder.session = null
        session?.release()
        session = null
        effects?.release()
        effects = null
        view.player = null
        p.release()
        player = null
    }

    private fun switchToAndroid(message: Int) {
        stop()
        forceAndroid = true
        start()
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun attachSubtitle(uri: Uri) {
        val mime = SubtitleFiles.mimeOf(displayName(this, uri)) ?: run {
            Toast.makeText(this, R.string.subtitle_unsupported, Toast.LENGTH_LONG).show(); return
        }
        subtitles[queue[index].uri] = uri to mime
        stop()
        start()
    }

    private fun tick() {
        val p = player ?: return
        if (cast?.active == true) { ui.stats = ""; return }
        val now = SystemClock.elapsedRealtime()
        ab.jump(p.currentPosition)?.let { if (p.isPlaying) p.seekTo(it) }
        if (sleep.fired(now)) p.pause()
        if (ticks++ % 4 != 0) return
        if (p.duration != C.TIME_UNSET) lengthMs = p.duration
        ui.sleepLeft = sleep.minutesLeft(now)
        val counters = p.videoDecoderCounters?.apply { ensureUpdated() }
        val shown = counters?.renderedOutputBufferCount ?: 0
        val dropped = counters?.droppedBufferCount ?: 0
        val aidx = decoder == "AIDX"
        ui.stats = if (!settings.showStats || counters == null) "" else PlaybackText.stats(aidx, decoder, EngineStats.threads, EngineStats.decodeMs,
            EngineStats.stage, EngineStats.npuMs, EngineStats.npuNote, EngineStats.gpuNote, shown, dropped, EngineStats.damagedFrames)
        if (ticks % 40 == 1 && p.isPlaying) AppLog.add("stats", ui.stats)
        // Speeding a video up is not the decoder being slow.
        if (!p.isPlaying || p.playbackParameters.speed > 1f || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) { policy.reset(); return }
        if (aidx && settings.autoSwitch && policy.tooSlow(now, shown.toLong(), dropped.toLong())) switchToAndroid(R.string.switched_slow)
    }

    // ---- Picture in picture
    private fun pipParams(): PictureInPictureParams {
        val size = player?.videoSize ?: VideoSize.UNKNOWN
        val (w, h) = PipRules.shape(size.width, size.height, size.pixelWidthHeightRatio)
        val b = PictureInPictureParams.Builder().setAspectRatio(Rational(w, h))
        val area = Rect()
        if (view.videoSurfaceView?.getGlobalVisibleRect(area) == true) b.setSourceRectHint(area)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setAutoEnterEnabled(PipRules.autoEnter(settings.pip, player?.isPlaying == true, ui.locked) && cast?.active != true)
            b.setSeamlessResizeEnabled(true)
        }
        return b.build()
    }
    private fun updatePip() { if (canPip) runCatching { setPictureInPictureParams(pipParams()) } }
    private fun enterPip() { if (canPip) runCatching { enterPictureInPictureMode(pipParams()) } }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && PipRules.autoEnter(settings.pip, player?.isPlaying == true, ui.locked)) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        ui.pip = isInPictureInPictureMode
        view.useController = !isInPictureInPictureMode && !ui.locked
        if (isInPictureInPictureMode) ui.sheet = false
        // Closed with the X rather than expanded: stop, even when background sound is on.
        else if (lifecycle.currentState == Lifecycle.State.CREATED) { stop(); finish() }
    }

    // ---- Touch
    private val hideHint = Runnable { ui.hint = "" }
    private fun hint(text: String, keep: Boolean = false) {
        ui.hint = text
        view.removeCallbacks(hideHint)
        if (!keep) view.postDelayed(hideHint, 700)
    }

    private val touch = object : VideoGestures {
        private var level = 0f
        private var from = 0L
        private var target = 0L
        override val enabled get() = settings.gestures && !ui.locked && player != null && cast?.active != true

        override fun tap() {
            if (ui.locked) { ui.controls = !ui.controls; return }
            if (view.isControllerFullyVisible) view.hideController() else view.showController()
        }
        override fun doubleTap(side: Int) {
            val p = player ?: return
            when (side) {
                -1 -> { p.seekBack(); hint("-10 s") }
                1 -> { p.seekForward(); hint("+10 s") }
                else -> if (p.isPlaying) p.pause() else p.play()
            }
        }
        override fun hold(on: Boolean) {
            player?.setPlaybackSpeed(if (on) 2f else ui.speed)
            if (on) hint("2× speed", keep = true) else hint("")
        }
        override fun dragStart(kind: DragKind) {
            when (kind) {
                DragKind.SEEK -> { from = player?.currentPosition ?: 0; target = from }
                DragKind.BRIGHTNESS -> level = window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                DragKind.VOLUME -> level = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            }
        }
        override fun drag(kind: DragKind, dx: Float, dy: Float) {
            when (kind) {
                DragKind.SEEK -> {
                    target = GestureRules.seekTarget(from, dx, view.width, lengthMs)
                    hint("${TimeText.clock(target)}  (${TimeText.signed(target - from)})", keep = true)
                }
                DragKind.BRIGHTNESS -> {
                    val v = GestureRules.level(level, dy, view.height)
                    window.attributes = window.attributes.apply { screenBrightness = v.coerceAtLeast(0.01f) }
                    hint("Brightness ${(v * 100).toInt()}%", keep = true)
                }
                DragKind.VOLUME -> {
                    val v = GestureRules.level(level, dy, view.height)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(v * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0)
                    hint("Volume ${(v * 100).toInt()}%", keep = true)
                }
            }
        }
        override fun dragEnd(kind: DragKind, cancelled: Boolean) {
            if (kind == DragKind.SEEK && !cancelled) player?.seekTo(target)
            hint("")
        }
    }

    private val actions = object : PlayerActions {
        override fun close() = finish()
        override fun enterPip() = this@PlayerActivity.enterPip()
        override fun lock(on: Boolean) {
            ui.locked = on
            view.useController = !on
            ui.controls = true
            if (!on) view.showController()
            updatePip()
        }
        override fun aspect(next: Aspect) {
            ui.aspect = next
            view.resizeMode = when (next) {
                Aspect.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                Aspect.CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                Aspect.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
        }
        override fun speed(value: Float) { ui.speed = value; player?.setPlaybackSpeed(value) }
        override fun repeatOne(on: Boolean) { ui.repeatOne = on; player?.repeatMode = if (on) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF }
        override fun pressAb() { player?.let { ab.press(it.currentPosition) }; ui.abLabel = ab.label }
        override fun sleep(minutes: Int) {
            val now = SystemClock.elapsedRealtime()
            sleep.start(now, minutes)
            ui.sleepLeft = sleep.minutesLeft(now)
        }
        override fun stopAtEnd(on: Boolean) {
            ui.stopAtEnd = on
            if (on) sleep(0)
            player?.pauseAtEndOfMediaItems = on || !settings.autoNext
        }
        override fun preset(index: Int) { ui.preset = index; settings.preset = index; effects?.preset(index) }
        override fun boost(percent: Int) { ui.boost = percent; effects?.boost(percent) }
        override fun subtitlePercent(percent: Int) {
            ui.subtitlePercent = percent
            settings.subtitlePercent = percent
            view.subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * percent / 100f)
        }
        override fun audioDelay(ms: Int) {
            ui.audioDelay = ms
            tuning.audioDelayMs = ms
            player?.let { it.seekTo(it.currentPosition) } // restarts the clock with the new offset
        }
        override fun subtitleDelay(ms: Int) { ui.subtitleDelay = ms; tuning.subtitleDelayMs = ms }
        override fun look(value: PictureLook) { ui.look = value; tuning.look = value }
        override fun jump(ms: Long) { (view.player ?: return).seekTo(if (lengthMs > 0) ms.coerceAtMost(lengthMs) else ms) }
        override fun bookmark() {
            val v = queue.getOrNull(index) ?: return
            setMarks(v.uri, MarkRules.add(ui.bookmarks, player?.currentPosition ?: return))
        }
        override fun removeBookmark(ms: Long) { queue.getOrNull(index)?.let { setMarks(it.uri, ui.bookmarks - ms) } }
        private fun setMarks(uri: String, list: List<Long>) { ui.bookmarks = list; marks.setBookmarks(uri, list) }
        override fun findDevices() {
            if (LocalNetwork.needed(this@PlayerActivity)) {
                onNetworkAllowed = { this@PlayerActivity.findDevices() }
                askNetwork.launch(LocalNetwork.PERMISSION)
            } else this@PlayerActivity.findDevices()
        }
        override fun cast(device: CastDevice) { cast?.connect(device) }
        override fun stopCast() { cast?.disconnect() }
        override fun addSubtitle() = pickSubtitle.launch(arrayOf("*/*"))
        override fun screenshot() = savePicture()
        override fun rotate() {
            val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (wide) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    // ---- Cast
    private fun findDevices() {
        val c = cast ?: CastControl(
            this,
            devices = { ui.castDevices = it; ui.castNote = if (it.isEmpty()) getString(R.string.cast_searching) else "" },
            connected = { remote ->
                val p = player
                val v = queue.getOrNull(index)
                if (p != null && v != null) {
                    p.pause()
                    save(index, p.currentPosition, lengthMs)
                    if (cast?.play(v.uri, v.title, p.currentPosition) == true) {
                        view.player = remote
                        session?.player = remote // keeps the app alive while it streams to the TV
                        startService(Intent(this, PlaybackService::class.java))
                        ui.casting = true
                        updatePip()
                    } else {
                        ui.castNote = getString(R.string.cast_failed)
                        cast?.disconnect()
                    }
                }
            },
            ended = { at ->
                ui.casting = false
                val p = player
                if (p != null) {
                    session?.player = p
                    view.player = p
                    if (at > 0) p.seekTo(at)
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) stop()
                }
            },
        ).also { cast = it }
        ui.castNote = getString(R.string.cast_searching)
        c.search { ui.castNote = getString(R.string.cast_unavailable) }
    }

    private fun endCast() {
        val c = cast ?: return
        cast = null
        if (ui.casting) player?.let { session?.player = it; view.player = it }
        c.release()
        ui.casting = false
        ui.castDevices = emptyList()
    }

    private fun savePicture() {
        val surface = view.videoSurfaceView as? SurfaceView
        val size = player?.videoSize ?: VideoSize.UNKNOWN
        if (surface == null || size.width <= 0 || Build.VERSION.SDK_INT < 29) { toast(R.string.picture_failed); return }
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        runCatching {
            PixelCopy.request(surface, bitmap, { result ->
                if (result != PixelCopy.SUCCESS) { toast(R.string.picture_failed); return@request }
                lifecycleScope.launch { toast(if (withContext(Dispatchers.IO) { store(bitmap) }) R.string.picture_saved else R.string.picture_failed) }
            }, Handler(Looper.getMainLooper()))
        }.onFailure { toast(R.string.picture_failed) }
    }

    private fun store(bitmap: Bitmap): Boolean = runCatching {
        if (Build.VERSION.SDK_INT < 29) return false
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "AIDX-${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AIDX")
        }
        val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        checkNotNull(contentResolver.openOutputStream(uri)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }.getOrDefault(false)

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val SEEK_MS = 10_000L
        private const val ACTION_RETURN = "com.aidx.app.RETURN"

        fun intent(context: Context, uri: Uri) = Intent(context, PlayerActivity::class.java).setData(uri)

        fun displayName(context: Context, uri: Uri): String = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: StreamLink.title(uri.toString()).ifEmpty { "Video" }
    }
}
