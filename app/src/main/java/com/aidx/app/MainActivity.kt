package com.aidx.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aidx.engine.Coverage
import com.aidx.engine.DecoderOrder
import com.aidx.engine.EnhanceMode
import com.aidx.engine.Processors
import dev.n2k02.updater.N2K02UpdateScreen
import dev.n2k02.updater.hasPendingUpdate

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
        recent.value = RecentVideos(this).load()
        LiveUpdater.onResume(this)
    }
}

internal enum class Screen(val title: String, val icon: ImageVector) {
    HOME("Home", Icons.Rounded.Movie),
    SETTINGS("Settings", Icons.Rounded.Settings),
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
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            store.save(store.find(uri.toString()) ?: RecentVideo(uri.toString(), PlayerActivity.displayName(context, uri)))
            context.startActivity(PlayerActivity.intent(context, uri))
        }
    }
    BackHandler(enabled = page != Screen.HOME) { page = if (page == Screen.SETTINGS) Screen.HOME else Screen.SETTINGS }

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
                    selected = page == Screen.HOME,
                    onClick = { page = Screen.HOME },
                    icon = { Icon(Icons.Rounded.Movie, null) },
                    label = { Text("Home") },
                )
                NavigationBarItem(
                    selected = page != Screen.HOME,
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
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (page) {
                Screen.HOME -> HomePage(
                    recent,
                    onOpen = { picker.launch(arrayOf("video/*")) },
                    onPlay = { context.startActivity(PlayerActivity.intent(context, Uri.parse(it.uri))) },
                    onRemove = { store.remove(it.uri); reload() },
                )
                Screen.SETTINGS -> {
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
    }
}

@Composable
private fun HomePage(recent: List<RecentVideo>, onOpen: () -> Unit, onPlay: (RecentVideo) -> Unit, onRemove: (RecentVideo) -> Unit) {
    Button(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Rounded.FolderOpen, null)
        Spacer(Modifier.width(8.dp))
        Text("Open video")
    }
    if (recent.isEmpty()) {
        Text("Videos you open appear here, ready to resume.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Text("Recent", style = MaterialTheme.typography.titleMedium)
    recent.forEach { video ->
        ListItem(
            headlineContent = { Text(video.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = { LinearProgressIndicator(progress = { video.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) },
            leadingContent = { Icon(Icons.Rounded.PlayCircle, null) },
            trailingContent = { IconButton(onClick = { onRemove(video) }) { Icon(Icons.Rounded.Close, "Remove ${video.title}") } },
            modifier = Modifier.clickable { onPlay(video) },
        )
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
private fun DecoderPage(settings: AppSettings) {
    var order by remember { mutableStateOf(settings.order) }
    var auto by remember { mutableStateOf(settings.autoSwitch) }
    var stats by remember { mutableStateOf(settings.showStats) }
    Choice("AIDX first", "AIDX decodes the formats it covers. Uses more battery than the phone's video chip.", order == DecoderOrder.AIDX_FIRST) {
        order = DecoderOrder.AIDX_FIRST; settings.order = order
    }
    Choice("Android first", "The phone's video chip decodes everything. Best for battery.", order == DecoderOrder.ANDROID_FIRST) {
        order = DecoderOrder.ANDROID_FIRST; settings.order = order
    }
    HorizontalDivider()
    Toggle("Switch when too slow", "Move to Android's decoder if AIDX drops too many frames", auto) { auto = it; settings.autoSwitch = it }
    Toggle("Live figures", "Show decoder, timing and dropped frames over the video", stats) { stats = it; settings.showStats = it }
}

@Composable
private fun ProcessorsPage(settings: AppSettings) {
    var mode by remember { mutableStateOf(settings.enhance) }
    val cores = Runtime.getRuntime().availableProcessors()
    ListItem(headlineContent = { Text("CPU") }, supportingContent = { Text("Decoding on ${Processors.decoderThreads(cores)} of $cores cores") })
    ListItem(headlineContent = { Text("GPU") }, supportingContent = { Text("Colour conversion and scaling") })
    ListItem(headlineContent = { Text("NPU") }, supportingContent = { Text(Processors.npuName.ifEmpty { "Not offered to apps by this phone" }) })
    HorizontalDivider()
    Text("Picture sharpening", style = MaterialTheme.typography.titleMedium)
    Choice("Automatic", "NPU while it keeps up with the video, otherwise GPU", mode == EnhanceMode.AUTO) { mode = EnhanceMode.AUTO; settings.enhance = mode }
    Choice("GPU only", "Never use the NPU", mode == EnhanceMode.GPU) { mode = EnhanceMode.GPU; settings.enhance = mode }
    Choice("Off", "Show the picture exactly as decoded", mode == EnhanceMode.OFF) { mode = EnhanceMode.OFF; settings.enhance = mode }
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
