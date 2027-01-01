@file:OptIn(ExperimentalMaterial3Api::class)

package com.aidx.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aidx.engine.ColourHelp
import com.aidx.engine.PictureLook
import com.aidx.engine.PicturePreset

@Composable
internal fun QueueSheet(ui: PlayerUi, actions: PlayerActions) = ModalBottomSheet(onDismissRequest = { ui.panel = Panel.NONE }) {
    var naming by remember { mutableStateOf(false) }
    Text("Up next", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = ui.shuffle, onClick = { actions.shuffle(!ui.shuffle) }, label = { Text("Shuffle") }, leadingIcon = { Icon(Icons.Rounded.Shuffle, null) })
        FilterChip(selected = ui.repeatAll, onClick = { actions.repeatAll(!ui.repeatAll) }, label = { Text("Repeat all") }, leadingIcon = { Icon(Icons.Rounded.Repeat, null) })
        FilterChip(selected = ui.repeatOne, onClick = { actions.repeatOne(!ui.repeatOne) }, label = { Text("Repeat one") }, leadingIcon = { Icon(Icons.Rounded.RepeatOne, null) })
        AssistChip(onClick = { naming = true }, label = { Text("Save as playlist") }, leadingIcon = { Icon(Icons.Rounded.Save, null) })
    }
    if (naming) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { naming = false }, title = { Text("Save as playlist") }, text = { OutlinedTextField(name, { name = it.take(60) }, singleLine = true, label = { Text("Name") }) },
            confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { naming = false; actions.keepQueue(name.trim()) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { naming = false }) { Text("Cancel") } },
        )
    }
    LazyColumn(contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
        itemsIndexed(ui.queue) { i, v ->
            ListItem(
                headlineContent = { Text(v.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                leadingContent = { if (i == ui.index) Icon(Icons.Rounded.GraphicEq, "Playing now", tint = MaterialTheme.colorScheme.primary) else Text("${i + 1}") },
                modifier = Modifier.clickable { ui.panel = Panel.NONE; actions.playItem(i) },
            )
        }
    }
}

/** Pictures of the scenes AIDX found, with the first words when automatic subtitles know them. */
@Composable
private fun SceneRow(s: Scene, now: Boolean, words: String, go: () -> Unit) = ListItem(
    headlineContent = { Text(TimeText.clock(s.atMs), color = if (now) MaterialTheme.colorScheme.primary else Color.Unspecified) },
    supportingContent = if (words.isEmpty()) null else ({ Text(words, maxLines = 2, overflow = TextOverflow.Ellipsis) }),
    leadingContent = {
        Box(Modifier.size(112.dp, 63.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
            s.picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
    },
    modifier = Modifier.clickable(onClick = go),
)

@Composable
internal fun SceneSheet(ui: PlayerUi, actions: PlayerActions) = ModalBottomSheet(onDismissRequest = { ui.panel = Panel.NONE }) {
    Text("Scenes", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
    if (ui.scenesNote.isNotEmpty()) Text(ui.scenesNote, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    val current = ui.scenes.indexOfLast { it.atMs <= ui.positionMs }
    LazyColumn(contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
        itemsIndexed(ui.scenes) { i, s -> SceneRow(s, i == current, remember(s) { actions.sceneWords(s.atMs) }) { ui.panel = Panel.NONE; actions.seek(s.atMs) } }
    }
}

internal const val PLAYER_SETTINGS_HOME = -1
internal val playerSettingPages = listOf("Playback", "Sound", "Subtitles", "Picture", "Cast", "Tools")
internal fun playerSettingsTitle(page: Int): String = playerSettingPages.getOrNull(page) ?: "Player settings"

@Composable
internal fun MoreSheet(ui: PlayerUi, actions: PlayerActions) = ModalBottomSheet(
    onDismissRequest = { ui.panel = Panel.NONE },
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
) {
    val page = ui.moreTab
    val inPage = page in playerSettingPages.indices
    androidx.activity.compose.BackHandler(enabled = inPage) { ui.moreTab = PLAYER_SETTINGS_HOME }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (inPage) IconButton(onClick = { ui.moreTab = PLAYER_SETTINGS_HOME }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to player settings") }
            Text(playerSettingsTitle(page), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            IconButton(onClick = { ui.panel = Panel.NONE }) { Icon(Icons.Rounded.Close, "Close player settings") }
        }
        key(page) {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (page) {
                    0 -> PlayTab(ui, actions)
                    1 -> SoundTab(ui, actions)
                    2 -> SubtitleTab(ui, actions)
                    3 -> PictureTab(ui, actions)
                    4 -> CastTab(ui, actions)
                    5 -> ToolsTab(ui, actions)
                    else -> {
                        PlayerMenuRow(Icons.Rounded.Speed, "Playback", "Speed, repeat, sleep timer and bookmarks") { ui.moreTab = 0 }
                        PlayerMenuRow(Icons.Rounded.Equalizer, "Sound", "Audio tracks, equalizer and voice enhancement") { ui.moreTab = 1 }
                        PlayerMenuRow(Icons.Rounded.Subtitles, "Subtitles", "AI subtitles, languages and appearance") { ui.moreTab = 2 }
                        PlayerMenuRow(Icons.Rounded.Tune, "Picture", "Aspect ratio, enhancement and colours") { ui.moreTab = 3 }
                        PlayerMenuRow(Icons.Rounded.Cast, "Cast", "Play on your television") { ui.moreTab = 4 }
                        PlayerMenuRow(Icons.Rounded.Build, "Tools", "Scenes, rotation, frame controls and diagnostics") { ui.moreTab = 5 }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun PlayerMenuRow(icon: ImageVector, title: String, detail: String, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurface)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ChevronRight, null)
        }
    }
}

@Composable
private fun ToolsTab(ui: PlayerUi, actions: PlayerActions) {
    fun run(action: () -> Unit) { ui.panel = Panel.NONE; ui.touch(); action() }
    PlayerMenuRow(Icons.Rounded.Movie, "Scenes", "Find a moment in the video") { run(actions::scenes) }
    PlayerMenuRow(Icons.Rounded.Hearing, "What did they say?", "Recall recent dialogue") { run(actions::recall) }
    PlayerMenuRow(Icons.Rounded.ScreenRotation, "Rotate", "Change screen orientation") { run(actions::rotate) }
    PlayerMenuRow(Icons.Rounded.Lock, "Lock", "Prevent accidental taps") { run { actions.lock(true) } }
    if (ui.queue.size > 1) {
        PlayerMenuRow(Icons.Rounded.SkipPrevious, "Previous video", "") { run(actions::previous) }
        PlayerMenuRow(Icons.Rounded.SkipNext, "Next video", "") { run(actions::next) }
    }
    if (!ui.playing && !ui.casting) {
        PlayerMenuRow(Icons.Rounded.ChevronLeft, "Previous frame", "") { run { actions.frame(false) } }
        PlayerMenuRow(Icons.Rounded.ChevronRight, "Next frame", "") { run { actions.frame(true) } }
    }
    Switcher("Live figures", "Show playback diagnostics", ui.showStats) { actions.stats(it) }
}

@Composable
private fun Folded(title: String, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().clickable { open = !open }.heightIn(min = 56.dp).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, if (open) "Collapse $title" else "Expand $title")
            }
            if (open) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
        }
    }
}

@Composable
private fun PlayTab(ui: PlayerUi, actions: PlayerActions) {
    var clock by remember { mutableStateOf(false) }
    Switcher("Brain", "Improves picture, sound and subtitles by itself, and takes back what does not help. What you change yourself stays. Off: the video as it is.", ui.brainOn, actions::brain)
    if (ui.brainOn) ui.decisions.take(4).forEach { Text(PlaybackText.decision(it), style = MaterialTheme.typography.bodyMedium) }
    if (ui.batteryText.isNotEmpty()) Text("Battery: ${ui.batteryText}", style = MaterialTheme.typography.bodyMedium)
    Text("Speed %.2f×".format(ui.speed), style = MaterialTheme.typography.titleMedium)
    Slider(ui.speed, { actions.speed(Math.round(it * 20) / 20f) }, valueRange = 0.25f..4f)
    val times = listOf(0, 15, 30, 45, 60)
    Chips(
        "Sleep timer" + (ui.sleepLeft?.let { " · $it min left" } ?: ""), times.map { if (it == 0) "Off" else "$it min" } + "End of video",
        if (ui.stopAtEnd) times.size else if (ui.sleepLeft == null) 0 else -1,
    ) { if (it == times.size) actions.stopAtEnd(true) else { actions.stopAtEnd(false); actions.sleep(times[it]) } }
    if (ui.bookmarks.isNotEmpty()) {
        Text("Bookmarks", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ui.bookmarks.forEach { at ->
                InputChip(
                    selected = false, onClick = { actions.seek(at) }, label = { Text(TimeText.clock(at)) },
                    trailingIcon = { IconButton(onClick = { actions.removeBookmark(at) }, modifier = Modifier.size(24.dp)) { Icon(Icons.Rounded.Close, "Remove ${TimeText.clock(at)}") } },
                )
            }
        }
    }
    OutlinedButton(onClick = actions::bookmark) { Text("Set a bookmark here") }
    Folded("Repeat, timing & offline") {
        if (ui.offlineAvailable || ui.offlineProgress != null) {
            if (ui.offlineProgress == null) OutlinedButton(onClick = actions::saveOffline) { Text("Save video for offline playback") }
            else { Text("Saving video: ${ui.offlineProgress}%"); OutlinedButton(onClick = actions::cancelOffline) { Text("Cancel save") } }
        }
        Switcher("Repeat this video", "", ui.repeatOne, actions::repeatOne)
        OutlinedButton(onClick = actions::pressAb) { Text("A-B repeat: ${ui.abLabel}") }
        Jump(actions::seek)
        Text("Finish by a set time", style = MaterialTheme.typography.titleMedium)
        Text("Speeds up only the parts without dialogue when automatic subtitles are on. Otherwise the whole video plays a little faster.", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { clock = true }) { Text(if (ui.finishText.isEmpty()) "Choose time" else "Change time") }
            if (ui.finishText.isNotEmpty()) { TextButton(onClick = actions::cancelFinish) { Text("Cancel") }; Text(ui.finishText) }
        }
        if (clock) {
            val now = remember { java.util.Calendar.getInstance() }
            val state = rememberTimePickerState(now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE))
            AlertDialog(
                onDismissRequest = { clock = false }, title = { Text("Finish by") }, text = { TimeInput(state) },
                confirmButton = { TextButton(onClick = { clock = false; actions.finishAt(state.hour, state.minute) }) { Text("Set") } },
                dismissButton = { TextButton(onClick = { clock = false }) { Text("Cancel") } },
            )
        }
    }
}

