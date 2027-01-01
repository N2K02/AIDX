@file:OptIn(ExperimentalMaterial3Api::class)

package com.aidx.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.n2k02.theme.N2K02SettingsGroup
import dev.n2k02.theme.N2K02SettingsRow
import dev.n2k02.theme.N2K02SettingsToggleRow
import dev.n2k02.theme.N2K02SettingsDivider
import dev.n2k02.theme.N2K02DashboardPanel
import dev.n2k02.theme.N2K02DashboardStatusChip
import dev.n2k02.theme.N2K02DashboardTone
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun Toggle(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) =
    N2K02SettingsToggleRow(title = title, subtitle = detail, checked = checked, onCheckedChange = onChange)

@Composable
private fun Choice(title: String, labels: List<String>, selected: Int, onPick: (Int) -> Unit) = Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
    Text(title, style = MaterialTheme.typography.bodyLarge)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, l -> FilterChip(selected = i == selected, onClick = { onPick(i) }, label = { Text(l) }) }
    }
}

@Composable
internal fun PlaybackPage(settings: AppSettings) {
    var pip by remember { mutableStateOf(settings.pip) }
    var background by remember { mutableStateOf(settings.background) }
    var next by remember { mutableStateOf(settings.autoNext) }
    var resume by remember { mutableStateOf(settings.resume) }
    var mobile by remember { mutableStateOf(settings.askMobile) }
    var speed by remember { mutableStateOf(settings.keepSpeed) }
    var headset by remember { mutableStateOf(settings.headsetResume) }
    var turn by remember { mutableStateOf(settings.turn) }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { /* sound continues either way */ }
    N2K02SettingsGroup("Leaving the app") {
        Toggle("Picture in picture", "Keep the video in a small window when you leave the app", pip) { pip = it; settings.pip = it }
        N2K02SettingsDivider()
        Toggle("Background sound", "Keep playing sound when the video is not visible", background) {
            background = it; settings.background = it
            if (it && Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    N2K02SettingsGroup("Playback continuity") {
        Toggle("Play next", "Continue with the next video in the list", next) { next = it; settings.autoNext = it }
        N2K02SettingsDivider()
        Toggle("Continue where you stopped", "", resume) { resume = it; settings.resume = it }
        N2K02SettingsDivider()
        Toggle("Keep the speed", "The next video plays at the speed you chose last", speed) { speed = it; settings.keepSpeed = it }
        N2K02SettingsDivider()
        Toggle("Headphones back in", "Continue when headphones return after they were unplugged", headset) { headset = it; settings.headsetResume = it }
    }
    N2K02SettingsGroup("Screen & data") {
        Toggle("Ask before using mobile data", "For videos from the internet", mobile) { mobile = it; settings.askMobile = it }
        N2K02SettingsDivider()
        Choice("Screen", Turn.entries.map { it.label }, turn.ordinal) { turn = Turn.entries[it]; settings.turn = turn }
    }

}

@Composable
internal fun ControlsPage(settings: AppSettings) {
    var seek by remember { mutableStateOf(settings.swipeSeek) }
    var volume by remember { mutableStateOf(settings.swipeVolume) }
    var light by remember { mutableStateOf(settings.swipeBrightness) }
    var keep by remember { mutableStateOf(settings.keepBrightness) }
    var tap by remember { mutableStateOf(settings.tapSkip) }
    var pinch by remember { mutableStateOf(settings.pinch) }
    var hold by remember { mutableFloatStateOf(settings.holdSpeed) }
    var skip by remember { mutableFloatStateOf(settings.skipSeconds) }
    var hide by remember { mutableFloatStateOf(settings.hideSeconds) }
    N2K02SettingsGroup("Gestures") {
        Toggle("Swipe sideways", "Moves through the video", seek) { seek = it; settings.swipeSeek = it }
        N2K02SettingsDivider()
        Toggle("Swipe on the right", "Changes the volume. A second swipe at full volume makes it louder still", volume) { volume = it; settings.swipeVolume = it }
        N2K02SettingsDivider()
        Toggle("Swipe on the left", "Changes the brightness", light) { light = it; settings.swipeBrightness = it }
        N2K02SettingsDivider()
        Toggle("Remember the brightness", "", keep) { keep = it; settings.keepBrightness = it; if (!it) settings.brightness = -1f }
        N2K02SettingsDivider()
        Toggle("Double-tap the sides", "Skips. Without it, a double tap plays or pauses everywhere", tap) { tap = it; settings.tapSkip = it }
        N2K02SettingsDivider()
        Toggle("Two fingers", "Zoom into the picture", pinch) { pinch = it; settings.pinch = it }
    }
    N2K02SettingsGroup("Timing") {
        val skips = listOf(5f, 10f, 15f, 30f, 60f)
        Choice("Skip by", skips.map { "${it.toInt()} s" }, skips.indexOf(skip)) { skip = skips[it]; settings.skipSeconds = skip }
        val speeds = listOf(1.5f, 2f, 3f, 4f)
        N2K02SettingsDivider()
        Choice("Speed while you hold the picture", speeds.map { "$it×".replace(".0", "") }, speeds.indexOf(hold)) { hold = speeds[it]; settings.holdSpeed = hold }
        val times = listOf(2f, 3.5f, 6f, 10f)
        N2K02SettingsDivider()
        Choice("Hide the buttons after", times.map { "$it s".replace(".0", "") }, times.indexOf(hide)) { hide = times[it]; settings.hideSeconds = hide }
    }

}

@Composable
internal fun LanguagePage(settings: AppSettings) {
    val context = LocalContext.current
    var sound by remember { mutableStateOf(settings.audioLanguage) }
    var text by remember { mutableStateOf(settings.textLanguage) }
    var letters by remember { mutableStateOf(settings.textLetters) }
    var find by remember { mutableStateOf(settings.findSubtitles) }
    var folders by remember { mutableStateOf(settings.subtitleFolders) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            folders = folders + uri.toString(); settings.subtitleFolders = folders
        }
    }
    N2K02SettingsGroup("Preferred languages") {
        Choice("Sound", Languages.all.map { it.second }, Languages.all.indexOfFirst { it.first == sound }) { sound = Languages.all[it].first; settings.audioLanguage = sound }
        N2K02SettingsDivider()
        Choice("Subtitles", Languages.all.map { it.second }, Languages.all.indexOfFirst { it.first == text }) { text = Languages.all[it].first; settings.textLanguage = text }
    }
    N2K02SettingsGroup("Subtitle files") {
        Toggle("Find subtitle files", "Opens a file with the video's name by itself: beside videos in shared folders, and in the folders below for videos on this phone", find) { find = it; settings.findSubtitles = it }
        folders.forEach { f ->
            N2K02SettingsDivider()
            val name = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(f)).substringAfter(':').ifEmpty { "Storage" } }.getOrDefault("Folder")
            ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                headlineContent = { Text(name) }, leadingContent = { Icon(Icons.Rounded.Folder, null) },
                trailingContent = { IconButton(onClick = {
                    runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(f), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    folders = folders - f; settings.subtitleFolders = folders
                }) { Icon(Icons.Rounded.Close, "Remove $name") } },
            )
        }
        OutlinedButton(onClick = { pick.launch(null) }, modifier = Modifier.padding(horizontal = 16.dp)) { Text("Add a folder") }
        Choice("Letters in old subtitle files", SubtitleLetters.choices.map { it.second }, SubtitleLetters.choices.indexOfFirst { it.first == letters }) { letters = SubtitleLetters.choices[it].first; settings.textLetters = letters }
    }

}

