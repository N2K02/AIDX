package com.aidx.app

import androidx.compose.ui.graphics.luminance

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.*
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aidx.engine.Coverage
import com.aidx.engine.EngineStats
import com.aidx.engine.Experience
import com.aidx.engine.Processors
import com.aidx.engine.SpeedClips
import com.aidx.engine.SpeedTest
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.n2k02.updater.N2K02UpdateScreen
import dev.n2k02.updater.hasPendingUpdate
import dev.n2k02.theme.N2K02DashboardPanel
import dev.n2k02.theme.N2K02DashboardTone
import dev.n2k02.theme.N2K02SettingsGroup
import dev.n2k02.theme.N2K02SettingsRow
import dev.n2k02.theme.N2K02SettingsDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val recent = mutableStateOf(emptyList<RecentVideo>())
    /** The icon's menu asked for a link. */
    private val shortcutLink = mutableStateOf(false)
    /** A list that came from another app and is to be shown. */
    private val shownList = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LiveUpdater.init(this)
        enableEdgeToEdge()
        setContent {
            AidxTheme {
                val lightStatus = MaterialTheme.colorScheme.surface.luminance() > 0.179f
                val lightNavigation = MaterialTheme.colorScheme.surfaceContainer.luminance() > 0.179f
                SideEffect {
                    WindowInsetsControllerCompat(window, window.decorView).apply {
                        isAppearanceLightStatusBars = lightStatus
                        isAppearanceLightNavigationBars = lightNavigation
                    }
                }
                AidxApp(recent.value, { recent.value = RecentVideos(this).load() }, shortcutLink, shownList)
            }
        }
        if (savedInstanceState == null) shortcut(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); shortcut(intent) }

    private fun shortcut(intent: Intent) {
        when (intent.action) {
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> playSpoken(intent.getStringExtra(SearchManager.QUERY).orEmpty())
            "com.aidx.app.LINK" -> shortcutLink.value = true
            LIST -> shownList.value = intent.getStringExtra(LIST)
            "com.aidx.app.CONTINUE" -> RecentVideos(this).load().firstOrNull()?.let { PlayQueue.set(listOf(it)); startActivity(PlayerActivity.intent(this, Uri.parse(it.uri))) }
        }
    }

    /** Music or videos somebody asked for by voice. Without words, any music will do. */
    private fun playSpoken(words: String) {
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                val songs = runCatching { MusicLibrary(this@MainActivity).load() }.getOrDefault(emptyList())
                val library = VideoLibrary(this@MainActivity)
                val videos = if (words.isBlank() || !library.allowed()) emptyList() else LibraryRules.visible(runCatching { library.load() }.getOrDefault(emptyList()), AppSettings(this@MainActivity).hiddenFolders)
                MusicShelves.search(words, songs).map { it.card }.ifEmpty { LibraryRules.view(videos, null, words, LibrarySort.NAME) }
            }.map { RecentVideo(it.uri, it.title) }
            if (found.isEmpty()) { Toast.makeText(this@MainActivity, R.string.nothing_matches, Toast.LENGTH_LONG).show(); return@launch }
            PlayQueue.set(found)
            startActivity(PlayerActivity.intent(this@MainActivity, Uri.parse(found[0].uri)))
        }
    }

    override fun onStart() { super.onStart(); Guard(this).back(); Remote.hold(this, this) }
    override fun onStop() { Remote.hidden(this); Remote.release(this); if (!isChangingConfigurations) Guard(this).left(); super.onStop() }

    override fun onResume() {
        super.onResume()
        AppLog.repeat(AppSettings(this).plays)
        recent.value = RecentVideos(this).load()
        LiveUpdater.onResume(this)
    }

    companion object {
        private const val LIST = "com.aidx.app.LIST"
        /** Shows one of AIDX's lists on the first page, also when that page waits behind the player. */
        fun list(context: android.content.Context, name: String) = Intent(context, MainActivity::class.java).setAction(LIST).putExtra(LIST, name).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}

