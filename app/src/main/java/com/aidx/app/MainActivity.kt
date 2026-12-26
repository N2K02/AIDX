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
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.aidx.engine.Coverage
import com.aidx.engine.Brain
import com.aidx.engine.DecoderOrder
import com.aidx.engine.EngineStats
import com.aidx.engine.EnhanceMode
import com.aidx.engine.Experience
import com.aidx.engine.Goal
import com.aidx.engine.Plan
import com.aidx.engine.Processors
import com.aidx.engine.Situation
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
    SETTINGS("Settings", Icons.Rounded.Settings),
    AUTOPILOT("Autopilot", Icons.Rounded.AutoAwesome),
    PLAYBACK("Playback", Icons.Rounded.PlayCircle),
    DECODER("Decoder", Icons.Rounded.Tune),
    PROCESSORS("Processors", Icons.Rounded.Memory),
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
    BackHandler(enabled = page != Screen.HOME) { page = if (page == Screen.SETTINGS || page == Screen.NETWORK) Screen.HOME else Screen.SETTINGS }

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
                    selected = page == Screen.HOME || page == Screen.NETWORK,
                    onClick = { page = Screen.HOME },
                    icon = { Icon(Icons.Rounded.Movie, null) },
                    label = { Text("Home") },
                )
                NavigationBarItem(
                    selected = page != Screen.HOME && page != Screen.NETWORK,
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
            HomePage(recent, Modifier.padding(padding), play = ::play, onNetwork = { page = Screen.NETWORK }, onRemove = { store.remove(it.uri); reload() })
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
                Screen.HOME, Screen.NETWORK -> Unit
                Screen.SETTINGS -> {
                    SettingsLink(Screen.AUTOPILOT, "AIDX runs the player by itself") { page = it }
                    SettingsLink(Screen.PLAYBACK, "Picture in picture, background sound, gestures") { page = it }
                    SettingsLink(Screen.DECODER, "Which decoder plays a video first") { page = it }
                    SettingsLink(Screen.PROCESSORS, "How the CPU, GPU and NPU share the work") { page = it }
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
                Screen.AUTOPILOT -> AutopilotPage(settings)
                Screen.DECODER -> DecoderPage(settings)
                Screen.PROCESSORS -> ProcessorsPage(settings)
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

@Composable
private fun AutopilotPage(settings: AppSettings) {
    var on by remember { mutableStateOf(settings.autopilot) }
    var known by remember { mutableStateOf(settings.experience) }
    val lessons = remember(known) { Experience().apply { load(known) }.lessons() }
    Toggle("Autopilot", "Watches every video, looks ahead, decides, and takes back what does not help", on) { on = it; settings.autopilot = it }
    listOf(
        "Processors" to "Cores, threads and the NPU follow what the next pictures need. Extras pause before the phone gets hot.",
        "Picture" to "Sharpness fits the size on your screen and the quality of the file. Colours are repaired scene by scene. Black bars inside a video are cut off when the picture gets larger.",
        "Screen" to "The refresh rate follows the video.",
        "Sound" to "Quiet speech comes up and sudden noise down, more so at night or at low volume.",
        "Subtitles" to "Switched on when a video speaks a language your phone is not set to.",
    ).forEach { (name, detail) -> ListItem(headlineContent = { Text(name) }, supportingContent = { Text(detail) }) }
    Text("What you change yourself while watching stays as you set it.", style = MaterialTheme.typography.bodyMedium)
    if (lessons.isEmpty()) return
    Text("What it learned on this phone", style = MaterialTheme.typography.titleMedium)
    lessons.forEach { (what, helped, tried) -> Text("$what: helped $helped of $tried times", style = MaterialTheme.typography.bodyMedium) }
    TextButton(onClick = { settings.experience = ""; known = "" }) { Text("Forget this") }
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
    Toggle("Finish on battery", "If the battery would not last to the end, pause extras. If the video chip may be used, it takes over next.", plan) { plan = it; settings.batteryPlan = it }
    Toggle("Ambient light", "Fill the empty bars with the colours of the picture", glow) { glow = it; settings.ambient = it }
    Toggle("Gestures", "Swipe to seek or change brightness and volume, double-tap to skip, hold for 2×", gestures) { gestures = it; settings.gestures = it }
    Toggle("Resume", "Continue a video where you stopped", resume) { resume = it; settings.resume = it }
    Toggle("Play next", "Continue with the next video in the list", next) { next = it; settings.autoNext = it }
}

@Composable
private fun DecoderPage(settings: AppSettings) {
    var order by remember { mutableStateOf(settings.order) }
    var goal by remember { mutableStateOf(settings.goal) }
    Choice("AIDX + video chip", "AIDX decodes everything this phone can keep up with. The video chip helps with videos that are too heavy.", order == DecoderOrder.MIX) {
        order = DecoderOrder.MIX; settings.order = order
    }
    Choice("AIDX only", "AIDX decodes every video it can, however heavy, and shares the work between CPU, GPU and NPU", order == DecoderOrder.AIDX_FIRST) {
        order = DecoderOrder.AIDX_FIRST; settings.order = order
    }
    Choice("Save power", "Measures what AIDX and the video chip cost on this phone and picks the better one, before and during a video", order == DecoderOrder.AUTOMATIC) {
        order = DecoderOrder.AUTOMATIC; settings.order = order
    }
    Choice("Video chip only", "The phone's video chip decodes everything. Best for battery.", order == DecoderOrder.ANDROID_FIRST) {
        order = DecoderOrder.ANDROID_FIRST; settings.order = order
    }
    HorizontalDivider()
    SpeedTestCard()
    if (order != DecoderOrder.AUTOMATIC) return
    HorizontalDivider()
    Text("Aim for", style = MaterialTheme.typography.titleMedium)
    Goal.entries.forEach { g ->
        Choice(g.label, when (g) {
            Goal.BATTERY -> "The cheapest way wins, usually the video chip"
            Goal.BALANCED -> "AIDX's picture while it is worth the power"
            Goal.QUALITY -> "AIDX's picture unless the phone gets hot"
        }, goal == g) { goal = g; settings.goal = g }
    }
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
private fun ProcessorsPage(settings: AppSettings) {
    var mode by remember { mutableStateOf(settings.enhance) }
    val cores = Runtime.getRuntime().availableProcessors()
    val events = remember { EngineStats.history() }
    Node("CPU", "Decodes on up to ${Processors.maxThreads(cores)} of $cores cores. It reads several pictures at the same time, learns what a picture costs from its size and uses only as many cores as the next ones need.", Color(0xFF4FC3F7))
    Node("GPU", "Converts colours, scales, applies AI colour, and sharpens whenever the NPU does not.", Color(0xFF81C784))
    Node("NPU", if (Processors.npuName.isEmpty()) "Not offered to apps by this phone." else "Adds the detail a small video lacks on this screen, and can sharpen others. When it is too slow or the phone is hot the GPU takes over. (${Processors.npuName})", Color(0xFFFFB74D))
    Text("Picture enhancement", style = MaterialTheme.typography.titleMedium)
    Choice("Automatic", "The brain moves it between NPU and GPU while a video plays", mode == EnhanceMode.AUTO) { mode = EnhanceMode.AUTO; settings.enhance = mode }
    Choice("GPU only", "Never use the NPU", mode == EnhanceMode.GPU) { mode = EnhanceMode.GPU; settings.enhance = mode }
    Choice("Off", "Show the picture as decoded", mode == EnhanceMode.OFF) { mode = EnhanceMode.OFF; settings.enhance = mode }
    var known by remember { mutableStateOf(settings.brain) }
    val brain = remember(known) { Brain().apply { load(known) } }
    Text("What the brain knows", style = MaterialTheme.typography.titleMedium)
    Text("Battery use for a 1080p video with 30 pictures a second at half brightness. Learned only on this phone, while it is not charging.", style = MaterialTheme.typography.bodyMedium)
    Plan.entries.forEach { p ->
        val n = brain.samples(p)
        Text("${p.label}: ${Math.round(brain.amps(p, Situation(1920, 1080, 30f, 0, 0.5f, 1f, false)) * 1000)} mA, " + if (n == 0) "estimate" else "$n measurements", style = MaterialTheme.typography.bodyMedium)
    }
    TextButton(enabled = known.isNotEmpty(), onClick = { settings.brain = ""; known = "" }) { Text("Start learning again") }
    if (events.isNotEmpty()) {
        Text("Latest decisions", style = MaterialTheme.typography.titleMedium)
        val now = remember { android.os.SystemClock.elapsedRealtime() }
        events.take(12).forEach { Text("${TimeText.clock(now - it.atMs)} ago   ${it.text}", style = MaterialTheme.typography.bodyMedium) }
    }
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
private fun Choice(title: String, detail: String, selected: Boolean, onSelect: () -> Unit) = ListItem(
    headlineContent = { Text(title) },
    supportingContent = { Text(detail) },
    leadingContent = { RadioButton(selected = selected, onClick = null) },
    modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
)

@Composable
private fun Toggle(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) = ListItem(
    headlineContent = { Text(title) },
    supportingContent = { Text(detail) },
    trailingContent = { Switch(checked = checked, onCheckedChange = onChange) },
)