@Composable
internal fun LibraryPage(settings: AppSettings, recent: List<RecentVideo>, reload: () -> Unit) {
    val context = LocalContext.current
    val recents = remember(context) { RecentVideos(context) }
    var history by remember { mutableStateOf(settings.history) }
    var incognito by remember { mutableStateOf(Incognito.on) }
    var hidden by remember { mutableStateOf(settings.hiddenFolders) }
    var clearing by remember { mutableStateOf(false) }
    val folders by produceState(emptyList<String>()) {
        value = withContext(Dispatchers.IO) { VideoLibrary(context).let { l -> if (l.allowed()) runCatching { LibraryRules.folders(l.load()) }.getOrDefault(emptyList()) else emptyList() } }
    }
    N2K02SettingsGroup("Privacy") {
        Toggle("Remember what was watched", "Keeps the list below and the place where you stopped", history) { history = it; settings.history = it }
        N2K02SettingsDivider()
        Toggle("Incognito", "Remembers nothing until AIDX is closed", incognito) { incognito = it; Incognito.on = it }
    }
    if (folders.isNotEmpty()) N2K02SettingsGroup("Folders shown") {
        folders.forEachIndexed { index, f ->
            if (index > 0) N2K02SettingsDivider()
            ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent), headlineContent = { Text(f) }, trailingContent = {
                Checkbox(checked = f !in hidden, onCheckedChange = { on -> hidden = if (on) hidden - f else hidden + f; settings.hiddenFolders = hidden })
            })
        }
    }
    if (recent.isEmpty()) return
    N2K02SettingsGroup {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("History", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { clearing = true }) { Text("Clear") }
        }
        recent.take(100).forEachIndexed { index, v ->
            if (index > 0) N2K02SettingsDivider()
            ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                headlineContent = { Text(v.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                supportingContent = if (v.durationMs > 0) ({ Text("${TimeText.clock(v.positionMs)} of ${TimeText.clock(v.durationMs)}") }) else null,
                trailingContent = { IconButton(onClick = { recents.remove(v.uri); reload() }) { Icon(Icons.Rounded.Close, "Remove ${v.title}") } },
                modifier = Modifier.clickable { PlayQueue.set(listOf(v)); context.startActivity(PlayerActivity.intent(context, Uri.parse(v.uri))) },
            )
        }
    }
    if (clearing) AlertDialog(
        onDismissRequest = { clearing = false }, title = { Text("Clear the history?") }, text = { Text("AIDX forgets which videos were played and where they stopped. The videos stay.") },
        confirmButton = { TextButton(onClick = { clearing = false; recents.clear(); Marks(context).clearWatched(); reload() }) { Text("Clear") } },
        dismissButton = { TextButton(onClick = { clearing = false }) { Text("Cancel") } },
    )
}