internal enum class Screen(val title: String, val icon: ImageVector) {
    HOME("Home", Icons.Rounded.Movie),
    NETWORK("Network folders", Icons.Rounded.Lan),
    PRIVATE("Private folder", Icons.Rounded.Lock),
    SETTINGS("Settings", Icons.Rounded.Settings),
    BRAIN("Brain", Icons.Rounded.AutoAwesome),
    PLAYBACK("Playback", Icons.Rounded.PlayCircle),
    STREAMING("Streaming & downloads", Icons.Rounded.CloudDownload),
    CONTROLS("Player controls", Icons.Rounded.TouchApp),
    LANGUAGE("Languages & subtitles", Icons.Rounded.Subtitles),
    LIBRARY("Library & history", Icons.Rounded.VideoLibrary),
    PARENTAL("Parental control", Icons.Rounded.ChildCare),
    REMOTE("Remote control", Icons.Rounded.SettingsRemote),
    APP("Backup & permissions", Icons.Rounded.Save),
    FORMATS("Formats", Icons.Rounded.VideoFile),
    UPDATES("About & updates", Icons.Rounded.Info),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AidxApp(recent: List<RecentVideo>, reload: () -> Unit, shortcutLink: MutableState<Boolean>, shownList: MutableState<String?>) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val settings = remember(context) { AppSettings(context) }
    val store = remember(context) { RecentVideos(context) }
    var page by rememberSaveable { mutableStateOf(Screen.HOME) }
    val guard = remember(context) { Guard(context) }
    /** What waits for the parental PIN. */
    var asked by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun guarded(then: () -> Unit) { if (guard.locked) asked = then else then() }
    // Coming back after a while, or with the page restored by Android: the PIN counts again.
    LifecycleResumeEffect(page) {
        if (guard.locked && page != Screen.HOME) page = Screen.HOME
        onPauseOrDispose { }
    }
    val wantsLink = rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(shortcutLink.value) { if (shortcutLink.value) { shortcutLink.value = false; page = Screen.HOME; guarded { wantsLink.value = true } } }
    LaunchedEffect(shownList.value) { if (shownList.value != null) page = Screen.HOME }
    // The PIN opens one page or one action, not AIDX for the rest of the day.
    LaunchedEffect(page) { if (page == Screen.HOME) guard.close() }
    val updaterState by LiveUpdater.controller.status.collectAsState()
    val quitCoordinator = remember(activity) {
        AppShutdownCoordinator(
            cleanupActions = listOf(
                { NowPlaying.owner?.end() },
                { context.stopService(Intent(context, PlaybackService::class.java)) },
                { context.stopService(Intent(context, MusicService::class.java)) },
                { Remote.quit() },
                { LiveUpdater.controller.cancel() },
            ),
            finishActivity = { Incognito.on = false; activity?.finishAndRemoveTask() },
        )
    }
    fun play(queue: List<RecentVideo>, uri: String, soundOnly: Boolean = false) {
        PlayQueue.set(queue)
        context.startActivity(PlayerActivity.intent(context, Uri.parse(uri), soundOnly))
    }
    // The player waits behind the lists; going back must leave AIDX, not open it again.
    BackHandler(enabled = page == Screen.HOME && NowPlaying.owner != null) { activity?.moveTaskToBack(true) }
    BackHandler(enabled = page != Screen.HOME) { page = if (page == Screen.SETTINGS || page == Screen.NETWORK || page == Screen.PRIVATE) Screen.HOME else Screen.SETTINGS }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(page.icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(page.title, maxLines = 1)
                    }
                },
                actions = {
                    dev.n2k02.updater.N2K02AppIcon(Modifier.size(28.dp))
                    Text("AIDX", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 6.dp, end = 12.dp))
                },
            )
        },
        bottomBar = { Column {
            NowPlayingBar()
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                NavigationBarItem(
                    selected = page == Screen.HOME || page == Screen.NETWORK || page == Screen.PRIVATE,
                    onClick = { page = Screen.HOME },
                    icon = { Icon(Icons.Rounded.Movie, null) },
                    label = { Text("Home") },
                )
                NavigationBarItem(
                    selected = page != Screen.HOME && page != Screen.NETWORK && page != Screen.PRIVATE,
                    onClick = { guarded { page = Screen.SETTINGS } },
                    icon = { dev.n2k02.updater.N2K02UpdateBadgedIcon(updaterState) { Icon(Icons.Rounded.Settings, null) } },
                    label = { Text("Settings") },
                )
                NavigationBarItem(
                    selected = false,
                    onClick = { quitCoordinator.quit() },
                    icon = { Icon(Icons.Rounded.PowerSettingsNew, null) },
                    label = { Text("Quit") },
                )
            }
        } },
    ) { padding ->
        AnimatedContent(page, transitionSpec = { (fadeIn() + slideInHorizontally { it / 12 }) togetherWith fadeOut() }, label = "page") { screen ->
        if (screen == Screen.HOME) {
            HomePage(recent, Modifier.padding(padding), wantsLink, shownList, ::guarded, play = ::play, onNetwork = { guarded { page = Screen.NETWORK } }, onPrivate = { guarded { page = Screen.PRIVATE } }, onRemove = { store.remove(it.uri); reload() }, onChange = reload)
            return@AnimatedContent
        }
        if (screen == Screen.PRIVATE) {
            PrivatePage(Modifier.padding(padding), play = { q, u -> play(q, u) })
            return@AnimatedContent
        }
        if (screen == Screen.NETWORK) {
            NetworkPage(Modifier.padding(padding), play = { q, u -> play(q, u) })
            return@AnimatedContent
        }
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (screen) {
                Screen.HOME, Screen.NETWORK, Screen.PRIVATE -> Unit
                Screen.SETTINGS -> {
                    N2K02SettingsGroup("Player") {
                        SettingsLink(Screen.BRAIN, "Decides which processor does what, by itself") { page = it }
                        N2K02SettingsDivider()
                        SettingsLink(Screen.PLAYBACK, "Leaving the app, next video, screen, mobile data") { page = it }
                        N2K02SettingsDivider()
                        SettingsLink(Screen.STREAMING, "Network modes, boost and video cache") { page = it }
                        N2K02SettingsDivider()
                        SettingsLink(Screen.CONTROLS, "Swipes, taps, how far to skip") { page = it }
                        N2K02SettingsDivider()
                        SettingsLink(Screen.LANGUAGE, "Preferred languages, subtitle files") { page = it }
                    }
                    N2K02SettingsGroup("Library & access") {
                        SettingsLink(Screen.LIBRARY, "Folders, what was watched, incognito") { page = it }
                        N2K02SettingsDivider()
                        SettingsLink(Screen.PARENTAL, "A PIN for settings, links and deleting") { page = it }
                        N2K02SettingsDivider()
                        SettingsLink(Screen.REMOTE, "Control AIDX from a browser on your Wi-Fi") { page = it }
                    }
                    N2K02SettingsGroup("App") {
                        SettingsLink(Screen.APP, "Save and restore everything, app permissions") { page = it }
                        N2K02SettingsDivider()
                        SettingsLink(Screen.FORMATS, "What AIDX decodes itself") { page = it }
                        N2K02SettingsDivider()
                        N2K02SettingsRow(title = "About & updates", icon = Icons.Rounded.Info,
                            subtitle = if (updaterState.hasPendingUpdate()) "Update available" else "Version and update checks",
                            onClick = { page = Screen.UPDATES },
                            trailing = { dev.n2k02.updater.N2K02UpdateBadge(updaterState) })
                    }
                }
                Screen.PLAYBACK -> PlaybackPage(settings)
                Screen.STREAMING -> StreamingPage(settings)
                Screen.CONTROLS -> ControlsPage(settings)
                Screen.LANGUAGE -> LanguagePage(settings)
                Screen.LIBRARY -> LibraryPage(settings, recent, reload)
                Screen.PARENTAL -> ParentalPage()
                Screen.REMOTE -> RemotePage(settings)
                Screen.APP -> AppPage(reload)
                Screen.BRAIN -> BrainPage(settings)
                Screen.FORMATS -> N2K02SettingsGroup {
                    Coverage.entries.forEachIndexed { index, entry ->
                        if (index > 0) N2K02SettingsDivider()
                        N2K02SettingsRow(title = entry.format, subtitle = entry.detail,
                            trailing = { if (entry.own) Text("AIDX", color = MaterialTheme.colorScheme.primary) })
                    }
                }
                Screen.UPDATES -> {
                    LaunchedEffect(Unit) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            if (SubtitleLetters.verifyNative()) android.util.Log.i("AIDX-AI", "RUST_SUBTITLE_UTF8_PARITY_OK")
                            if (M3u.verifyNative()) android.util.Log.i("AIDX-AI", "RUST_PLAYLIST_INDEX_PARITY_OK")
                            SceneNative.verified()
                            LocalMediaNative.verified()
                        }
                    }
                    val experimental by LiveUpdater.experimentalEnabled.collectAsState()
                    N2K02UpdateScreen(
                        controller = LiveUpdater.controller,
                        installGuard = LiveUpdater.installGuard,
                        modifier = Modifier.padding(horizontal = 8.dp),
                        experimentalEnabled = experimental,
                        onExperimentalEnabledChange = LiveUpdater::setExperimentalEnabled,
                    )
                }
            }
        }
        } // page transition
    }
    asked?.let { then -> PinDialog(guard, onDismiss = { asked = null }) { asked = null; then(); if (page == Screen.HOME) guard.close() } }
}

