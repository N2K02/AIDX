@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Rational
import android.view.PixelCopy
import android.view.SurfaceView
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
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.Util
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.SubtitleView
import com.aidx.engine.AidxRenderersFactory
import com.aidx.engine.Autopilot
import com.aidx.engine.Experience
import com.aidx.engine.NpuTask
import com.aidx.engine.ChipWork
import com.aidx.engine.Goal
import com.aidx.engine.Effort
import com.aidx.engine.LagWatch
import com.aidx.engine.Listening
import com.aidx.engine.Mix
import com.aidx.engine.BatteryReading
import com.aidx.engine.Brain
import com.aidx.engine.EngineStats
import com.aidx.engine.EnhanceStage
import com.aidx.engine.FadedFilm
import com.aidx.engine.Pilot
import com.aidx.engine.DecoderOrder
import com.aidx.engine.Processors
import com.aidx.engine.Situation
import com.aidx.engine.SoundFormats
import com.aidx.engine.PictureLook
import com.aidx.engine.SpeechEngine
import com.aidx.engine.Tuning
import com.aidx.engine.FallbackPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Full-screen player. The brain decides who decodes and who improves the picture, and changes its mind when needed. */
class PlayerActivity : ComponentActivity() {
    private lateinit var settings: AppSettings
    private lateinit var recents: RecentVideos
    private lateinit var view: GestureVideoView
    private lateinit var audio: AudioManager
    private var openedAt = 0L
    private val ui = PlayerUi()
    private val policy = FallbackPolicy()
    private val ab = AbRepeat()
    private val sleep = SleepTimer()
    private var player: ExoPlayer? = null
    private var session: MediaSession? = null
    private val pipelineLog: (String) -> Unit = { AppLog.add("pipeline", it) }
    private var effects: AudioEffects? = null
    private var queue: List<RecentVideo> = emptyList()
    private var index = 0
    private var remember = false
    private val subtitles = HashMap<String, Pair<Uri, String>>()
    private val reconnect = Reconnect()
    /** Time of the picture on the screen in microseconds, -1 before the first. */
    @Volatile private var shownUs = -1L
    private var zoom = Zoom()
    private var intros: IntroFinder? = null
    private var intro: LongRange? = null
    private var scenes: SceneFinder? = null
    private lateinit var online: OnlineSubtitles
    /** The video comes from the private folder: no trace in lists, no screenshots, closed when left. */
    @Volatile private var hidden = false
    private var soundTold = false
    private var recallEnds: Runnable? = null
    private var textWasOff = false
    private var decoder = ""
    private var positionMs = 0L
    private var lengthMs = 0L
    private var playWhenReady = true
    private var ticks = 0
    private var restart: Runnable? = null
    private val tuning = Tuning()
    private lateinit var marks: Marks
    private var cast: CastControl? = null
    private val clock = Handler(Looper.getMainLooper())
    private val battery = BatteryPlanner()
    private var finishAtMs: Long? = null
    private var speedBeforeFinish = 1f
    private var speech: AutoSubtitles? = null
    private lateinit var models: SpeechModels
    private var recallUntilMs = 0L
    private var preview: FramePreview? = null
    private var ambient: Ambient? = null
    private var onNetworkAllowed: (() -> Unit)? = null
    /** Between onStart and onStop. The lifecycle state changes only after onStart, too late for start(). */
    @Volatile private var visible = false
    private val memory = TrackMemory()
    private val brain = Brain()
    private val mix = Mix()
    private val pilot = Pilot(brain, mix = mix, costs = tuning.costs, threads = Processors.maxThreads(Runtime.getRuntime().availableProcessors()))
    private val experience = Experience()
    private val autopilot = Autopilot(experience)
    /** Track number of subtitles the autopilot switched on, until the user chooses. */
    private var ownSubtitles = false
    /** The user changed the colours of this video. */
    private var colourAsked = false
    private val threads = ThreadLoad()
    private var charging = false
    private var charge = 1f
    private val canPip by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) }

    private var segmentPrefetch: AdaptiveSegments? = null
    private var offlineJob: kotlinx.coroutines.Job? = null
    private var offlineAddress: String? = null
    private val saveVideo = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { destination ->
        val address = offlineAddress.also { offlineAddress = null }
        if (destination != null && address != null && !hidden && !Incognito.on && offlineJob?.isActive != true) {
            ui.offlineProgress = 0
            offlineJob = lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        OfflineVideo.save(this@PlayerActivity,address,destination) { percent ->
                            withContext(Dispatchers.Main) { ui.offlineProgress = percent }
                        }
                    }
                    Toast.makeText(this@PlayerActivity,"Video saved",Toast.LENGTH_SHORT).show()
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { Toast.makeText(this@PlayerActivity,"Could not save complete video",Toast.LENGTH_LONG).show() }
                finally { ui.offlineProgress = null }
            }
        }
    }
    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) attachSubtitle(uri) }
    private val saveSrt = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        val text = speech?.track?.toSrt()
        if (uri != null && text != null) lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(text.toByteArray()) } }.isSuccess }
            toast(if (ok) R.string.subtitles_saved else R.string.subtitles_failed)
        }
    }
    private val askNetwork = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onNetworkAllowed?.invoke() else ui.castNote = getString(R.string.network_blocked)
        onNetworkAllowed = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        recents = RecentVideos(this)
        marks = Marks(this)
        online = OnlineSubtitles(this)
        audio = getSystemService(AudioManager::class.java)
        view = GestureVideoView(this, touch).apply {
            setBackgroundColor(Color.BLACK)
            useController = false // AIDX draws its own controls
        }
        setContentView(FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(-1, -1))
            addView(ComposeView(this@PlayerActivity).apply { setContent { AidxTheme { PlayerOverlay(ui, canPip, actions) } } }, FrameLayout.LayoutParams(-1, -1))
        })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, view).apply {
            // This window is always black/media-backed, not ordinary app chrome.
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        onBackPressedDispatcher.addCallback(this) { if (ui.locked) ui.touch() else leave() }
        brain.load(settings.brain)
        tuning.costs.load(settings.costs)
        experience.load(settings.experience)
        ui.brainOn = settings.autopilot; tuning.brainOn = ui.brainOn
        tuning.chip.load(settings.chip)
        mix.load(settings.mix)
        tuning.accepts = { pilot.accepts(it) }
        models = SpeechModels(this)
        ui.preset = settings.preset
        ui.showStats = settings.showStats
        ui.clearVoices = settings.clearVoices
        ui.immersive = settings.immersive
        ui.shuffle = settings.shuffle; ui.repeatAll = settings.repeatAll; ui.repeatOne = settings.repeatOne; ui.aspect = settings.aspect
        ui.skipSeconds = settings.skipSeconds.toInt()
        ui.hideMs = (settings.hideSeconds * 1000).toLong()
        if (settings.keepSpeed) ui.speed = settings.speed
        if (settings.keepBrightness && settings.brightness >= 0) window.attributes = window.attributes.apply { screenBrightness = settings.brightness.coerceAtLeast(0.01f) }
        audio.registerAudioDeviceCallback(plugged, clock)
        tuning.room.wanted = settings.immersive
        hearing()
        ui.speechCapable = SpeechEngine.available
        ui.translate = settings.translate
        ui.model = settings.model
        ui.modelsReady = SpeechModel.entries.filter(models::ready).toSet()
        ui.speechOn = ui.speechCapable && settings.speech && settings.model in ui.modelsReady
        EngineStats.listener = pipelineLog
        ambient = Ambient(view)
        actions.subtitlePercent(settings.subtitlePercent)
        if (settings.subtitleStyle.chosen) actions.subtitleStyle(settings.subtitleStyle)
        open(intent)
        lifecycleScope.launch { while (isActive) { tick(); delay(250) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_RETURN && (player != null || intent.data == null)) return // without a player, onStart makes one
        setIntent(intent)
        endCast()
        stop()
        ab.clear(); ui.abLabel = ab.label
        open(intent)
        if (!isFinishing) start() // what was shared may not be a video
    }

    private fun open(intent: Intent) {
        val shared = intent.action == Intent.ACTION_SEND
        val address = if (!shared) intent.data else sharedFile(intent) ?: SharedText.link(intent.getStringExtra(Intent.EXTRA_TEXT))?.let(Uri::parse)
        val uri = address?.toString() ?: run { if (shared) toast(R.string.nothing_shared); finish(); return }
        val waiting = PlayQueue.take(uri)
        if (!PrivateRules.mayOpen(uri, waiting != null, applicationInfo.dataDir)) { finish(); return }
        hidden = PrivateStore.holds(this, uri)
        ui.soundOnly = intent.getBooleanExtra(SOUND_ONLY, false)
        ui.askMobile = false; mobileOk = false
        looking?.cancel(); looking = null; ui.problem = ""
        if (hidden) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        remember = !hidden && settings.history && !Incognito.on && (waiting != null || recents.find(uri) != null) // also true when Android restores the screen
        val name = if (waiting == null) displayName(this, address) else ""
        if (waiting == null && M3u.maybe(uri, name, intent.type)) look(address, name) else begin(uri, waiting?.first ?: listOf(RecentVideo(uri, name)), waiting?.second ?: 0)
    }

    /** Other apps hand over channel lists like videos. A list belongs on the first page, a stream is played here. */
    private fun look(address: Uri, name: String) {
        val uri = address.toString()
        queue = emptyList(); index = 0; ui.queue = queue; ui.title = name; ui.buffering = true; ui.touch()
        looking = lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { if (uri.startsWith("http", true)) ListOpener.web(uri) else ListOpener.file(this@PlayerActivity, address, name) }
            ui.buffering = false
            when (r) {
                Opened.Stream -> { begin(uri, listOf(RecentVideo(uri, name)), 0); if (visible && cast?.active != true) start() }
                is Opened.Failed -> { ui.problem = r.why; ui.touch() }
                is Opened.Listed -> {
                    val kept = withContext(Dispatchers.IO) { runCatching { Playlists(this@PlayerActivity).keep(r.name, r.list) }.getOrNull() }
                    if (kept == null) { ui.problem = "The list could not be stored. Is the phone full?"; ui.touch(); return@launch }
                    Toast.makeText(this@PlayerActivity, ChannelRules.summary(kept, r.list), Toast.LENGTH_LONG).show()
                    startActivity(MainActivity.list(this@PlayerActivity, kept))
                    finish()
                }
            }
        }
    }
    private var looking: kotlinx.coroutines.Job? = null

    private fun begin(uri: String, videos: List<RecentVideo>, at: Int) {
        queue = videos
        index = at
        positionMs = if (settings.resume) recents.find(uri)?.resumeMs ?: 0L else 0L
        fromStartUntilMs = if (positionMs > 30_000) SystemClock.elapsedRealtime() + 8_000 else 0L
        playWhenReady = true
        ui.queue = queue
        tuning.refuse = false; tuning.sound = 0; turned = false
        memory.forget()
        if (settings.subtitlesOff) memory.chose(C.TRACK_TYPE_TEXT, null)
        readPhone()
        pilot.newVideo(order = DecoderOrder.AUTOMATIC, adaptive = adaptive())
        meter.reset()
        showItem(queue[index])
        ui.touch()
    }

    @Suppress("DEPRECATION")
    // ---- Music goes on behind the lists
    private val heard: Boolean get() = ui.music || ui.soundOnly
    /** The lists were brought in front of this screen, so closing it has to lead back to them. */
    private var listsOpened = false
    private val owner: NowPlaying.Owner = object : NowPlaying.Owner {
        override fun toggle() = actions.playPause()
        override fun next() = actions.next()
        override fun end() {
            // The stopped activity can still own a live decoder and audio session.
            // Release these immediately rather than waiting for task removal.
            try { stop() } finally { this@PlayerActivity.finish() }
        }
        override fun open() = startActivity(Intent(this@PlayerActivity, PlayerActivity::class.java).setAction(ACTION_RETURN))
    }

    /** Plays, or will as soon as enough has arrived. Leaving then must not stop it. */
    private val underway: Boolean get() = player?.let { LeaveRules.underway(it.playWhenReady, it.playbackState, reconnect.trying) } == true
    private fun leave() {
        if (!heard || hidden || !underway || cast?.active == true) { finish(); return }
        listsOpened = true
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_USER_ACTION))
    }

    override fun finish() {
        // Coming back from the lists has closed them; without this the user would land outside AIDX.
        if (listsOpened && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) startActivity(Intent(this, MainActivity::class.java))
        listsOpened = false
        super.finish()
    }

    private fun sharedFile(intent: Intent): Uri? = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)

    private fun adaptive() = queue.any { Util.inferContentType(Uri.parse(WebAddress.plain(it.uri))) != C.CONTENT_TYPE_OTHER }
    private val meter = NetMeter()

    private fun showItem(v: RecentVideo) {
        ui.title = v.title
        ui.offlineAvailable = !hidden && !Incognito.on && OfflineVideo.supported(v.uri)
        ui.index = index
        ui.problem = ""; ui.live = false; played = false
        ui.bookmarks = marks.bookmarks(v.uri)
        ui.positionMs = positionMs
        ui.durationMs = 0
        report()
        freshColours()
        playId = System.currentTimeMillis() / 1000; stalls = 0; stalledMs = 0; stallAt = 0; toldMix = false; toldNet = false; lag.reset()
        autopilot.newVideo()
        battery.reset(); tuning.saveBattery = false; tuning.chipSaving = false; tuning.plannedChip = null; tuning.planned = null
        readPhone()
        tuning.chip.newVideo()
        openedAt = SystemClock.elapsedRealtime()
        obey(Autopilot.Orders())
        ownSubtitles = false
        preview?.close()
        preview = FramePreview(RoutingDataSource.Factory(this), v.uri) { ui.preview = it }
        endRecall(false)
        setZoom(Zoom())
        soundTold = false; calm = 0
        reconnect.worked()
        intros?.close(); intros = null
        intro = if (hidden) null else IntroBook.find(settings.intros, videoKey(v.uri))
        scenes?.close(); scenes = null
        ui.scenes = emptyList(); ui.scenesNote = ""; ui.offer = null; ui.online = emptyList(); ui.onlineNote = ""
        restartSpeech()
        ui.audioDelay = marks.soundDelay(v.uri); tuning.audioDelayMs = ui.audioDelay
        ui.artwork = null
        ui.music = MusicFiles.isMusic(v.uri)
        // Music plays as it was made: no room, no voice lift, no speed left over from a film.
        tuning.room.wanted = settings.immersive && !ui.music
        if (settings.keepSpeed) { ui.speed = if (ui.music) 1f else settings.speed; player?.setPlaybackSpeed(ui.speed) }
        if (ui.aspect != Aspect.FIT) actions.aspect(ui.aspect)
        stayAwake()
        if (NowPlaying.owner === owner) NowPlaying.title = v.title
        turnedByHand = false
        findSubtitle(v)
    }

    /** A subtitle file with the video's name comes on by itself; subtitles inside the video, and those already added, go first. */
    private fun stayAwake() { if (heard) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    private fun findSubtitle(v: RecentVideo) {
        if (!settings.findSubtitles || hidden || ui.music || v.uri in subtitles || online.saved(v.uri) != null) return
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { SubtitleFinder(this@PlayerActivity, settings).near(v.uri, v.title, RoutingDataSource.Factory(this@PlayerActivity)) }.getOrNull() } ?: return@launch
            if (queue.getOrNull(index)?.uri != v.uri || ui.textTracks.any { it.selected } || cast?.active == true) return@launch
            subtitles[v.uri] = found
            if (player != null) { reloadSubtitles(); toast(R.string.subtitles_found) }
        }
    }

    // ---- Headphones: unplugging pauses, and only that pause ends when they return
    private var unplugged = false
    private val plugged = object : android.media.AudioDeviceCallback() {
        private var known = false
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) {
            if (!known) { known = true; return } // Android begins with what is there already
            if (unplugged && settings.headsetResume && added.any { it.isSink && Listening.of(listOf(it.type to it.productName.toString())) == Listening.HEADPHONES }) { unplugged = false; player?.play() }
        }
    }

    // ---- Lifecycle
    override fun onStart() {
        super.onStart()
        visible = true
        NowPlaying.hide(owner)
        Remote.player = remote
        Remote.hold(this, this)
        val p = player
        if (speech == null && ui.speechOn) restartSpeech()
        if (cast?.active == true) return
        if (p != null) showVideo(p, !ui.soundOnly) else if (!isFinishing) start()
    }

    override fun onStop() {
        visible = false
        Remote.hidden(this)
        settings.brain = brain.save()
        settings.costs = tuning.costs.save()
        settings.experience = experience.save()
        settings.mix = mix.save()
        settings.chip = tuning.chip.save()
        report()
        val p = player
        if (cast?.active == true && !isFinishing) { super.onStop(); return } // the TV keeps playing
        if (p != null && (settings.background || ui.soundOnly || ui.music) && underway && !isFinishing) { showVideo(p, false); if (heard && !hidden) NowPlaying.show(owner, ui.title, true) } else { stop(); speech?.stop(); speech = null }
        if (player == null) Remote.release(this)
        if (remember) ContinueWidget.refresh(this)
        super.onStop()
        if (hidden && !isFinishing) finish() // coming back needs the fingerprint again
    }

    override fun onDestroy() {
        audio.unregisterAudioDeviceCallback(plugged)
        if (Remote.player === remote) Remote.player = null
        Remote.release(this)
        speech?.stop(); speech = null
        preview?.close(); preview = null
        intros?.close(); scenes?.close()
        if (EngineStats.listener === pipelineLog) EngineStats.listener = null
        clock.removeCallbacksAndMessages(null)
        endCast()
        stop()
        super.onDestroy()
    }

    /** In the background only the sound continues, so nothing is decoded for an invisible picture. */
    private fun showVideo(p: ExoPlayer, on: Boolean) {
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !on).build()
    }

    // ---- Player
    private fun retireForNewPlayer() {
        // A new intent can arrive before this finishing activity's onStop.
        // Release the old resources now without opening the list in front of it.
        listsOpened = false
        try { endCast() } finally { try { stop() } finally { finish() } }
    }

    private fun start() {
        if (isFinishing || isDestroyed || player != null || queue.isEmpty()) return
        if (MobileData.ask(settings.askMobile, queue[index].uri, getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered, mobileOk)) { ui.askMobile = true; return }
        val sessionId = SessionHolder.ownership.claim(this, ::retireForNewPlayer)
            ?: run { ui.problem = "Previous playback is still closing. Please try again."; return }
        policy.reset()
        decoder = ""
        val segments=AdaptiveSegments(this).also{segmentPrefetch=it}
        val p = ExoPlayer.Builder(this, AidxRenderersFactory(this, tuning))
            .setMediaSourceFactory(ChannelSources(this, meter.takeUnless { adaptive() },segments) { visible && !hidden && !Incognito.on })
            .setLoadControl(PatientLoadControl(meter,this))
            .setSeekBackIncrementMs(ui.skipSeconds * 1000L).setSeekForwardIncrementMs(ui.skipSeconds * 1000L).build()
        p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        p.setHandleAudioBecomingNoisy(true)
        p.setWakeMode(C.WAKE_MODE_NETWORK)
        val id = audio.generateAudioSessionId()
        if (id > 0) {
            p.setAudioSessionId(id)
            effects = AudioEffects(id).also {
                ui.presets = it.presets
                ui.canBoost = it.canBoost
                ui.bands = it.bands
                ui.bandLevels = Bands.load(settings.bands, it.bands.size)
                it.preset(ui.preset, ui.bandLevels)
                it.boost(ui.boost)
            }
        }
        p.addListener(listener)
        shownUs = -1
        p.setVideoFrameMetadataListener { presentationTimeUs, _, _, _ -> shownUs = presentationTimeUs }
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
            ) {
                decoder = decoderName
                AppLog.add("player", "video decoder $decoderName")
            }
        })
        // A new player knows nothing of the old one: keep the picture hidden in the background and the user's tracks.
        memory.newPlayer()
        p.trackSelectionParameters = memory.prepare(p.trackSelectionParameters.buildUpon().apply {
            if (settings.audioLanguage.isNotEmpty()) setPreferredAudioLanguage(settings.audioLanguage)
            if (settings.textLanguage.isNotEmpty()) setPreferredTextLanguage(settings.textLanguage)
        }.build(), visible && !ui.soundOnly)
        view.player = p
        // A channel starts where it is now, not at the oldest minute its server still has.
        p.setMediaItems(queue.map(::item), index, if (positionMs > 0) positionMs else C.TIME_UNSET)
        p.repeatMode = repeats()
        p.shuffleModeEnabled = ui.shuffle
        p.pauseAtEndOfMediaItems = ui.stopAtEnd || !settings.autoNext
        p.setPlaybackSpeed(ui.speed)
        p.playWhenReady = playWhenReady
        p.prepare()
        player = p
        updatePip() // it told that it loads before it was known here
        val open = PendingIntent.getActivity(this, 0, Intent(this, PlayerActivity::class.java).setData(Uri.parse(queue[index].uri))
            .setAction(ACTION_RETURN), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val created = MediaSession.Builder(this, p).setId(sessionId).setSessionActivity(open).build()
        session = created
        if (!SessionHolder.ownership.publish(this, created)) { stop(); return }
        if (settings.background || ui.soundOnly || ui.music) runCatching { startService(Intent(this, PlaybackService::class.java)) }
    }

    private fun repeats() = if (ui.repeatOne) Player.REPEAT_MODE_ONE else if (ui.repeatAll) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF

    private fun item(v: RecentVideo): MediaItem {
        val b = MediaItem.Builder().setUri(WebAddress.plain(v.uri)).setMimeType(if (v.uri in segmented) MimeTypes.APPLICATION_M3U8 else null).setMediaId(v.uri).setMediaMetadata(MediaMetadata.Builder().setTitle(if (hidden) getString(R.string.private_video) else v.title).build())
        val added = subtitles[v.uri] ?: online.saved(v.uri)?.let { Uri.fromFile(it) to MimeTypes.APPLICATION_SUBRIP }
        added?.let { (uri, mime) ->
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
            val address = queue.getOrNull(index)?.uri.orEmpty()
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) { player?.apply { seekToDefaultPosition(); prepare() }; return } // paused for longer than the server remembers
            // Many channels are HLS streams whose address does not say so.
            if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED && address.startsWith("http", true) && segmented.add(address)) {
                // Not replaceMediaItem: the player keeps reading in the old way when only the kind differs.
                player?.apply { setMediaItems(queue.map(::item), index, C.TIME_UNSET); prepare() }
                return
            }
            val status = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
            if (Reconnect.worthIt(address, error.errorCode, status)) tryAgain(error, status)
            else if (decoding && takeTurns(error)) Unit // the other decoder continues
            else explain(error, status)
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            lag.reset()
            segmentPrefetch?.discontinuity()
            if (old.mediaItemIndex == new.mediaItemIndex) return
            save(old.mediaItemIndex, if (ui.live) 0 else old.positionMs, lengthMs)
            // Every video gets its own chance: one that AIDX or the processor could not manage says nothing about the next.
            tuning.refuse = false; tuning.sound = 0; turned = false
            pilot.newVideo(order = DecoderOrder.AUTOMATIC, adaptive = adaptive())
            player?.let { it.trackSelectionParameters = TrackMemory.askAgain(it.trackSelectionParameters) }
            index = new.mediaItemIndex
            lengthMs = 0
            positionMs = 0
            queue.getOrNull(index)?.let(::showItem)
            ab.clear(); ui.abLabel = ab.label
            memory.nextVideo()
            policy.reset()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { updatePip(); unplugged = !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY }
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            if (!ui.music && !ui.soundOnly) return
            val data = mediaMetadata.artworkData; val v = queue.getOrNull(index) ?: return
            lifecycleScope.launch {
                val picture = withContext(Dispatchers.IO) { cover(v.uri, data) }
                if (queue.getOrNull(index)?.uri == v.uri && picture != null) ui.artwork = picture
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) { ui.playing = isPlaying; AppLog.add("player", if (isPlaying) "plays" else "rests"); if (NowPlaying.owner === owner) NowPlaying.playing = isPlaying; updatePip() }
        override fun onPlaybackStateChanged(playbackState: Int) {
            ui.buffering = playbackState == Player.STATE_BUFFERING
            if(playbackState != Player.STATE_READY)segmentPrefetch?.cancel()
            updatePip()
            val now = SystemClock.elapsedRealtime()
            if (playbackState == Player.STATE_BUFFERING) { stallAt = now; lag.reset() }
            else if (stallAt > 0) { stalls++; stalledMs += now - stallAt; stallAt = 0 }
            if (playbackState == Player.STATE_READY) { played = true; ui.problem = ""; queue.getOrNull(index)?.let { marks.setSilent(it.uri, false) }; ui.live = player?.isCurrentMediaItemLive == true; if (reconnect.trying) { reconnect.worked(); hint("") } }
            if (playbackState == Player.STATE_ENDED) { ui.touch(); seen(1, 1, ended = true) }
        }
        override fun onTracksChanged(tracks: Tracks) {
            segmentPrefetch?.discontinuity()
            player?.let { p -> memory.restore(tracks, p.trackSelectionParameters)?.let { p.trackSelectionParameters = it } }
            ui.audioTracks = choices(tracks, C.TRACK_TYPE_AUDIO)
            ui.textTracks = choices(tracks, C.TRACK_TYPE_TEXT)
            helpToRead(tracks)
            tellAboutSound(tracks)
        }
        override fun onVideoSizeChanged(videoSize: VideoSize) { view.post(::shape); updatePip(); turnScreen(videoSize) } // after the view has set its own shape
    }

    private fun cover(uri: String, data: ByteArray?): Bitmap? = runCatching {
        if (data != null) {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, o)
            var n = 1; while (maxOf(o.outWidth, o.outHeight) / n > 1600) n *= 2
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = n })
        } else if (Build.VERSION.SDK_INT >= 29 && uri.startsWith("content:")) contentResolver.loadThumbnail(Uri.parse(uri), android.util.Size(1000, 1000), null) else null
    }.getOrNull()

    /** The screen follows the user's wish until the rotate button is used. */
    private fun turnScreen(size: VideoSize) {
        if (turnedByHand || ui.soundOnly) return
        requestedOrientation = when (TurnRules.wide(settings.turn, size.width, size.height, size.pixelWidthHeightRatio)) {
            true -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            false -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            // Follows the sensor, also when the phone's own rotation is locked.
            null -> if (settings.turn == Turn.PHONE) ActivityInfo.SCREEN_ORIENTATION_SENSOR else return
        }
    }
    private var turnedByHand = false
    /** Mobile data was allowed for what is open now. */
    private var mobileOk = false
    /** Until when starting over is offered. */
    private var fromStartUntilMs = 0L

    private fun choices(tracks: Tracks, type: Int): List<TrackChoice> {
        val list = ArrayList<TrackChoice>()
        tracks.groups.forEachIndexed { g, group ->
            if (group.type == type) for (t in 0 until group.length) if (group.isTrackSupported(t)) {
                val f = group.getTrackFormat(t)
                val label = if (type == C.TRACK_TYPE_AUDIO) TrackText.audio(f.language, f.label, f.channelCount, list.size) else TrackText.text(f.language, f.label, list.size)
                list += TrackChoice(label, g, t, group.isTrackSelected(t))
            }
        }
        return list
    }

    /** [remember] is false for a choice AIDX makes for a moment, such as subtitles during a replay. */
    private fun choose(type: Int, c: TrackChoice?, remember: Boolean = true) {
        val p = player ?: return
        if (remember) memory.chose(type, c?.let { TrackMemory.keys(p.currentTracks, type).firstOrNull { k -> k.second == it.group && k.third == it.track }?.first })
        val b = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, c == null)
        val group = c?.let { p.currentTracks.groups.getOrNull(it.group) }
        if (group != null) b.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, c.track))
        p.trackSelectionParameters = b.build()
    }

    private fun save(at: Int, position: Long, length: Long) {
        val v = queue.getOrNull(at) ?: return
        if (remember && !MusicFiles.isMusic(v.uri)) recents.save(v.copy(positionMs = position, durationMs = length.coerceAtLeast(0)))
    }

    private fun stop() {
        offlineJob?.cancel(); offlineAddress = null
        segmentPrefetch?.close(); segmentPrefetch=null
        val p = player
        if (p == null) {
            val oldSession = session
            session = null
            if (SessionHolder.ownership.release(this, oldSession) && oldSession != null)
                stopService(Intent(this, PlaybackService::class.java))
            oldSession?.release()
            return
        }
        NowPlaying.hide(owner)
        stopTrying()
        positionMs = if (ui.live) 0 else p.currentPosition
        playWhenReady = p.playWhenReady
        if (p.duration != C.TIME_UNSET && !ui.live) lengthMs = p.duration
        save(index, positionMs, lengthMs)
        val oldSession = session
        session = null
        // Late lifecycle callbacks from a retiring activity cannot clear the
        // replacement session or shut down its foreground playback service.
        if (SessionHolder.ownership.release(this, oldSession))
            stopService(Intent(this, PlaybackService::class.java))
        p.removeListener(listener)
        player = null
        oldSession?.release()
        effects?.release()
        effects = null
        view.player = null
        p.release()
    }

    /** Hands the video to the phone's chip inside the running player, for as long as this video lasts. */
    private fun moveToChip(message: Int) {
        val p = player ?: return
        pilot.useChip()
        p.trackSelectionParameters = TrackMemory.askAgain(p.trackSelectionParameters)
        policy.reset()
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    /**
     * One decoder of the engine failed: the other one continues at the same place, for this video only. That holds for
     * the processor and the video chip, and for AIDX's and Android's sound. False when nobody is left.
     */
    private fun takeTurns(error: PlaybackException): Boolean {
        val p = player ?: return false
        val failed = (error as? ExoPlaybackException)?.rendererFormat
        val mime = failed?.sampleMimeType.orEmpty()
        when {
            mime.startsWith("audio/") -> {
                if (tuning.sound != 0 || SoundFormats.decoder(mime) == null) return false
                tuning.sound = if (SoundFormats.ours(mime)) 2 else 1
            }
            tuning.refuse || turned -> return false
            decoder == "AIDX" || failed == null -> { pilot.useChip(); tuning.refuse = true }
            pilot.chipFails(failed.width, failed.height, failed.frameRate, broken = true) -> turned = true
            else -> return false
        }
        EngineStats.event(SystemClock.elapsedRealtime(), "Brain: the other decoder took over after an error")
        policy.reset()
        p.trackSelectionParameters = TrackMemory.askAgain(p.trackSelectionParameters)
        p.prepare()
        return true
    }
    private var turned = false

    // ---- The connection broke: keep the place and try again
    private val retry = Runnable { player?.let { if (it.playbackState == Player.STATE_IDLE) it.prepare() } }
    private var networkWatch: ConnectivityManager.NetworkCallback? = null

    /** Stays on the screen until something plays: a short message over black is easily missed. */
    private fun explain(error: PlaybackException, status: Int?) {
        val online = getSystemService(ConnectivityManager::class.java).activeNetwork != null
        ui.problem = Problems.text(queue.getOrNull(index)?.uri.orEmpty(), error.errorCode, error.errorCodeName, status, online, played)
        if (online && !played && !hidden) queue.getOrNull(index)?.uri?.takeIf { it.startsWith("http", true) }?.let { marks.setSilent(it, true) }
        ui.touch()
    }
    /** The current video or channel was heard or seen. */
    private var played = false
    /** Addresses that turned out to be HLS streams. */
    private val segmented = HashSet<String>()

    private fun tryAgain(error: PlaybackException, status: Int?) {
        val wait = reconnect.next(played)
        clock.removeCallbacks(retry)
        if (wait == null) { reconnect.worked(); hint(""); explain(error, status); return }
        hint(getString(if (played) R.string.reconnecting else R.string.connecting), keep = true)
        clock.postDelayed(retry, wait)
        if (networkWatch == null) runCatching {
            // As soon as a new network is there, waiting makes no sense any more.
            val call = object : ConnectivityManager.NetworkCallback() {
                private var known: Network? = null
                override fun onAvailable(network: Network) { val new = known != null && known != network; known = network; if (new) clock.post { if (reconnect.trying) { clock.removeCallbacks(retry); clock.postDelayed(retry, 300) } } }
                override fun onLost(network: Network) { known = null; lost = true }
                private var lost = false
                override fun onCapabilitiesChanged(network: Network, c: NetworkCapabilities) { if (lost && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) { lost = false; clock.post { if (reconnect.trying) { clock.removeCallbacks(retry); clock.postDelayed(retry, 300) } } } }
            }
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(call)
            networkWatch = call
        }
    }
    private fun stopTrying() {
        clock.removeCallbacks(retry)
        networkWatch?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        networkWatch = null
        if (reconnect.trying) { reconnect.worked(); hint("") }
    }

    /** A silent film without a word would look like a broken phone. */
    private fun tellAboutSound(tracks: Tracks) {
        val sound = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (soundTold || sound.isEmpty() || sound.any { it.isSupported }) return
        soundTold = true
        Toast.makeText(this, getString(R.string.sound_unknown, SoundFormats.label(sound[0].getTrackFormat(0).sampleMimeType)), Toast.LENGTH_LONG).show()
    }

    /** Remembers videos that were watched to the credits. */
    private fun seen(positionMs: Long, durationMs: Long, ended: Boolean = false) {
        val v = queue.getOrNull(index) ?: return
        if (remember && !ui.music && v.uri != seenUri && (ended || SeriesRules.seen(positionMs, durationMs))) { seenUri = v.uri; marks.setWatched(v.uri, true) }
    }
    private var seenUri = ""

    // ---- Openings, scenes and what to offer right now
    private fun offer(p: ExoPlayer, at: Long) {
        val skip = IntroBook.skipTo(intro, at)
        val next = p.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET && it != index }?.let(queue::getOrNull) // shuffled lists have another next one
        ui.offer = when {
            SystemClock.elapsedRealtime() < fromStartUntilMs -> Offer(START_OVER, 0)
            skip != null -> Offer("Skip intro", skip)
            SystemClock.elapsedRealtime() < fadedUntilMs && !ui.look.automatic -> Offer(REPAIR, null)
            next != null && !ui.live && p.duration > 300_000 && SeriesRules.seen(at, p.duration) -> Offer(SeriesRules.parse(next.title)?.let { "Next: ${it.label}" } ?: "Next video", null)
            else -> null
        }
    }

    /** Work for quiet moments: the opening of a series and the scenes of a film. */
    private fun explore(p: ExoPlayer, at: Long) {
        val v = queue.getOrNull(index) ?: return
        if (!p.isPlaying || !ui.brainOn || tuning.saveBattery || tuning.thermal >= 2 || !nearby(v.uri) || p.totalBufferedDuration < 5_000) return
        if (++calm < 15) return
        if (intros == null && !hidden) {
            intros = IntroFinder(this, RoutingDataSource.Factory(this), settings).also { it.start(v.uri, SeriesRules.neighbours(queue.map { q -> q.title }, index).map { i -> queue[i].uri }) }
        } else if (intro == null && ticks % 40 == 0) intro = IntroBook.find(settings.intros, videoKey(v.uri))
        val size = p.videoSize
        if (scenes == null && p.duration > 600_000 && size.width.toLong() * size.height <= 1920L * 1088) findScenes()
    }
    private var calm = 0

    private fun findScenes() {
        val v = queue.getOrNull(index) ?: return
        val length = player?.duration?.takeIf { it > 0 } ?: return
        if (scenes != null) return
        if (!nearby(v.uri) && !v.uri.startsWith("smb:", true) || Build.VERSION.SDK_INT < 27) { ui.scenesNote = "Scenes are found in videos on this phone and in shared folders."; return }
        ui.scenesNote = "Looking through the video"
        scenes = SceneFinder(this, RoutingDataSource.Factory(this), v.uri, keep = !hidden).also { f ->
            f.start(length, { ui.scenesNote = "Looking through the video, $it %" }) { ui.scenes = it; ui.scenesNote = if (it.isEmpty()) "No separate scenes found." else "" }
        }
    }

    // ---- Zoom
    private fun setZoom(z: Zoom) {
        if (z == zoom) return
        zoom = z
        view.videoSurfaceView?.apply { scaleX = z.scale; scaleY = z.scale; translationX = z.x; translationY = z.y }
    }

    private fun attachSubtitle(uri: Uri) {
        val name = displayName(this, uri)
        if (SubtitleFiles.mimeOf(name) == null) { Toast.makeText(this, R.string.subtitle_unsupported, Toast.LENGTH_LONG).show(); return }
        val v = queue.getOrNull(index) ?: return
        lifecycleScope.launch {
            val ready = withContext(Dispatchers.IO) { runCatching { SubtitleFinder(this@PlayerActivity, settings).prepare(uri, name, RoutingDataSource.Factory(this@PlayerActivity)) }.getOrNull() }
            if (ready == null) { toast(R.string.subtitle_unreadable); return@launch }
            subtitles[v.uri] = ready
            if (queue.getOrNull(index)?.uri == v.uri) reloadSubtitles()
        }
    }
    private fun reloadSubtitles() {
        settings.subtitlesOff = false
        memory.forget(C.TRACK_TYPE_TEXT) // show the new file, keep the chosen sound
        stop()
        start()
    }

    // ---- Four times a second
    private fun tick() {
        val shownPlayer = view.player ?: return
        if (ui.scrubMs == null) ui.positionMs = shownPlayer.currentPosition
        ui.durationMs = shownPlayer.duration.takeIf { it != C.TIME_UNSET } ?: 0
        ui.bufferedMs = shownPlayer.bufferedPosition
        val p = player ?: return
        if (cast?.active == true) { ui.playing = shownPlayer.isPlaying; return }
        val now = SystemClock.elapsedRealtime()
        val at = p.currentPosition
        ab.jump(at)?.let { if (p.isPlaying) p.seekTo(it) }
        if (sleep.fired(now)) p.pause()
        showSpoken(at, now)
        offer(p, at)
        ticks++
        if (ticks % 2 == 0) keepFinishTime(p, at)
        if (ticks % 4 != 0) return
        segmentPrefetch?.tick(p,visible,hidden,now)

        if (p.duration != C.TIME_UNSET && !ui.live) lengthMs = p.duration
        ui.sleepLeft = sleep.minutesLeft(now)
        tuning.thermal = if (Build.VERSION.SDK_INT >= 29) getSystemService(PowerManager::class.java).currentThermalStatus else 0
        val counters = p.videoDecoderCounters?.apply { ensureUpdated() }
        val shown = counters?.renderedOutputBufferCount ?: 0
        val dropped = counters?.droppedBufferCount ?: 0
        ui.aidx = decoder == "AIDX"
        ui.stage = EngineStats.stage
        if (ticks % 4 == 0) hearing()
        if (ticks % 4 == 2 && p.isPlaying) lookForFading(now)
        ui.chip = if (ui.aidx) null else EngineStats.chip
        ui.judging = EngineStats.upscaleMs > 0f || EngineStats.judge[0] >= 0f && EngineStats.judge[2] > 0f
        speech?.busy = ui.aidx && EngineStats.threads >= 5
        pilot.reserved = if (speech?.active==true) SPEECH_CORES else 0
        val figures = PlaybackText.stats(ui.aidx, decoder, EngineStats.threads, EngineStats.workMs, EngineStats.ease, EngineStats.stage, EngineStats.npuMs, EngineStats.reason,
            EngineStats.switches, EngineStats.ready, EngineStats.gpuNote, shown, dropped, EngineStats.damagedFrames, EngineStats.npuTask, ui.chip, EngineStats.judge, EngineStats.upscaleMs, PlaybackText.sound(tuning.room.active, tuning.room.leaveToAndroid && ui.immersive, tuning.room.listening, tuning.voices.talk))
        val (normalBytes, wifiBytes, mobileBytes) = meter.routeBytes()
        val networkFigures = if (normalBytes + wifiBytes + mobileBytes == 0L) "" else "\nNetwork: ${meter.speed()} kbit/s, default ${normalBytes / 1_000_000} MB, bound Wi-Fi ${wifiBytes / 1_000_000} MB, boost mobile ${mobileBytes / 1_000_000} MB"
        ui.stats = (if (counters == null) "" else figures + if (ui.brain.isEmpty()) "" else "\nBrain: ${ui.brain}") + networkFigures
        if (ticks % 40 == 0) ArneDiagnostics.log.flush()
        if (ticks % 40 == 0 && p.isPlaying) AppLog.add("stats", "$figures heat ${tuning.thermal}")
        if (ticks % 40 == 0 && p.isPlaying) EngineStats.colours().takeIf { it.isNotEmpty() }?.let { AppLog.add("stats", it) }
        if (ticks % 40 == 0 && p.isPlaying && ui.aidx) AppLog.add("stats", EngineStats.stages())
        if (ticks % 40 == 0 && p.isPlaying) threads.update(now, threadStats()).takeIf { it.isNotEmpty() }?.let { AppLog.add("stats", "threads $it") }
        if (ticks % 20 == 0) { readPhone(); planBattery(p, now) }
        if (ticks % 40 == 12 && p.isPlaying) report(p, shown, dropped)
        if (ui.buffering && !toldNet && WaitPlan.bufferMs(meter.speed(), if (p.duration > 0) meter.fileBytes * 8 / p.duration else 0, p.duration - at, true) > 4_000) {
            toldNet = true
            autopilot.tell(now, "Loading ahead, the connection is slower than this video")
            ui.decisions = autopilot.notes()
        }
        if (!ui.live) seen(at, p.duration)
        explore(p, at)
        tuning.voices.automatic = ui.brainOn && !tuning.saveBattery
        tuning.voices.strength = if (ui.music) 0f else if (settings.clearVoices) 1f else if (ui.brainOn && (p.audioFormat?.channelCount ?: 2) > 2) 0.3f else 0f
        steer(p, now, shown.toLong(), dropped.toLong())
        fly(p, now, shown.toLong(), dropped.toLong())
        ambient?.update(ui.brainOn && ui.aspect == Aspect.FIT && p.isPlaying && !ui.pip && battery.step == BatteryPlanner.Step.FULL && tuning.thermal < 3, p.videoSize)
        // Speeding a video up is not the decoder being slow.
        if (!p.isPlaying || p.playbackParameters.speed > 1f || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) { policy.reset(); lag.reset(); return }
        share(p, now, shown.toLong(), dropped.toLong())
    }

    /** Headphones, the phone's own speakers or something else: immersive sound works differently for each. */
    private fun hearing() {
        val heard = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                val film = android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build()
                Listening.of(audio.getAudioDevicesForAttributes(film).map { it.type to it.productName.toString() })
            } else Listening.connected(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type to it.productName.toString() })
        }.getOrDefault(Listening.OTHER)
        if (heard == tuning.room.listening) return
        tuning.room.listening = heard
        AppLog.add("sound", "plays on ${heard.label.ifEmpty { "another device" }}")
    }

    // ---- AIDX and the video chip share the videos
    /** Hands the video to the chip without a word as soon as AIDX cannot keep up. */
    private fun share(p: ExoPlayer, now: Long, shown: Long, dropped: Long) {
        val f = p.videoFormat ?: return
        if (decoder.isEmpty()) return
        if (!ui.aidx) {
            if (!toldMix && pilot.gaveToChip(f.width, f.height, f.frameRate)) { toldMix = true; autopilot.tell(now, "Video chip decodes this heavy video") }
            // The chip can struggle too, for example with an unusual file.
            if (!turned && policy.tooSlow(now, shown, dropped) && pilot.chipFails(f.width, f.height, f.frameRate, broken = false)) {
                turned = true
                autopilot.tell(now, "Processor took over, the video chip was late")
                p.trackSelectionParameters = TrackMemory.askAgain(p.trackSelectionParameters)
                lag.reset(); policy.reset()
            }
            return
        }
        val need = EngineStats.workMs * Effort.SPARE / Processors.frameMs(realFps(f.frameRate))
        if (lag.lagging(now, need, mostThreads(f.sampleMimeType) - pilot.reserved, EngineStats.ease, EngineStats.ready, shown, dropped)) {
            report(p, shown.toInt(), dropped.toInt()) // keeps what AIDX managed
            if (!pilot.lags(f.width, f.height, f.frameRate, now)) { lag.reset(); return }
            toldMix = true
            autopilot.tell(now, "Video chip took over, too heavy for the processor")
            EngineStats.event(now, "Brain: %.1f threads needed, moving to the video chip".format(java.util.Locale.ROOT, need))
            playId++; lastPlay = "" // the chip's figures get their own line
            p.trackSelectionParameters = TrackMemory.askAgain(p.trackSelectionParameters)
            lag.reset(); policy.reset()
        } else if (lag.smooth) pilot.runsWell(f.width, f.height, f.frameRate)
    }
    private fun mostThreads(mime: String?): Int { val n = Runtime.getRuntime().availableProcessors(); return if (mime == MimeTypes.VIDEO_AV1) n else Processors.maxThreads(n) }
    private val lag = LagWatch()
    private var toldMix = false
    private var toldNet = false

    /** One line of figures per playback, kept so that a problem can still be examined later. */
    private fun report(p: ExoPlayer? = null, shown: Int = 0, dropped: Int = 0) {
        val f = p?.videoFormat
        if (p != null && f != null) lastPlay = "%s %dx%d %.4g/s %d kbit/s, %s, %d shown %d dropped, work %.0f ms, %d threads, ease %d, %d ready, heat %d, stalls %d for %d ms, buffer %d ms, network %d kbit/s, picture %s, clean %.2f by %s in %.1f ms, upscale %.1f ms".format(
            java.util.Locale.ROOT, f.sampleMimeType, f.width, f.height, realFps(f.frameRate), f.bitrate / 1000, decoder, shown, dropped, if (ui.aidx) EngineStats.workMs else 0f, if (ui.aidx) EngineStats.threads else 0,
            if (ui.aidx) EngineStats.ease else 0, if (ui.aidx) EngineStats.ready else 0, tuning.thermal, stalls, stalledMs, p.totalBufferedDuration, meter.speed(),
            ui.chip?.name ?: if (ui.aidx) "AIDX" else "DIRECT", EngineStats.judge[0], if (EngineStats.judge[2] > 0f) "NPU" else "CPU", EngineStats.judge[1], if (ui.aidx && EngineStats.npuTask == NpuTask.DETAIL) EngineStats.npuMs else EngineStats.upscaleMs)
        if (p != null && lastPlay.isNotEmpty()) lastPlay += EngineStats.history().filter { it.atMs >= openedAt }.take(5).joinToString("") { " | ${(SystemClock.elapsedRealtime() - it.atMs) / 1000} s before: ${it.text}" }
        if (lastPlay.isEmpty()) return
        settings.plays = PlayBook.add(settings.plays, playId, lastPlay)
        if (p == null) lastPlay = ""
    }
    private var lastPlay = ""
    private var playId = 0L
    private var stalls = 0
    private var stalledMs = 0L
    private var stallAt = 0L

    private fun threadStats(): List<String> = runCatching {
        java.io.File("/proc/self/task").listFiles().orEmpty().mapNotNull { runCatching { java.io.File(it, "stat").readText() }.getOrNull() }
    }.getOrDefault(emptyList())

    // ---- Colours
    private val fadedFilm = FadedFilm()
    /** Until when the repair is offered; -1 once it was, so it is offered once per video. */
    private var fadedUntilMs = 0L
    private fun lookForFading(now: Long) {
        if (fadedUntilMs != 0L || !ui.brainOn || ui.look.changed) return
        if (EngineStats.scene?.let(fadedFilm::faded) == true) fadedUntilMs = now + 12_000
    }
    /** Every video starts with its own colours, exactly as they were made, or with what the user chose before. */
    private fun freshColours() {
        fadedFilm.forget(); fadedUntilMs = 0L
        EngineStats.scene = null
        ui.compare = false; tuning.compare = false
        colourAsked = kept.changed
        setLook(kept)
    }
    /** What the user chose for the picture; every video starts with it until it is changed again. */
    private val kept: PictureLook get() = Looks.load(settings.look)
    private fun setLook(value: PictureLook) { ui.look = value; tuning.look = value }

    // ---- The brain: which processor does what
    private fun readPhone() {
        val state = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        charging = (state?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val scale = state?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        charge = (state?.getIntExtra(BatteryManager.EXTRA_LEVEL, scale) ?: scale).toFloat() / scale
        if (Build.VERSION.SDK_INT >= 29) tuning.thermal = getSystemService(PowerManager::class.java).currentThermalStatus
        val own = window.attributes.screenBrightness
        val light = if (own >= 0f) own else Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
        pilot.phone(
            Situation(0, 0, 0f, tuning.thermal, light.coerceIn(0f, 1f), charge, charging),
            Brain.Rules(if (EnergyPriority.qualityFirst(charge, charging)) Goal.QUALITY else Goal.BATTERY, npuPossible = EngineStats.npuTask == NpuTask.DETAIL && Processors.npuName.isNotEmpty() && EngineStats.npuUsable,
                detail = EngineStats.npuTask == NpuTask.DETAIL, sharpen = ui.brainOn, needsColour = colourAsked,
                chipEffectsPossible = (ui.brainOn || tuning.look.changed) && !tuning.chipSaving,
                maxChipWork = if (tuning.saveBattery) ChipWork.entries[maxOf(ChipWork.LIGHT.ordinal, EngineStats.chipCeiling.ordinal)] else EngineStats.chipCeiling,
                qualityFirst = EnergyPriority.qualityFirst(charge, charging), protectBattery = tuning.saveBattery),
        )
    }

    private fun steer(p: ExoPlayer, now: Long, shown: Long, dropped: Long) {
        val f = p.videoFormat ?: return
        if (!visible || !p.isPlaying || decoder.isEmpty() || shown < 5) return
        val steady = p.playbackParameters.speed == 1f && !ui.speechOn && speech?.active != true && !ui.pip && ui.panel == Panel.NONE && ui.scrubMs == null && !ui.music
        val manager = getSystemService(BatteryManager::class.java)
        val amps = BatteryReading.amps(manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))
        val actualChip = if (EngineStats.chip == ChipWork.FULL && tuning.rest) ChipWork.LIGHT else EngineStats.chip
        val actual = Pilot.plan(ui.aidx, EngineStats.stage, EngineStats.npuTask, actualChip)
        val sampleContext = listOf(decoder, f.sampleMimeType, f.bitrate / 500_000, tuning.look, tuning.rest, tuning.saveBattery, tuning.compare,
            EngineStats.upscaleMs > 0f, tuning.voices.automatic, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        val step = pilot.step(now, actual, f.width, f.height, f.frameRate, steady, amps, shown, dropped, realFps(f.frameRate),
            samplingContext = sampleContext, chargeUah = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER))
        step.sample?.let { sample ->
            AppLog.add("stats", "Energy: ${actual.label}, device drain ${sample.amps?.let { "%.0f mA".format(java.util.Locale.ROOT,it*1000) } ?: "unreliable"}, frame drops ${"%.2f".format(java.util.Locale.ROOT,sample.dropShare*100)}%, learned windows ${brain.samples(actual)}")
        }
        tuning.plannedChip = step.chipWork
        tuning.plannedWhy = step.why
        tuning.planned = step.stage
        ui.brain = step.why
        step.text?.let { EngineStats.event(now, it) }
        if (step.moveDecoder) {
            p.trackSelectionParameters = TrackMemory.askAgain(p.trackSelectionParameters)
            policy.reset()
        }
    }

    private fun realFps(declared: Float) = EngineStats.fps.takeIf { ui.aidx && it > 0f } ?: declared

    // ---- The autopilot: looks at everything once a second and corrects what can be better
    private fun fly(p: ExoPlayer, now: Long, shown: Long, dropped: Long) {
        val f = p.videoFormat ?: return
        if (!ui.brainOn || !p.isPlaying || ui.pip || decoder.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 30 && now - headroomAtMs >= 10_000) { // Android answers only now and then
            headroomAtMs = now
            headroom = getSystemService(PowerManager::class.java).getThermalHeadroom(20).takeIf { it.isFinite() && it > 0f }
        }
        val m = Autopilot.Moment(
            now, ui.picture, f.width, f.height, realFps(f.frameRate), f.bitrate, EngineStats.screenWidth, EngineStats.screenHeight, tuning.thermal, headroom,
            if (ui.aidx) EngineStats.stage != EnhanceStage.NONE else ui.chip == ChipWork.FULL, shown, dropped, java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY),
            audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1),
            EngineStats.bars, f.rotationDegrees % 360 != 0, f.pixelWidthHeightRatio, if (view.height > 0) view.width.toFloat() / view.height else 0f,
        )
        obey(autopilot.step(m))
        val notes = autopilot.notes()
        val first = notes.firstOrNull()
        if (first != null && first != ui.decisions.firstOrNull()) EngineStats.event(now, "Brain: ${PlaybackText.decision(first)}")
        ui.decisions = notes
    }
    private var headroom: Float? = null
    private var headroomAtMs = 0L

    private fun obey(o: Autopilot.Orders) {
        tuning.sharpness = if (ui.brainOn) o.sharpness else 0f
        tuning.leveller.strength = o.loudness
        tuning.restWhy = o.why
        tuning.rest = o.rest
        if (tuning.crop != o.crop) { tuning.crop = o.crop; ui.cropped = o.crop != null; shape() }
    }

    /** The frame around the picture follows what is left of it after cutting off black bars. */
    private fun shape() {
        val size = player?.videoSize ?: return
        if (size.width <= 0 || size.height <= 0) return
        val full = size.width * size.pixelWidthHeightRatio / size.height
        view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)?.setAspectRatio(ui.aspect.ratio ?: tuning.crop?.shape(full) ?: full)
    }

    /** Subtitles come on by themselves when the sound is in a language the phone's owner has not set. */
    private fun helpToRead(tracks: Tracks) {
        if (memory.off(C.TRACK_TYPE_TEXT) || !ui.brainOn || ownSubtitles || ui.speechOn || ui.textTracks.isEmpty() || ui.textTracks.any { it.selected }) return
        val spoken = ui.audioTracks.firstOrNull { it.selected } ?: return
        val list = resources.configuration.locales
        val languages = (0 until list.size()).map { list[it].language }
        val texts = ui.textTracks.map { t -> tracks.groups[t.group].getTrackFormat(t.track).let { it.language to it.label } }
        val pick = autopilot.subtitles(SystemClock.elapsedRealtime(), tracks.groups[spoken.group].getTrackFormat(spoken.track).language, texts, languages) ?: return
        ownSubtitles = true
        choose(C.TRACK_TYPE_TEXT, ui.textTracks[pick], remember = false)
        ui.decisions = autopilot.notes()
    }

    /** Finish on battery: measures the real drain and gives up extras, then AIDX's decoder, before the film is cut short. */
    private fun planBattery(p: ExoPlayer, now: Long) {
        val manager = getSystemService(BatteryManager::class.java)
        if (!ui.brainOn || EnergyPriority.qualityFirst(charge, charging) || p.duration == C.TIME_UNSET) {
            val wasSaving = tuning.saveBattery
            battery.reset(); tuning.saveBattery = false; tuning.chipSaving = false; ui.batteryText = ""
            if (wasSaving) readPhone()
            return
        }
        if (!p.isPlaying) return
        val left = ((p.duration - p.currentPosition) / p.playbackParameters.speed.coerceAtLeast(0.25f)).toLong()
        // Some phones report discharge as negative, others as positive.
        val drain = kotlin.math.abs(manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE).takeIf { it != 0 && it != Int.MIN_VALUE }
            ?: manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).takeIf { it != Int.MIN_VALUE } ?: 0)
        val changed = battery.update(now, charging || manager.isCharging, manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER), drain, left)
        ui.batteryText = when {
            battery.hoursLeft == null -> ""
            battery.step != BatteryPlanner.Step.FULL -> "Saving battery to reach the end"
            else -> "Estimated battery lasts to the end"
        }
        tuning.saveBattery = battery.step != BatteryPlanner.Step.FULL
        tuning.chipSaving = battery.step == BatteryPlanner.Step.SAVER
        if (changed) {
            readPhone()
            EngineStats.event(now, "Battery: ${battery.step.label}")
        }
    }

    /** Finish by a set time: dialogue keeps its pace, the stretches between are shortened. */
    private fun keepFinishTime(p: ExoPlayer, at: Long) {
        val end = finishAtMs ?: return
        if (p.duration == C.TIME_UNSET || !p.isPlaying) return
        val heard = speech?.track
        val plan = FinishPlanner.plan(p.duration - at, end - System.currentTimeMillis(), heard?.dialogueShare())
        val speed = if (heard?.dialogueShare() != null && heard.speaking(at)) plan.dialogue else plan.gaps
        val time = android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(end))
        ui.finishText = if (plan.reachable) "Finishes by $time" else "Too late for $time, going as fast as possible"
        if (kotlin.math.abs(speed - p.playbackParameters.speed) > 0.03f) p.setPlaybackSpeed(Math.round(speed * 100) / 100f)
    }

    /** Subtitles shown only for a replay go away again. [now] false: a new video starts, and only the timer must not reach it. */
    private fun endRecall(now: Boolean) {
        val r = recallEnds ?: return
        clock.removeCallbacks(r); recallEnds = null
        player?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, textWasOff).build() }
        if (!now) recallUntilMs = 0
    }

    // ---- Automatic subtitles
    private fun showSpoken(at: Long, now: Long) {
        if(Incognito.on) {
            speech?.stop();speech=null;ui.spoken="";ui.found=emptyList()
            ui.speechNote=if(ui.speechOn)"Automatic subtitles paused in private playback" else ""
            return
        }
        val s = speech
        s?.positionMs = at
        s?.durationMs = lengthMs
        s?.thermal = tuning.thermal
        ui.speechNote = s?.status.orEmpty()
        val visible = ui.speechOn && (settings.speech || now < recallUntilMs)
        ui.spoken = if (s != null && visible) s.track.at(at - tuning.subtitleDelayMs)?.text.orEmpty() else ""
    }

    private fun restartSpeech() {
        speech?.stop()
        speech = null
        ui.found = emptyList()
        val v = queue.getOrNull(index) ?: return
        if (Incognito.on || !ui.speechOn || !models.ready(ui.model)) return
        speech = AutoSubtitles(this, RoutingDataSource.Factory(this), v.uri).also {
            it.positionMs=positionMs;it.thermal=tuning.thermal;it.start(models.file(ui.model),ui.translate)
        }
    }

    // ---- Picture in picture
    private fun pipParams(): PictureInPictureParams {
        val size = player?.videoSize ?: VideoSize.UNKNOWN
        val (w, h) = PipRules.shape(size.width, size.height, size.pixelWidthHeightRatio)
        val b = PictureInPictureParams.Builder().setAspectRatio(Rational(w, h))
        val area = Rect()
        if (view.videoSurfaceView?.getGlobalVisibleRect(area) == true) b.setSourceRectHint(area)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setAutoEnterEnabled(PipRules.autoEnter(settings.pip && !heard, underway, ui.locked) && cast?.active != true)
            b.setSeamlessResizeEnabled(true)
        }
        return b.build()
    }
    private fun updatePip() { if (canPip) runCatching { setPictureInPictureParams(pipParams()) } }
    private fun enterPip() { if (canPip) runCatching { enterPictureInPictureMode(pipParams()) } }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && PipRules.autoEnter(settings.pip && !heard, underway, ui.locked)) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        ui.pip = isInPictureInPictureMode
        setZoom(Zoom())
        if (isInPictureInPictureMode) ui.panel = Panel.NONE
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
        override val enabled get() = !ui.locked && player != null && cast?.active != true

        override fun wants(kind: DragKind) = when (kind) { DragKind.SEEK -> settings.swipeSeek; DragKind.BRIGHTNESS -> settings.swipeBrightness; DragKind.VOLUME -> settings.swipeVolume }
        override fun tap() { if (ui.controls) ui.controls = false else ui.touch() }
        override fun doubleTap(side: Int) { if (side == 0 || !settings.tapSkip) actions.playPause() else actions.skip(side > 0) }
        override fun hold(on: Boolean) {
            player?.setPlaybackSpeed(if (on) settings.holdSpeed else ui.speed)
            if (on) hint("${settings.holdSpeed}× speed".replace(".0", ""), keep = true) else hint("")
        }
        private var loudest = 1f
        override fun dragStart(kind: DragKind) {
            when (kind) {
                DragKind.SEEK -> { from = player?.currentPosition ?: 0; target = from }
                DragKind.BRIGHTNESS -> level = window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                DragKind.VOLUME -> { level = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) + ui.boost / 100f; loudest = GestureRules.loudest(level, ui.canBoost) }
            }
        }
        override fun drag(kind: DragKind, dx: Float, dy: Float) {
            if (kind == DragKind.SEEK) {
                target = GestureRules.seekTarget(from, dx, view.width, lengthMs)
                ui.touch()
                actions.scrub(target)
                return
            }
            val v = GestureRules.level(level, dy, view.height, if (kind == DragKind.VOLUME) loudest else 1f)
            ui.level = kind to v
            if (kind == DragKind.BRIGHTNESS) window.attributes = window.attributes.apply { screenBrightness = v.coerceAtLeast(0.01f) }
            else volume(v)
        }
        /** Up to 1 the phone's volume, above it the boost. */
        private fun volume(v: Float) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(v.coerceAtMost(1f) * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0)
            val more = Math.round((v - 1f).coerceAtLeast(0f) * 100)
            if (more != ui.boost) actions.boost(more)
        }
        override val zoomed get() = zoom.on
        override fun pinch(factor: Float, x: Float, y: Float, dx: Float, dy: Float) {
            val s = view.videoSurfaceView ?: return
            if (!settings.pinch) return
            setZoom(ZoomRules.pinch(zoom, factor, x, y, dx, dy, s.width, s.height))
            if (factor != 1f) hint("%.1f×".format(zoom.scale))
        }
        override fun pinchEnd() = setZoom(ZoomRules.settle(zoom))
        override fun dragEnd(kind: DragKind, cancelled: Boolean) {
            ui.level = null
            if (kind == DragKind.BRIGHTNESS && settings.keepBrightness) settings.brightness = window.attributes.screenBrightness
            if (kind == DragKind.SEEK) { actions.scrub(null); if (!cancelled) actions.seek(target) }
        }
    }

    private val actions = object : PlayerActions {
        private val shown: Player? get() = view.player
        override fun close() = leave()
        override fun playPause() { shown?.let { if (it.playbackState == Player.STATE_IDLE) { ui.problem = ""; reconnect.worked(); clock.removeCallbacks(retry); it.prepare(); it.play() } else if (it.playbackState == Player.STATE_ENDED) { it.seekTo(0); it.play() } else if (it.isPlaying) it.pause() else it.play() } }
        override fun skip(forward: Boolean) {
            shown?.let { if (forward) it.seekForward() else it.seekBack() }
            ui.flash = (kotlin.math.abs(ui.flash) + 1) * if (forward) 1 else -1
        }
        override fun next() = go { it.seekToNextMediaItem() }
        override fun previous() = go { it.seekToPreviousMediaItem() }
        override fun playItem(index: Int) = go { it.seekToDefaultPosition(index); it.play() }
        /** After an error the player rests, and moving on alone would not wake it. */
        private fun go(move: (ExoPlayer) -> Unit) {
            val p = player ?: return
            ui.problem = ""; reconnect.worked(); clock.removeCallbacks(retry); hint("")
            move(p)
            if (p.playbackState == Player.STATE_IDLE) { p.prepare(); p.play() }
        }
        override fun retry() { if (queue.isEmpty()) open(intent) else playPause() }
        override fun scrub(ms: Long?) { ui.scrubMs = ms; if (ms == null) ui.preview = null else preview?.request(ms) }
        override fun seek(ms: Long) {
            val to = if (ui.durationMs > 0) ms.coerceIn(0, ui.durationMs) else ms.coerceAtLeast(0)
            shown?.seekTo(to)
            ui.positionMs = to
        }
        override fun enterPip() = this@PlayerActivity.enterPip()
        override fun soundOnly(on: Boolean) {
            ui.soundOnly = on
            stayAwake(); updatePip()
            val p = player ?: return
            showVideo(p, !on)
            if (on) { listener.onMediaMetadataChanged(p.mediaMetadata); runCatching { startService(Intent(this@PlayerActivity, PlaybackService::class.java)) } }
        }
        override fun shuffle(on: Boolean) { ui.shuffle = on; settings.shuffle = on; player?.shuffleModeEnabled = on }
        override fun repeatAll(on: Boolean) { ui.repeatAll = on; if (on) ui.repeatOne = false; keepRepeat(); player?.repeatMode = repeats() }
        override fun keepQueue(name: String) { if (!hidden) Playlists(this@PlayerActivity).add(name, queue); hint(if (hidden) "Private videos cannot be put into playlists" else "Saved in $name") }
        override fun mobileData(yes: Boolean) { ui.askMobile = false; if (yes) { mobileOk = true; start() } else finish() }
        override fun band(index: Int, level: Int) {
            hands(Autopilot.Part.SOUND)
            ui.bandLevels = ui.bandLevels.toMutableList().also { if (index in it.indices) it[index] = level.coerceIn(-150, 150) }
            settings.bands = Bands.save(ui.bandLevels)
            effects?.preset(AudioEffects.OWN, ui.bandLevels)
        }
        override fun subtitleStyle(style: SubtitleStyle) {
            ui.subtitleStyle = style; settings.subtitleStyle = style
            val v = view.subtitleView ?: return
            if (!style.chosen) { v.setApplyEmbeddedStyles(true); v.setUserDefaultStyle(); return }
            v.setApplyEmbeddedStyles(false)
            v.setStyle(androidx.media3.ui.CaptionStyleCompat(SubtitleStyle.colours[style.colour].second, SubtitleStyle.backs[style.back].second, Color.TRANSPARENT,
                intArrayOf(androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE)[style.edge],
                Color.BLACK, if (style.bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT))
        }
        override fun frame(forward: Boolean) {
            val p = player ?: return
            if (p.isPlaying) { p.pause(); return }
            if (p.playbackState == Player.STATE_BUFFERING) return // the last step is still on its way
            seek(FrameStep.target(if (shownUs >= 0) shownUs else p.currentPosition * 1000, realFps(p.videoFormat?.frameRate ?: 0f), forward))
        }
        override fun takeOffer() { val o = ui.offer ?: return; ui.offer = null; if (o.label == REPAIR) { fadedUntilMs = -1L; change(ui.look.copy(automatic = true)) } else if (o.label == START_OVER) { fromStartUntilMs = 0L; seek(0) } else if (o.seekTo != null) seek(o.seekTo) else next() }
        override fun scenes() { ui.panel = Panel.SCENES; if (ui.scenes.isEmpty()) findScenes() }
        override fun sceneWords(atMs: Long): String = speech?.track?.all().orEmpty().firstOrNull { it.startMs in atMs..atMs + 60_000 }?.text.orEmpty()
        override fun immersive(on: Boolean) { ui.immersive = on; settings.immersive = on; tuning.room.wanted = on && !ui.music }
        override fun clearVoices(on: Boolean) { ui.clearVoices = on; settings.clearVoices = on; tuning.voices.strength = if (on) 1f else 0f }
        override fun subtitleKey(key: String) { online.key = key; ui.onlineNote = "" }
        override val hasSubtitleKey get() = online.key.isNotEmpty()
        override fun searchSubtitles() {
            val v = queue.getOrNull(index) ?: return
            val list = resources.configuration.locales
            val languages = (0 until list.size()).map { list[it].language } + "en"
            ui.online = emptyList(); ui.onlineNote = "Searching…"
            lifecycleScope.launch {
                val found = withContext(Dispatchers.IO) { runCatching { online.search(v.title, v.uri, RoutingDataSource.Factory(this@PlayerActivity), languages) } }
                if (queue.getOrNull(index)?.uri != v.uri) return@launch
                ui.online = found.getOrDefault(emptyList()).take(20)
                ui.onlineNote = found.fold({ if (it.isEmpty()) "Nothing found for “${SubtitleRules.ask(v.title).title}”" else "" }, { it.message ?: "The search did not work" })
            }
        }
        override fun takeSubtitle(s: FoundSubtitle) {
            val v = queue.getOrNull(index) ?: return
            ui.onlineNote = "Loading…"
            lifecycleScope.launch {
                val got = withContext(Dispatchers.IO) { runCatching { online.download(s, v.uri) } }
                ui.onlineNote = got.fold({ "" }, { it.message ?: "The download did not work" })
                if (got.isSuccess && queue.getOrNull(index)?.uri == v.uri) { ui.panel = Panel.NONE; subtitles.remove(v.uri); reloadSubtitles() }
            }
        }
        override fun lock(on: Boolean) { ui.locked = on; ui.touch(); updatePip() }
        override fun rotate() {
            val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            turnedByHand = true
            requestedOrientation = if (wide) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        override fun stats(on: Boolean) { ui.showStats = on; settings.showStats = on }
        override fun aspect(next: Aspect) {
            ui.aspect = next; settings.aspect = next
            if (next != Aspect.FIT) hands(Autopilot.Part.BARS)
            shape()
            view.resizeMode = when (next) {
                Aspect.FIT, Aspect.TV, Aspect.WIDE, Aspect.DOUBLE, Aspect.CINEMA -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                Aspect.CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                Aspect.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
        }
        override fun brain(on: Boolean) {
            ui.brainOn = on; settings.autopilot = on; tuning.brainOn = on
            if (!on) obey(Autopilot.Orders())
        }
        override fun showBars() = hands(Autopilot.Part.BARS, undoes = true)
        /** From now on this belongs to the user. */
        private fun hands(part: Autopilot.Part, undoes: Boolean = false) {
            autopilot.byHand(part, SystemClock.elapsedRealtime(), undoes)
            if (part == Autopilot.Part.BARS) { tuning.crop = null; ui.cropped = false; shape() }
            if (part == Autopilot.Part.SOUND) tuning.leveller.strength = 0f
            ui.decisions = autopilot.notes()
        }
        override fun speed(value: Float) { cancelFinish(); ui.speed = value; if (settings.keepSpeed && !ui.music) settings.speed = value; player?.setPlaybackSpeed(value) }
        override fun repeatOne(on: Boolean) { ui.repeatOne = on; if (on) ui.repeatAll = false; keepRepeat(); player?.repeatMode = repeats() }
        private fun keepRepeat() { settings.repeatOne = ui.repeatOne; settings.repeatAll = ui.repeatAll }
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
        override fun finishAt(hour: Int, minute: Int) {
            val zone = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()).toLong()
            finishAtMs = FinishPlanner.nextTime(System.currentTimeMillis() + zone, hour, minute) - zone
            player?.let { keepFinishTime(it, it.currentPosition) }
        }
        override fun cancelFinish() {
            if (finishAtMs == null) return
            finishAtMs = null
            ui.finishText = ""
            player?.setPlaybackSpeed(ui.speed)
        }
        override fun bookmark() {
            val v = queue.getOrNull(index) ?: return
            val at = shown?.currentPosition ?: return
            setMarks(v.uri, MarkRules.add(ui.bookmarks, at))
            hint("Bookmark at ${TimeText.clock(at)}")
        }
        override fun removeBookmark(ms: Long) { queue.getOrNull(index)?.let { setMarks(it.uri, ui.bookmarks - ms) } }
        private fun setMarks(uri: String, list: List<Long>) { ui.bookmarks = list; marks.setBookmarks(uri, list) }

        override fun audioTrack(choice: TrackChoice) = choose(C.TRACK_TYPE_AUDIO, choice)
        override fun preset(index: Int) { hands(Autopilot.Part.SOUND); ui.preset = index; settings.preset = index; effects?.preset(index, ui.bandLevels) }
        override fun boost(percent: Int) { hands(Autopilot.Part.SOUND); ui.boost = percent; effects?.boost(percent) }
        override fun audioDelay(ms: Int) {
            ui.audioDelay = ms
            if (remember) queue.getOrNull(index)?.let { marks.setSoundDelay(it.uri, ms) }
            tuning.audioDelayMs = ms
            // Restart the clock with the new offset once the user stops tapping.
            restart?.let(clock::removeCallbacks)
            restart = Runnable { player?.let { it.seekTo(it.currentPosition) } }.also { clock.postDelayed(it, 400) }
        }

        override fun textTrack(choice: TrackChoice?) {
            recallEnds?.let(clock::removeCallbacks); recallEnds = null // from now on the user decides
            settings.subtitlesOff = choice == null
            hands(Autopilot.Part.SUBTITLES, undoes = choice == null && ownSubtitles)
            choose(C.TRACK_TYPE_TEXT, choice)
        }
        override fun addSubtitle() = pickSubtitle.launch(arrayOf("*/*"))
        override fun subtitlePercent(percent: Int) {
            ui.subtitlePercent = percent
            settings.subtitlePercent = percent
            view.subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * percent / 100f)
        }
        override fun subtitleDelay(ms: Int) { ui.subtitleDelay = ms; tuning.subtitleDelayMs = ms }
        override fun speech(on: Boolean) {
            settings.speech = on
            if (on && !models.ready(ui.model)) { downloadModel(); return }
            ui.speechOn = on
            restartSpeech()
        }
        override fun translate(on: Boolean) { ui.translate = on; settings.translate = on; if (ui.speechOn) restartSpeech() }
        override fun model(model: SpeechModel) { ui.model = model; settings.model = model; if (ui.speechOn) { ui.speechOn = models.ready(model); restartSpeech() } }
        override fun downloadModel() {
            if (ui.download != null) return
            val m = ui.model
            ui.download = 0
            lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) { runCatching { models.download(m, { ui.download = it }, { isDestroyed }) }.exceptionOrNull() }
                ui.download = null
                ui.modelsReady = SpeechModel.entries.filter(models::ready).toSet()
                if (error != null) Toast.makeText(this@PlayerActivity, getString(R.string.download_failed, error.message), Toast.LENGTH_LONG).show()
                else if (settings.speech && ui.model == m) { ui.speechOn = true; restartSpeech() }
            }
        }
        override fun saveOffline() {
            val v = queue.getOrNull(index) ?: return
            if (hidden || Incognito.on || ui.live || !OfflineVideo.supported(v.uri) || offlineJob?.isActive == true || player?.currentMediaItem?.localConfiguration?.drmConfiguration != null) return
            offlineAddress = v.uri
            val suffix = Uri.parse(v.uri).lastPathSegment?.substringAfterLast('.', "mp4")?.take(6).orEmpty()
            val name = v.title.substringBeforeLast('.').map { if (it == '/' || it == '\\') '_' else it }.joinToString("").take(100).ifBlank { "Video" }
            saveVideo.launch("$name.${suffix.ifBlank { "mp4" }}")
        }
        override fun cancelOffline() { offlineJob?.cancel() }
        override fun exportSpoken() {
            val text = speech?.track?.toSrt().orEmpty()
            if (text.isEmpty()) toast(R.string.nothing_heard) else saveSrt.launch(ui.title.substringBeforeLast('.') + ".srt")
        }
        override fun findSpoken(words: String) { ui.found = speech?.track?.search(words).orEmpty() }
        override fun recall() {
            val p = player ?: return
            val back = speech?.track?.previous(p.currentPosition)?.startMs?.minus(300) ?: (p.currentPosition - SEEK_MS)
            val until = p.currentPosition
            // Show subtitles for the replay only, then put everything back.
            val hidden = ui.textTracks.none { it.selected }
            if (hidden && ui.textTracks.isNotEmpty() && !ui.speechOn) {
                textWasOff = C.TRACK_TYPE_TEXT in p.trackSelectionParameters.disabledTrackTypes
                choose(C.TRACK_TYPE_TEXT, ui.textTracks.first(), remember = false)
                recallEnds?.let(clock::removeCallbacks)
                recallEnds = Runnable { endRecall(true) }.also { clock.postDelayed(it, (until - back).coerceIn(3_000, 20_000) + 2_000) }
            }
            recallUntilMs = SystemClock.elapsedRealtime() + (until - back) + 2_000
            seek(back)
            p.play()
        }

        override fun look(value: PictureLook) { settings.look = Looks.save(value); change(value) }
        /** For this video only, such as the repair that was offered for it. */
        private fun change(value: PictureLook) {
            setLook(value)
            val first = value.changed && !colourAsked
            colourAsked = value.changed
            if (first) { readPhone(); pilot.hurry() } // colour needs AIDX, so bring it back now
        }
        override fun compare(on: Boolean) { ui.compare = on; tuning.compare = on }
        override fun screenshot() = savePicture()
        override fun findDevices() {
            if (LocalNetwork.needed(this@PlayerActivity)) {
                onNetworkAllowed = { this@PlayerActivity.findDevices() }
                askNetwork.launch(LocalNetwork.PERMISSION)
            } else this@PlayerActivity.findDevices()
        }
        override fun cast(device: CastDevice) { cast?.connect(device) }
        override fun stopCast() { cast?.disconnect() }
    }

    /** What a paired browser sees and does. Private videos keep their name to themselves. */
    private val remote = object : RemotePlayer {
        override fun state(): Map<String, Any?> = mapOf(
            "open" to (player != null), "title" to if (hidden) getString(R.string.private_video) else ui.title, "playing" to ui.playing, "at" to ui.positionMs, "length" to ui.durationMs,
            "volume" to audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1),
            "audio" to ui.audioTracks.map { mapOf("label" to it.label, "on" to it.selected) }, "text" to ui.textTracks.map { mapOf("label" to it.label, "on" to it.selected) },
        )
        override fun act(what: String, value: String): Boolean {
            if (player == null || hidden) return false
            when (what) {
                "toggle" -> actions.playPause()
                "back" -> actions.skip(false)
                "forward" -> actions.skip(true)
                "next" -> actions.next()
                "previous" -> actions.previous()
                "seek" -> actions.seek(value.toLongOrNull() ?: return false)
                "volume" -> audio.setStreamVolume(AudioManager.STREAM_MUSIC, (value.toIntOrNull() ?: return false).coerceIn(0, 100) * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 100, 0)
                "audio" -> actions.audioTrack(ui.audioTracks.getOrNull(value.toIntOrNull() ?: return false) ?: return false)
                "text" -> actions.textTrack(ui.textTracks.getOrNull(value.toIntOrNull() ?: return false))
                "close" -> finish()
                else -> return false
            }
            return true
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
                    showVideo(p, visible)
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
        val bitmap = Bitmap.createBitmap((size.width * (tuning.crop?.let { 1 - it.left - it.right } ?: 1f)).toInt().coerceAtLeast(1), (size.height * (tuning.crop?.let { 1 - it.top - it.bottom } ?: 1f)).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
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
        private const val SPEECH_CORES = 2
        private const val SEEK_MS = 10_000L
        private const val ACTION_RETURN = "com.aidx.app.RETURN"

        private const val SOUND_ONLY = "soundOnly"
        private const val START_OVER = "Start from the beginning"

        fun intent(context: Context, uri: Uri, soundOnly: Boolean = false) = Intent(context, PlayerActivity::class.java).setData(uri).putExtra(SOUND_ONLY, soundOnly)

        fun displayName(context: Context, uri: Uri): String = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: StreamLink.title(uri.toString()).ifEmpty { "Video" }
    }
}