@Composable
internal fun ParentalPage() {
    val context = LocalContext.current
    val guard = remember(context) { Guard(context) }
    var on by remember { mutableStateOf(guard.on) }
    var setting by remember { mutableStateOf(false) }
    N2K02DashboardPanel(Modifier.fillMaxWidth()) {
        Text("A PIN protects the settings, links and network folders, the private folder, and renaming or deleting videos. AIDX asks once and locks again when you are done.", Modifier.padding(horizontal = 16.dp))
        if (!on) Button(onClick = { setting = true }, modifier = Modifier.padding(horizontal = 16.dp)) { Text("Set a PIN") }
        else Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { setting = true }) { Text("Change PIN") }
            OutlinedButton(onClick = { guard.clear(); on = false }) { Text("Remove PIN") }
        }
        Text("A forgotten PIN can only be removed by clearing AIDX's data in Android, which also deletes the videos in the private folder.", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (setting) {
        var pin by remember { mutableStateOf("") }
        var again by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { setting = false }, title = { Text("New PIN") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { PinField("4 to 8 digits", pin) { pin = it }; PinField("Once more", again) { again = it } } },
            confirmButton = { TextButton(enabled = PinRules.valid(pin) && pin == again, onClick = { guard.set(pin); on = true; setting = false }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { setting = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PinField(label: String, value: String, change: (String) -> Unit) = OutlinedTextField(
    value, { t -> if (t.length <= 8 && t.all { it in '0'..'9' }) change(t) }, singleLine = true, label = { Text(label) },
    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
)

/** Asks for the parental PIN and then does what was wanted. */
@Composable
internal fun PinDialog(guard: Guard, onDismiss: () -> Unit, onOpen: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var wait by remember { mutableLongStateOf(guard.waitMs()) }
    LaunchedEffect(note) { while (guard.waitMs() > 0) { wait = guard.waitMs(); delay(500) }; wait = 0 }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("Parental PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PinField("PIN", pin) { pin = it }
                if (wait > 0) Text("Try again in ${wait / 1000 + 1} s", color = MaterialTheme.colorScheme.error)
                else if (note.isNotEmpty()) Text(note, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = PinRules.valid(pin) && wait == 0L && !busy, onClick = {
                busy = true
                scope.launch {
                    val ok = withContext(Dispatchers.Default) { guard.open(pin) }
                    busy = false; pin = ""
                    if (ok) onOpen() else note = "That PIN is not right" + " ".repeat(note.length % 2)
                }
            }) { Text("Open") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun RemotePage(settings: AppSettings) {
    val context = LocalContext.current
    var on by remember { mutableStateOf(settings.remote) }
    var code by remember { mutableStateOf("") }
    var paired by remember { mutableIntStateOf(0) }
    fun start() { on = true; settings.remote = true; Remote.refresh(context) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) start() }
    LaunchedEffect(on) { while (on) { Remote.refresh(context); code = Remote.code; paired = Remote.paired; delay(2000) } }
    N2K02SettingsGroup {
        Toggle("Remote control", "Choose and control videos from the browser of a computer, tablet or another phone on the same Wi-Fi", on) {
            if (!it) { on = false; Remote.off(context) } else if (LocalNetwork.needed(context)) ask.launch(LocalNetwork.PERMISSION) else start()
        }
    }
    if (!on) return
    if (Remote.problem.isNotEmpty()) Text(Remote.problem, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
    if (Remote.address.isEmpty()) return
    N2K02DashboardPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Open this address in the browser")
            SelectionContainer { Text(Remote.address, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary) }
            Text("and type this code")
            Text(code, style = MaterialTheme.typography.displaySmall)
            if (paired > 0) Text(if (paired == 1) "1 browser connected" else "$paired browsers connected")
        }
    }
    Text("AIDX has to be on the screen to choose a video; one that plays can be controlled in the background too. The connection is not encrypted, so use it only in a Wi-Fi you trust. Switching it off disconnects every browser.", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun AppPage(reload: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(Backup.write(context).toByteArray()) } }.isSuccess }
            say(if (ok) "Backup saved" else "The backup could not be saved")
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { Backup.restore(context, Reading.text(context, uri, 8_000_000)) }.getOrDefault(false) }
            say(if (ok) "Settings restored" else "This is not an AIDX backup")
            if (ok) reload()
        }
    }
    N2K02SettingsGroup("Backup") {
        Text("Settings, history, bookmarks, favourites and playlists. Passwords, keys and the parental PIN are never included.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(16.dp))
        N2K02SettingsDivider()
        N2K02SettingsRow(title = "Save", subtitle = "Export an AIDX backup file", icon = Icons.Rounded.Save,
            onClick = { save.launch("AIDX-backup.txt") })
        N2K02SettingsDivider()
        N2K02SettingsRow(title = "Restore", subtitle = "Read your saved AIDX backup file", icon = Icons.Rounded.Restore,
            onClick = { load.launch(arrayOf("text/plain", "application/octet-stream")) })
    }
    N2K02SettingsGroup("Permissions") {
        permissions(context).forEachIndexed { index, (name, why, given) ->
            if (index > 0) N2K02SettingsDivider()
            N2K02SettingsRow(title = name, subtitle = why,
                onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) },
                trailing = { N2K02DashboardStatusChip(if (given) "Allowed" else "Not allowed",
                    if (given) N2K02DashboardTone.GOOD else N2K02DashboardTone.NEUTRAL, compact = true) })
        }
    }
}

private fun permissions(context: Context): List<Triple<String, String, Boolean>> {
    fun has(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    return listOfNotNull(
        Triple("Videos", "Shows the videos on this phone", VideoLibrary(context).allowed()),
        Triple("Music", "Shows music here and in Android Auto", MusicLibrary(context).allowed()),
        if (Build.VERSION.SDK_INT >= 33) Triple("Notifications", "Buttons while only the sound plays", has(Manifest.permission.POST_NOTIFICATIONS)) else null,
        if (Build.VERSION.SDK_INT >= 37) Triple("Devices at home", "Shared folders, media servers, casting and the remote control", !LocalNetwork.needed(context)) else null,
        Triple("Install updates", "Installs new versions of AIDX", context.packageManager.canRequestPackageInstalls()),
    )
}

/** Reads short text files the user picked. */
internal object Reading {
    fun text(context: Context, uri: Uri, most: Int): String = checkNotNull(context.contentResolver.openInputStream(uri)).use { s ->
        val out = java.io.ByteArrayOutputStream(); val b = ByteArray(16 * 1024)
        while (true) { val n = s.read(b); if (n < 0) break; out.write(b, 0, n); require(out.size() <= most) { "The file is too long" } }
        SubtitleLetters.decode(out.toByteArray(), "", "en")
    }
}

@Composable
internal fun StreamingPage(settings: AppSettings) {
    var mode by remember { mutableStateOf(settings.networkMode) }
    var cache by remember { mutableStateOf(settings.rangeCache) }
    var prefetch by remember { mutableStateOf(settings.segmentPrefetch) }
    var boost by remember { mutableStateOf(settings.networkBoost) }
    N2K02SettingsGroup("Network selection") {
        Choice("Playback network", PlaybackNetworkMode.entries.map { it.label }, mode.ordinal) {
            mode = PlaybackNetworkMode.entries[it]; settings.networkMode = mode
        }
        Text("Wi-Fi only and Mobile only restrict HTTP(S) media requests to the selected network. No automatic fallback to another network. Reopen playback after changing mode.", modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
        N2K02SettingsDivider()
        Toggle("Wi-Fi + mobile boost", "Supported HTTPS ranged videos while the player is visible. Intelligent uses measured routes; Turbo can request more aggressively. Extra mobile payload limit 1 GB/day, 5 GB/month. Ask-before-mobile, VPN, proxy, roaming, data/power saver and heat disable boost.", boost) { boost = it; settings.networkBoost = it }
    }
    N2K02SettingsGroup("Caching") {
        Toggle("Reusable video ranges", "Stores up to 128 MiB of validated public HTTPS video ranges. Disabled in incognito and strict transport modes.", cache) { cache = it; settings.rangeCache = it }
        N2K02SettingsDivider()
        Toggle("Parallel HLS/DASH prefetch (experimental)", "Prefetches clear, fixed-rendition on-demand streams over validated unmetered Wi-Fi; uses a separate 64 MiB cache. No live, DRM or private playback.", prefetch) { prefetch = it; settings.segmentPrefetch = it }
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    N2K02DashboardPanel(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { scope.launch { withContext(Dispatchers.IO) { PlaybackRangeCache.clear(context); AdaptiveSegmentCache.clear() } } }, modifier = Modifier.padding(horizontal = 16.dp)) { Text("Clear video cache") }
        Text("Interrupted offline saves can resume when you save the same unchanged video again. One private partial file set, up to 1 GiB.", modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { scope.launch {
            val cleared = withContext(Dispatchers.IO) { OfflineVideo.discard(context) }
            Toast.makeText(context, if(cleared) "Partial download cleared" else "Stop the active download first", Toast.LENGTH_SHORT).show()
        } }, modifier = Modifier.padding(horizontal = 16.dp)) { Text("Discard partial download") }
    }
}