@Composable
private fun SoundTab(ui: PlayerUi, actions: PlayerActions) {
    if (ui.audioTracks.size > 1) Chips("Audio track", ui.audioTracks.map { it.label }, ui.audioTracks.indexOfFirst { it.selected }) { actions.audioTrack(ui.audioTracks[it]) }
    Switcher("Immersive sound", "Places the film around you on headphones, wider on the phone's speakers", ui.immersive, actions::immersive)
    Switcher("Clearer voices", "A voice AI lifts talk out of music and noise. It already helps a little by itself where talk is hard to hear", ui.clearVoices, actions::clearVoices)
    if (!ui.music) Switcher("Only the sound", "Rests the picture and goes on when you leave the app", ui.soundOnly, actions::soundOnly)
    Folded("Equalizer, boost & delay") {
        if (ui.presets.isNotEmpty()) {
            Chips("Equalizer", listOf("Off", "Own") + ui.presets, when (ui.preset) { -1 -> 0; AudioEffects.OWN -> 1; else -> ui.preset + 2 }) { actions.preset(when (it) { 0 -> -1; 1 -> AudioEffects.OWN; else -> it - 2 }) }
            if (ui.preset == AudioEffects.OWN) ui.bands.forEachIndexed { i, hz ->
                val level = ui.bandLevels.getOrElse(i) { 0 }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(Bands.name(hz), Modifier.width(72.dp), style = MaterialTheme.typography.bodyMedium)
                    Slider(level / 10f, { actions.band(i, Math.round(it * 10)) }, Modifier.weight(1f), valueRange = -15f..15f)
                    Text("%+.0f dB".format(level / 10f), Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (ui.canBoost) {
            Text("Volume boost +${ui.boost}%", style = MaterialTheme.typography.titleMedium)
            Slider(ui.boost.toFloat(), { actions.boost(it.toInt()) }, valueRange = 0f..AudioEffects.MAX_BOOST.toFloat())
        }
        Stepper("Audio delay", ui.audioDelay, actions::audioDelay)
    }
}

@Composable
private fun SubtitleTab(ui: PlayerUi, actions: PlayerActions) {
    if (ui.speechCapable) {
        Switcher("Automatic subtitles", "Listens to the sound on this phone. Nothing is uploaded.", ui.speechOn, actions::speech)
        Folded("Recognition") { Chips("Quality", SpeechModel.entries.map { "${it.label} · ${it.megabytes} MB" }, ui.model.ordinal) { actions.model(SpeechModel.entries[it]) } }
        if (ui.model !in ui.modelsReady) {
            val p = ui.download
            if (p == null) Button(onClick = actions::downloadModel) { Text("Download ${ui.model.megabytes} MB once") }
            else { Text("Downloading $p%"); LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth()) }
        }
        Switcher("Translate to English", "", ui.translate, actions::translate)
        if (ui.speechNote.isNotEmpty()) Text(ui.speechNote, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (ui.speechOn) {
            var words by remember { mutableStateOf("") }
            OutlinedTextField(words, { words = it; actions.findSpoken(it) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Find something they said") }, leadingIcon = { Icon(Icons.Rounded.Search, null) })
            ui.found.take(8).forEach { l ->
                ListItem(
                    headlineContent = { Text(l.text, maxLines = 2) }, leadingContent = { Text(TimeText.clock(l.startMs)) },
                    modifier = Modifier.clickable { ui.panel = Panel.NONE; actions.seek(l.startMs) },
                )
            }
            OutlinedButton(onClick = actions::exportSpoken) { Text("Save as SRT file") }
        }
        HorizontalDivider()
    } else Text("Automatic subtitles need a newer processor than this phone has.")
    if (ui.textTracks.isNotEmpty()) Chips("Subtitles in this video", listOf("Off") + ui.textTracks.map { it.label }, ui.textTracks.indexOfFirst { it.selected } + 1) { actions.textTrack(ui.textTracks.getOrNull(it - 1)) }
    OutlinedButton(onClick = { ui.panel = Panel.NONE; actions.addSubtitle() }) { Text("Add subtitle file") }
    OnlineSearch(ui, actions)
    val sizes = listOf(75, 100, 130, 170)
    Chips("Size", listOf("Small", "Normal", "Large", "Largest"), sizes.indexOf(ui.subtitlePercent)) { actions.subtitlePercent(sizes[it]) }
    Stepper("Delay", ui.subtitleDelay, actions::subtitleDelay)
    Folded("Look") {
        val s = ui.subtitleStyle
        Chips("Colour", SubtitleStyle.colours.map { it.first }, s.colour) { actions.subtitleStyle(s.copy(colour = it)) }
        Chips("Background", SubtitleStyle.backs.map { it.first }, s.back) { actions.subtitleStyle(s.copy(back = it)) }
        Chips("Edge", SubtitleStyle.edges, s.edge) { actions.subtitleStyle(s.copy(edge = it)) }
        Switcher("Bold", "", s.bold) { actions.subtitleStyle(s.copy(bold = it)) }
    }
}

@Composable
private fun OnlineSearch(ui: PlayerUi, actions: PlayerActions) {
    var asking by remember { mutableStateOf(false) }
    var known by remember { mutableStateOf(actions.hasSubtitleKey) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { if (known) actions.searchSubtitles() else asking = true }) { Text("Search online") }
        if (known) TextButton(onClick = { asking = true }) { Text("Change key") }
    }
    if (ui.onlineNote.isNotEmpty()) Text(ui.onlineNote, color = MaterialTheme.colorScheme.onSurfaceVariant)
    ui.online.forEach { s ->
        ListItem(
            headlineContent = { Text(s.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }, leadingContent = { Text(s.language.uppercase()) },
            supportingContent = { Text(listOfNotNull("made for this file".takeIf { s.exact }, "machine translation".takeIf { s.machine }, "for hard of hearing".takeIf { s.hearing }, "${s.downloads} downloads").joinToString(" · ")) },
            modifier = Modifier.clickable { actions.takeSubtitle(s) },
        )
    }
    if (asking) {
        var key by remember { mutableStateOf("") }
        val browser = LocalUriHandler.current
        AlertDialog(
            onDismissRequest = { asking = false }, title = { Text("OpenSubtitles key") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Searching needs your own free key from OpenSubtitles.com. AIDX sends the title and a fingerprint of the file, only when you search. The key is stored encrypted on this phone.")
                    TextButton(onClick = { browser.openUri("https://www.opensubtitles.com/en/consumers") }) { Text("Get a free key") }
                    OutlinedTextField(key, { key = it.trim() }, singleLine = true, label = { Text("Key") }, visualTransformation = PasswordVisualTransformation())
                }
            },
            confirmButton = { TextButton(enabled = key.isNotEmpty(), onClick = { actions.subtitleKey(key); known = true; asking = false; actions.searchSubtitles() }) { Text("Save and search") } },
            dismissButton = { if (known) TextButton(onClick = { actions.subtitleKey(""); known = false; asking = false }) { Text("Remove key") } else TextButton(onClick = { asking = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PictureTab(ui: PlayerUi, actions: PlayerActions) {
    if (!ui.picture) Text("Android shows this video directly, for example because it is HDR or protected. Colours cannot be changed.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    val look = ui.look
    Text("Videos play in their own colours until you change something here; your choice then stays. AI makes them cleaner and sharper without touching the colours.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    Switcher(REPAIR, "For old, foggy or washed-out videos. Stays on for the next videos until you switch it off", look.automatic) { actions.look(look.copy(automatic = it)) }
    Switcher("Compare", "Left half original, right half improved", ui.compare, actions::compare)
    if (ui.cropped) OutlinedButton(onClick = actions::showBars) { Text("Show the black bars again") }
    Chips("Shape", Aspect.entries.map { it.label }, ui.aspect.ordinal) { actions.aspect(Aspect.entries[it]) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { ui.panel = Panel.NONE; actions.screenshot() }) { Text("Save picture") }
    }
    Folded("Adjust colours by hand") {
        Chips("Colour", PicturePreset.entries.map { it.label }, PicturePreset.entries.indexOfFirst { it.look == look.copy(help = ColourHelp.NONE) }) { actions.look(PicturePreset.entries[it].look.copy(help = look.help)) }
        LookSlider("Warmth", look.temperature, -1f..1f) { actions.look(look.copy(temperature = it)) }
        LookSlider("Tint", look.tint, -1f..1f) { actions.look(look.copy(tint = it)) }
        LookSlider("Brightness", look.brightness, -0.5f..0.5f) { actions.look(look.copy(brightness = it)) }
        LookSlider("Contrast", look.contrast, 0f..2f) { actions.look(look.copy(contrast = it)) }
        LookSlider("Saturation", look.saturation, 0f..3f) { actions.look(look.copy(saturation = it)) }
        LookSlider("Gamma", look.gamma, 0.3f..3f) { actions.look(look.copy(gamma = it)) }
        Chips("Colour vision help", ColourHelp.entries.map { it.label }, look.help.ordinal) { actions.look(look.copy(help = ColourHelp.entries[it])) }
        TextButton(enabled = look.changed, onClick = { actions.look(PictureLook()) }) { Text("Reset colours") }
    }
}

@Composable
private fun CastTab(ui: PlayerUi, actions: PlayerActions) {
    Text("Play this video on a Chromecast or Google TV on the same Wi-Fi.")
    if (ui.casting) { Button(onClick = actions::stopCast) { Text("Stop casting") }; return }
    Button(onClick = actions::findDevices) { Text("Find devices") }
    if (ui.castNote.isNotEmpty()) Text(ui.castNote, color = MaterialTheme.colorScheme.onSurfaceVariant)
    ui.castDevices.forEach { d ->
        ListItem(headlineContent = { Text(d.name) }, leadingContent = { Icon(Icons.Rounded.Tv, null) }, modifier = Modifier.clickable { ui.panel = Panel.NONE; actions.cast(d) })
    }
}

@Composable
private fun Chips(title: String, labels: List<String>, selected: Int, onPick: (Int) -> Unit) = Column {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, label -> FilterChip(selected = i == selected, onClick = { onPick(i) }, label = { Text(label) }) }
    }
}

@Composable
private fun Switcher(title: String, detail: String, on: Boolean, change: (Boolean) -> Unit) = Surface(
    shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
    modifier = Modifier.fillMaxWidth().toggleable(value = on, role = Role.Switch, onValueChange = change),
) {
    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
private fun Stepper(title: String, ms: Int, change: (Int) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Text("$title  $ms ms", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
    IconButton(onClick = { change((ms - 50).coerceAtLeast(-5000)) }) { Icon(Icons.Rounded.Remove, "$title earlier") }
    IconButton(onClick = { change((ms + 50).coerceAtMost(5000)) }) { Icon(Icons.Rounded.Add, "$title later") }
    TextButton(enabled = ms != 0, onClick = { change(0) }) { Text("Reset") }
}

@Composable
private fun Jump(go: (Long) -> Unit) {
    var text by remember { mutableStateOf("") }
    val at = TypedTime.parse(text)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(text, { text = it }, Modifier.weight(1f), singleLine = true, label = { Text("Jump to time") }, placeholder = { Text("1:02:03") })
        Button(enabled = at != null, onClick = { at?.let(go) }) { Text("Go") }
    }
}

@Composable
private fun LookSlider(name: String, value: Float, range: ClosedFloatingPointRange<Float>, change: (Float) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Text(name, Modifier.width(96.dp), style = MaterialTheme.typography.bodyMedium)
    Slider(value, change, Modifier.weight(1f), valueRange = range)
}