@Composable
private fun SettingsLink(target: Screen, detail: String, open: (Screen) -> Unit) =
    N2K02SettingsRow(title = target.title, subtitle = detail, icon = target.icon, onClick = { open(target) })

/** Nothing to choose: what works on a video, what was learned, and what was decided last. */
@Composable
private fun BrainPage(settings: AppSettings) {
    val cores = Runtime.getRuntime().availableProcessors()
    var lessons by remember { mutableStateOf(Experience().apply { load(settings.experience) }.lessons()) }
    var learned by remember { mutableStateOf(listOf(settings.brain, settings.experience, settings.costs, settings.mix, settings.chip).any { it.isNotEmpty() }) }
    val events = remember { EngineStats.history() }
    Text("AIDX is one engine with four parts. The brain gives each part of the work to whatever does it best on this phone, and lets another part step in when one cannot. There is nothing to set.", style = MaterialTheme.typography.bodyMedium)
    N2K02DashboardPanel(Modifier.fillMaxWidth()) {
        Node("CPU", "Decodes pictures and sound with AIDX's own code, on up to $cores cores. Also listens for automatic subtitles.", N2K02DashboardTone.INFO)
        Node("Chip", "The phone's video chip decodes what would be hard work for the processor.", N2K02DashboardTone.NEUTRAL)
        Node("GPU", "Lifts haze, revives dull colours, cleans compression damage, sharpens and enlarges, whoever decoded the picture.", N2K02DashboardTone.GOOD)
        Node("NPU", if (Processors.npuName.isEmpty()) "Not offered to apps by this phone. The CPU judges the pictures instead." else "Judges how damaged a video is while it plays, and upscales videos to twice their size when the screen is sharper and it is fast enough.", if (Processors.npuName.isEmpty()) N2K02DashboardTone.NEUTRAL else N2K02DashboardTone.INFO)
    }
    if (lessons.isNotEmpty() || learned) N2K02SettingsGroup("What it learned") {
        lessons.forEach { (what, helped, tried) ->
            N2K02SettingsRow(title = what, subtitle = "Helped $helped of $tried times")
            N2K02SettingsDivider()
        }
        if (learned) TextButton(onClick = { settings.forgetLessons(); lessons = emptyList(); learned = false }, modifier = Modifier.padding(horizontal = 12.dp)) { Text("Forget what it learned") }
    }
    if (events.isNotEmpty()) N2K02SettingsGroup("Latest decisions") {
        val now = remember { android.os.SystemClock.elapsedRealtime() }
        events.take(8).forEachIndexed { i, event ->
            if (i > 0) N2K02SettingsDivider()
            N2K02SettingsRow(title = event.text, subtitle = "${TimeText.clock(now - event.atMs)} ago")
        }
    }
    N2K02DashboardPanel(Modifier.fillMaxWidth()) { SpeedTestCard() }
}

