package com.aidx.app

import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import dev.n2k02.updater.N2K02UpdateScreen
import dev.n2k02.updater.hasPendingUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val recent = mutableStateOf(emptyList<RecentVideo>())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LiveUpdater.init(this)
        enableEdgeToEdge()
        setContent { AidxTheme { AidxApp(recent.value) { recent.value = RecentVideos(this).load() } } }
    }

    override fun onResume() {
        super.onResume()
        AppLog.repeat(AppSettings(this).plays)
        recent.value = RecentVideos(this).load()
        LiveUpdater.onResume(this)
    }
}

internal enum class Screen(val title: String, val icon: ImageVector) {
    HOME("Home", Icons.Rounded.Movie),
    NETWORK("Network folders", Icons.Rounded.Lan),
    PRIVATE("Private folder", Icons.Rounded.Lock),
    SETTINGS("Settings", Icons.Rounded.Settings),
    BRAIN("Brain", Icons.Rounded.AutoAwesome),
    PLAYBACK("Playback", Icons.Rounded.PlayCircle),
    FORMATS("Formats", Icons.Rounded.VideoFile),
    UPDATES("About & updates", Icons.Rounded.Info),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AidxApp(recent: List<RecentVideo>, reload: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val settings = remember(context) { AppSettings(context) }
    val store = remember(context) { RecentVideos(context) }
    var page by rememberSaveable { mutableStateOf(Screen.HOME) }
    val updaterState by LiveUpdater.controller.status.collectAsState()
    val quitCoordinator = remember(activity) {
        AppShutdownCoordinator(
            cleanupActions = listOf({ LiveUpdater.controller.cancel() }),
            finishActivity = { activity?.finishAndRemoveTask() },
        )
    }
    fun play(queue: List<RecentVideo>, uri: String) {
        PlayQueue.set(queue)
        context.startActivity(PlayerActivity.intent(context, Uri.parse(uri)))
    }
    BackHandler(enabled = page != Screen.HOME) { page = if (page == Screen.SETTINGS || page == Screen.NETWORK || page == Screen.PRIVATE) Screen.HOME else Screen.SETTINGS }

    Scaffold(
        topBar = {
            TopAppBar(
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
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = page == Screen.HOME || page == Screen.NETWORK || page == Screen.PRIVATE,
                    onClick = { page = Screen.HOME },
                    icon = { Icon(Icons.Rounded.Movie, null) },
                    label = { Text("Home") },
                )
                NavigationBarItem(
                    selected = page != Screen.HOME && page != Screen.NETWORK && page != Screen.PRIVATE,
                    onClick = { page = Screen.SETTINGS },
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
        },
    ) { padding ->
        AnimatedContent(page, transitionSpec = { (fadeIn() + slideInHorizontally { it / 12 }) togetherWith fadeOut() }, label = "page") { screen ->
        if (screen == Screen.HOME) {
            HomePage(recent, Modifier.padding(padding), play = ::play, onNetwork = { page = Screen.NETWORK }, onPrivate = { page = Screen.PRIVATE }, onRemove = { store.remove(it.uri); reload() })
            return@AnimatedContent
        }
        if (screen == Screen.PRIVATE) {
            PrivatePage(Modifier.padding(padding), play = ::play)
            return@AnimatedContent
        }
        if (screen == Screen.NETWORK) {
            NetworkPage(Modifier.padding(padding), play = ::play)
            return@AnimatedContent
        }
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (screen) {
                Screen.HOME, Screen.NETWORK, Screen.PRIVATE -> Unit
                Screen.SETTINGS -> {
                    SettingsLink(Screen.BRAIN, "Decides which processor does what, by itself") { page = it }
                    SettingsLink(Screen.PLAYBACK, "Picture in picture, background sound, gestures") { page = it }
                    SettingsLink(Screen.FORMATS, "What AIDX decodes itself") { page = it }
                    HorizontalDivider(Modifier.padding(top = 8.dp))
                    ListItem(
                        headlineContent = { Text("About & updates") },
                        supportingContent = { Text(if (updaterState.hasPendingUpdate()) "Update available" else "Version and update checks") },
                        leadingContent = { Icon(Icons.Rounded.Info, null) },
                        trailingContent = { dev.n2k02.updater.N2K02UpdateBadge(updaterState) },
                        modifier = Modifier.clickable { page = Screen.UPDATES },
                    )
                }
                Screen.PLAYBACK -> PlaybackPage(settings)
                Screen.BRAIN -> BrainPage(settings)
                Screen.FORMATS -> Coverage.entries.forEach {
                    ListItem(
                        headlineContent = { Text(it.format) },
                        supportingContent = { Text(it.detail) },
                        trailingContent = { if (it.own) Text("AIDX", color = MaterialTheme.colorScheme.primary) },
                    )
                }
                Screen.UPDATES -> {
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
}

@Composable
private fun SettingsLink(target: Screen, detail: String, open: (Screen) -> Unit) = ListItem(
    headlineContent = { Text(target.title) },
    supportingContent = { Text(detail) },
    leadingContent = { Icon(target.icon, null) },
    modifier = Modifier.clickable { open(target) },
)

/** Nothing to choose: what works on a video, what was learned, and what was decided last. */
@Composable
private fun BrainPage(settings: AppSettings) {
    val cores = Runtime.getRuntime().availableProcessors()
    var lessons by remember { mutableStateOf(Experience().apply { load(settings.experience) }.lessons()) }
    var learned by remember { mutableStateOf(listOf(settings.brain, settings.experience, settings.costs, settings.mix, settings.chip).any { it.isNotEmpty() }) }
    val events = remember { EngineStats.history() }
    Text("The brain watches every video and gives each part of the work to whatever does it best on this phone. There is nothing to set.", style = MaterialTheme.typography.bodyMedium)
    Node("CPU", "AIDX's own decoders, on up to $cores cores. Also listens for automatic subtitles.", Color(0xFF4FC3F7))
    Node("Chip", "The phone's video chip decodes what is too heavy for the processor.", Color(0xFFCE93D8))
    Node("GPU", "Lifts haze, revives dull colours, cleans compression damage, sharpens and enlarges, whoever decoded the picture.", Color(0xFF81C784))
    Node("NPU", if (Processors.npuName.isEmpty()) "Not offered to apps by this phone. The CPU judges the pictures instead." else "Judges how damaged a video is while it plays, and adds missing detail to small videos when it is fast enough.", Color(0xFFFFB74D))
    if (lessons.isNotEmpty()) {
        Text("What it learned", style = MaterialTheme.typography.titleMedium)
        lessons.forEach { (what, helped, tried) -> Text("$what: helped $helped of $tried times", style = MaterialTheme.typography.bodyMedium) }
    }
    if (events.isNotEmpty()) {
        Text("Latest decisions", style = MaterialTheme.typography.titleMedium)
        val now = remember { android.os.SystemClock.elapsedRealtime() }
        events.take(8).forEach { Text("${TimeText.clock(now - it.atMs)} ago   ${it.text}", style = MaterialTheme.typography.bodyMedium) }
    }
    if (learned) TextButton(onClick = { settings.forgetLessons(); lessons = emptyList(); learned = false }) { Text("Forget what it learned") }
    HorizontalDivider()
    SpeedTestCard()
}

@Composable
private fun PlaybackPage(settings: AppSettings) {
    var pip by remember { mutableStateOf(settings.pip) }
    var background by remember { mutableStateOf(settings.background) }
    var gestures by remember { mutableStateOf(settings.gestures) }
    var resume by remember { mutableStateOf(settings.resume) }
    var next by remember { mutableStateOf(settings.autoNext) }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { /* sound continues either way */ }
    Toggle("Picture in picture", "Keep the video in a small window when you leave the app", pip) { pip = it; settings.pip = it }
    Toggle("Background sound", "Keep playing sound when the video is not visible", background) {
        background = it; settings.background = it
        if (it && Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    var plan by remember { mutableStateOf(settings.batteryPlan) }
    var glow by remember { mutableStateOf(settings.ambient) }
    Toggle("Finish on battery", "If the battery would not last to the end, pause extras, then let the video chip do everything", plan) { plan = it; settings.batteryPlan = it }
    Toggle("Ambient light", "Fill the empty bars with the colours of the picture", glow) { glow = it; settings.ambient = it }
    Toggle("Gestures", "Swipe to seek or change brightness and volume, double-tap to skip, hold for 2×", gestures) { gestures = it; settings.gestures = it }
    Toggle("Resume", "Continue a video where you stopped", resume) { resume = it; settings.resume = it }
    Toggle("Play next", "Continue with the next video in the list", next) { next = it; settings.autoNext = it }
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
private fun Node(name: String, work: String, colour: Color) = Card(shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(colour), contentAlignment = Alignment.Center) { Text(name, color = Color.Black, style = MaterialTheme.typography.labelLarge) }
        Spacer(Modifier.width(14.dp))
        Text(work, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Toggle(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) = ListItem(
    headlineContent = { Text(title) },
    supportingContent = { Text(detail) },
    trailingContent = { Switch(checked = checked, onCheckedChange = onChange) },
)
