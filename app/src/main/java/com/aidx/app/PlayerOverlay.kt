package com.aidx.app

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Everything the overlay shows. The activity writes it, Compose reads it. */
internal class PlayerUi {
    var title by mutableStateOf("")
    var controls by mutableStateOf(true)
    var locked by mutableStateOf(false)
    var pip by mutableStateOf(false)
    var hint by mutableStateOf("")
    var stats by mutableStateOf("")
    var sheet by mutableStateOf(false)
    var aspect by mutableStateOf(Aspect.FIT)
    var speed by mutableFloatStateOf(1f)
    var repeatOne by mutableStateOf(false)
    var abLabel by mutableStateOf("Off")
    var sleepLeft by mutableStateOf<Int?>(null)
    var stopAtEnd by mutableStateOf(false)
    var presets by mutableStateOf(emptyList<String>())
    var preset by mutableIntStateOf(-1)
    var canBoost by mutableStateOf(false)
    var boost by mutableIntStateOf(0)
    var subtitlePercent by mutableIntStateOf(100)
}

internal interface PlayerActions {
    fun close()
    fun enterPip()
    fun lock(on: Boolean)
    fun aspect(next: Aspect)
    fun speed(value: Float)
    fun repeatOne(on: Boolean)
    fun pressAb()
    fun sleep(minutes: Int)
    fun stopAtEnd(on: Boolean)
    fun preset(index: Int)
    fun boost(percent: Int)
    fun subtitlePercent(percent: Int)
    fun addSubtitle()
    fun screenshot()
    fun rotate()
}

@Composable
internal fun PlayerOverlay(ui: PlayerUi, canPip: Boolean, actions: PlayerActions) {
    if (ui.pip) return
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        if (ui.locked) {
            if (ui.controls) FilledTonalButton(onClick = { actions.lock(false) }, modifier = Modifier.align(Alignment.TopCenter).padding(12.dp)) {
                Icon(Icons.Rounded.LockOpen, null)
                Spacer(Modifier.width(8.dp))
                Text("Unlock")
            }
        } else if (ui.controls) {
            CompositionLocalProvider(LocalContentColor provides Color.White) {
                Row(Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = actions::close) { Icon(Icons.Rounded.ArrowBack, "Back") }
                    Text(ui.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = actions::rotate) { Icon(Icons.Rounded.ScreenRotation, "Rotate") }
                    IconButton(onClick = { actions.lock(true) }) { Icon(Icons.Rounded.Lock, "Lock controls") }
                    if (canPip) IconButton(onClick = actions::enterPip) { Icon(Icons.Rounded.PictureInPictureAlt, "Picture in picture") }
                    IconButton(onClick = { ui.sheet = true }) { Icon(Icons.Rounded.MoreVert, "More") }
                }
            }
        }
        if (ui.stats.isNotEmpty()) Text(
            ui.stats, color = Color.White, style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = 60.dp)
                .background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(8.dp),
        )
        if (ui.hint.isNotEmpty()) Text(
            ui.hint, color = Color.White, style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.align(Alignment.Center).background(Color(0x99000000), RoundedCornerShape(16.dp)).padding(16.dp),
        )
    }
    if (ui.sheet) MoreSheet(ui, actions)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MoreSheet(ui: PlayerUi, actions: PlayerActions) {
    ModalBottomSheet(onDismissRequest = { ui.sheet = false }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Speed %.2f×".format(ui.speed), style = MaterialTheme.typography.titleMedium)
            Slider(ui.speed, { actions.speed(Math.round(it * 20) / 20f) }, valueRange = 0.25f..4f)
            Chips("Picture", Aspect.entries.map { it.label }, ui.aspect.ordinal) { actions.aspect(Aspect.entries[it]) }
            val times = listOf(0, 15, 30, 45, 60)
            Chips(
                "Sleep timer" + (ui.sleepLeft?.let { " · $it min left" } ?: ""),
                times.map { if (it == 0) "Off" else "$it min" } + "End of video",
                if (ui.stopAtEnd) times.size else if (ui.sleepLeft == null) 0 else -1,
            ) { if (it == times.size) actions.stopAtEnd(true) else { actions.stopAtEnd(false); actions.sleep(times[it]) } }
            if (ui.presets.isNotEmpty()) Chips("Equalizer", listOf("Off") + ui.presets, ui.preset + 1) { actions.preset(it - 1) }
            if (ui.canBoost) {
                Text("Volume boost +${ui.boost}%", style = MaterialTheme.typography.titleMedium)
                Slider(ui.boost.toFloat(), { actions.boost(it.toInt()) }, valueRange = 0f..AudioEffects.MAX_BOOST.toFloat())
            }
            val sizes = listOf(75, 100, 130, 170)
            Chips("Subtitle size", listOf("Small", "Normal", "Large", "Largest"), sizes.indexOf(ui.subtitlePercent)) { actions.subtitlePercent(sizes[it]) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Repeat this video", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(ui.repeatOne, actions::repeatOne)
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions::pressAb) { Text("A-B repeat: ${ui.abLabel}") }
                OutlinedButton(onClick = { ui.sheet = false; actions.addSubtitle() }) { Text("Add subtitle file") }
                OutlinedButton(onClick = { ui.sheet = false; actions.screenshot() }) { Text("Save picture") }
            }
        }
    }
}

@Composable
private fun Chips(title: String, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, label -> FilterChip(selected = i == selected, onClick = { onPick(i) }, label = { Text(label) }) }
    }
}