/** Decodes public clips in every format and shows whether this phone is fast enough for them. */
@Composable
private fun SpeedTestCard() {
    val scope = rememberCoroutineScope()
    val results = remember { mutableStateMapOf<String, String>() }
    var running by remember { mutableStateOf("") }
    Text("Speed test", style = MaterialTheme.typography.titleMedium)
    Text("Loads ${SpeedClips.all.size} short clips (about 170 MB, better on Wi-Fi) and decodes each as fast as this phone can. Nothing is stored.", style = MaterialTheme.typography.bodyMedium)
    TextButton(enabled = running.isEmpty(), onClick = {
        results.clear()
        scope.launch {
            try {
                for (clip in SpeedClips.all) {
                    running = clip.name
                    val text = withContext(Dispatchers.Default) {
                        runCatching { SpeedTest.run(clip).text() }.getOrElse { "Not tested: ${it.message ?: it.javaClass.simpleName}" }
                    }
                    results[clip.name] = text
                    AppLog.add("speed", "${clip.name}: $text")
                }
            } finally { running = "" }
        }
    }) { Text(if (running.isEmpty()) "Start" else "Testing $running") }
    SpeedClips.all.forEach { c -> results[c.name]?.let { Text("${c.name}\n$it", style = MaterialTheme.typography.bodyMedium) } }
}

@Composable
private fun Node(name: String, work: String, tone: N2K02DashboardTone) {
    val colors = tone.colorsFor(MaterialTheme.colorScheme.surfaceContainerLow)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(15.dp), color = colors.container, contentColor = colors.ink) {
            Box(Modifier.widthIn(min = 50.dp).padding(vertical = 14.dp, horizontal = 8.dp), contentAlignment = Alignment.Center) {
                Text(name, style = MaterialTheme.typography.labelLarge)
            }
        }
        Text(work, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}
