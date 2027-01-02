package com.aidx.app

import android.graphics.Bitmap
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aidx.engine.Autopilot
import com.aidx.engine.ChipWork
import com.aidx.engine.EnhanceStage
import com.aidx.engine.PictureLook
import com.aidx.engine.SpokenLine
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

internal data class TrackChoice(val label: String, val group: Int, val track: Int, val selected: Boolean)
internal enum class Panel { NONE, MORE, QUEUE, SCENES }
/** A button that appears by itself at the right moment. Without [seekTo] it starts the next video, or repairs faded colours for [REPAIR]. */
internal data class Offer(val label: String, val seekTo: Long?)
internal const val REPAIR = "Repair faded colours"

/** Everything the player screen shows. The activity writes it, Compose reads it. */
internal class PlayerUi {
    var title by mutableStateOf("")
    var controls by mutableStateOf(true)
    var touches by mutableIntStateOf(0)
    var locked by mutableStateOf(false)
    var pip by mutableStateOf(false)
    var panel by mutableStateOf(Panel.NONE)
    var moreTab by mutableIntStateOf(PLAYER_SETTINGS_HOME)
    var hint by mutableStateOf("")
    var flash by mutableIntStateOf(0)          // sign: side, changes on every double tap
    var level by mutableStateOf<Pair<DragKind, Float>?>(null)

    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0)
    var durationMs by mutableLongStateOf(0)
    var bufferedMs by mutableLongStateOf(0)
    var scrubMs by mutableStateOf<Long?>(null)
    var preview by mutableStateOf<Bitmap?>(null)
    var queue by mutableStateOf(emptyList<RecentVideo>())
    var index by mutableIntStateOf(0)

    var aidx by mutableStateOf(false)
    /** Why the current processors were chosen. */
    var brain by mutableStateOf("")
    var stage by mutableStateOf(EnhanceStage.NONE)
    /** The brain improves pictures, sound and subtitles by itself. */
    var brainOn by mutableStateOf(true)
    /** What AIDX adds to the video chip's pictures; null when it does not play or draws by itself. */
    var chip by mutableStateOf<ChipWork?>(null)
    /** The NPU is judging this video. */
    var judging by mutableStateOf(false)
    /** AIDX draws the picture, whoever decodes it. */
    val picture get() = aidx || chip != null
    /** What it did lately, newest first. */
    var decisions by mutableStateOf(emptyList<Autopilot.Note>())
    /** Black bars inside the video are cut off right now. */
    var cropped by mutableStateOf(false)
    var offlineAvailable by mutableStateOf(false)
    var offlineProgress by mutableStateOf<Int?>(null)
    var showStats by mutableStateOf(false)
    var stats by mutableStateOf("")

    var shuffle by mutableStateOf(false)
    var repeatAll by mutableStateOf(false)
    var skipSeconds by mutableIntStateOf(10)
    var hideMs by mutableLongStateOf(3500)
    /** Sound without a picture: music, or a video the user only wants to hear. */
    var soundOnly by mutableStateOf(false)
    var music by mutableStateOf(false)
    var artwork by mutableStateOf<Bitmap?>(null)
    /** Waits for the answer whether mobile data may be used. */
    var askMobile by mutableStateOf(false)
    /** Why nothing plays; empty while everything is fine. */
    var problem by mutableStateOf("")
    /** A channel that is on air right now. */
    var live by mutableStateOf(false)
    var bands by mutableStateOf(emptyList<Int>())
    var bandLevels by mutableStateOf(emptyList<Int>())
    var subtitleStyle by mutableStateOf(SubtitleStyle())

    var aspect by mutableStateOf(Aspect.FIT)
    var speed by mutableFloatStateOf(1f)
    var repeatOne by mutableStateOf(false)
    var abLabel by mutableStateOf("Off")
    var sleepLeft by mutableStateOf<Int?>(null)
    var stopAtEnd by mutableStateOf(false)
    var finishText by mutableStateOf("")
    var batteryText by mutableStateOf("")
    var bookmarks by mutableStateOf(emptyList<Long>())
    var offer by mutableStateOf<Offer?>(null)
    var scenes by mutableStateOf(emptyList<Scene>())
    var scenesNote by mutableStateOf("")

    var audioTracks by mutableStateOf(emptyList<TrackChoice>())
    var textTracks by mutableStateOf(emptyList<TrackChoice>())
    var presets by mutableStateOf(emptyList<String>())
    var preset by mutableIntStateOf(-1)
    var canBoost by mutableStateOf(false)
    var boost by mutableIntStateOf(0)
    var audioDelay by mutableIntStateOf(0)
    var clearVoices by mutableStateOf(false)
    var immersive by mutableStateOf(true)
    var online by mutableStateOf(emptyList<FoundSubtitle>())
    var onlineNote by mutableStateOf("")

    var subtitlePercent by mutableIntStateOf(100)
    var subtitleDelay by mutableIntStateOf(0)
    var speechCapable by mutableStateOf(false)
    var speechOn by mutableStateOf(false)
    var translate by mutableStateOf(false)
    var model by mutableStateOf(SpeechModel.BALANCED)
    var modelsReady by mutableStateOf(emptySet<SpeechModel>())
    var download by mutableStateOf<Int?>(null)
    var speechNote by mutableStateOf("")
    var spoken by mutableStateOf("")
    var found by mutableStateOf(emptyList<SpokenLine>())

    var look by mutableStateOf(PictureLook())
    var compare by mutableStateOf(false)
    var castDevices by mutableStateOf(emptyList<CastDevice>())
    var castNote by mutableStateOf("")
    var casting by mutableStateOf(false)

    fun touch() { controls = true; touches++ }
}

internal interface PlayerActions {
    fun close()
    fun playPause()
    fun skip(forward: Boolean)
    fun next()
    fun previous()
    fun playItem(index: Int)
    /** Once more after a problem. */
    fun retry()
    fun scrub(ms: Long?)
    fun seek(ms: Long)
    fun enterPip()
    fun soundOnly(on: Boolean)
    fun shuffle(on: Boolean)
    fun repeatAll(on: Boolean)
    fun keepQueue(name: String)
    fun mobileData(yes: Boolean)
    fun band(index: Int, level: Int)
    fun subtitleStyle(style: SubtitleStyle)
    fun frame(forward: Boolean)
    fun takeOffer()
    fun scenes()
    /** What is said at the beginning of a scene, when automatic subtitles know it. */
    fun sceneWords(atMs: Long): String
    fun clearVoices(on: Boolean)
    fun immersive(on: Boolean)
    val hasSubtitleKey: Boolean
    fun subtitleKey(key: String)
    fun searchSubtitles()
    fun takeSubtitle(s: FoundSubtitle)
    fun lock(on: Boolean)
    fun rotate()
    fun stats(on: Boolean)
    fun brain(on: Boolean)
    fun showBars()
    fun aspect(next: Aspect)
    fun speed(value: Float)
    fun repeatOne(on: Boolean)
    fun pressAb()
    fun sleep(minutes: Int)
    fun stopAtEnd(on: Boolean)
    fun finishAt(hour: Int, minute: Int)
    fun cancelFinish()
    fun bookmark()
    fun removeBookmark(ms: Long)
    fun audioTrack(choice: TrackChoice)
    fun preset(index: Int)
    fun boost(percent: Int)
    fun audioDelay(ms: Int)
    fun textTrack(choice: TrackChoice?)
    fun addSubtitle()
    fun subtitlePercent(percent: Int)
    fun subtitleDelay(ms: Int)
    fun speech(on: Boolean)
    fun translate(on: Boolean)
    fun model(model: SpeechModel)
    fun downloadModel()
    fun saveOffline() {}
    fun cancelOffline() {}
    fun exportSpoken()
    fun findSpoken(words: String)
    fun recall()
    fun look(value: PictureLook)
    fun compare(on: Boolean)
    fun screenshot()
    fun findDevices()
    fun cast(device: CastDevice)
    fun stopCast()
}

@Composable
internal fun PlayerOverlay(ui: PlayerUi, canPip: Boolean, actions: PlayerActions) {
    if (ui.pip) { Spoken(ui, Modifier, 14f); return }
    LaunchedEffect(ui.controls, ui.touches, ui.playing, ui.scrubMs, ui.panel) {
        if (ui.controls && ui.playing && ui.scrubMs == null && ui.panel == Panel.NONE) { delay(ui.hideMs); ui.controls = false }
    }
    val visible = ui.controls && !ui.locked
    val shade by animateFloatAsState(if (visible) 1f else 0f, label = "shade")
    if (ui.music || ui.soundOnly) Cover(ui)
    Box(Modifier.fillMaxSize().drawBehindShade(shade)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            Spoken(ui, Modifier.align(Alignment.BottomCenter).padding(bottom = if (visible) 132.dp else 28.dp), 20f)
            SkipFlash(ui.flash)
            ui.offer?.let { o ->
                AnimatedVisibility(!ui.locked, Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = if (visible) 140.dp else 36.dp), enter = fadeIn() + slideInHorizontally { it / 2 }, exit = fadeOut()) {
                    Button(onClick = actions::takeOffer) { Text(o.label); Spacer(Modifier.width(6.dp)); if (o.label != REPAIR && o.seekTo != 0L) Icon(Icons.Rounded.SkipNext, null) }
                }
            }
            ui.level?.let { (kind, value) -> LevelPill(kind, value, Modifier.align(if (kind == DragKind.VOLUME) Alignment.CenterStart else Alignment.CenterEnd)) }
            AnimatedVisibility(visible, Modifier.align(Alignment.TopCenter), enter = fadeIn() + slideInVertically { -it / 2 }, exit = fadeOut() + slideOutVertically { -it / 2 }) { TopRow(ui, canPip, actions) }
            if (ui.problem.isNotEmpty()) Trouble(ui, actions, Modifier.align(Alignment.Center))
            else AnimatedVisibility(visible, Modifier.align(Alignment.Center), enter = fadeIn() + scaleIn(initialScale = 0.85f), exit = fadeOut() + scaleOut(targetScale = 0.85f)) { Transport(ui, actions) }
            AnimatedVisibility(visible, Modifier.align(Alignment.BottomCenter), enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut() + slideOutVertically { it / 2 }) { BottomArea(ui, actions) }
            AnimatedVisibility(ui.locked && ui.controls, Modifier.align(Alignment.TopCenter).padding(16.dp), enter = fadeIn(), exit = fadeOut()) {
                LaunchedEffect(ui.touches) { delay(2500); if (ui.locked) ui.controls = false }
                FilledTonalButton(onClick = { actions.lock(false) }) { Icon(Icons.Rounded.LockOpen, null); Spacer(Modifier.width(8.dp)); Text("Unlock") }
            }
            if (ui.showStats && ui.stats.isNotEmpty()) Text(
                ui.stats, color = Color.White, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = 68.dp).background(Color(0xAA000000), RoundedCornerShape(12.dp)).padding(10.dp),
            )
            AnimatedVisibility(ui.hint.isNotEmpty(), Modifier.align(Alignment.TopCenter).padding(top = 72.dp), enter = fadeIn(), exit = fadeOut()) {
                Text(ui.hint, color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.background(Color(0xAA000000), CircleShape).padding(horizontal = 18.dp, vertical = 10.dp))
            }
        }
    }
    when (ui.panel) {
        Panel.MORE -> MoreSheet(ui, actions)
        Panel.QUEUE -> QueueSheet(ui, actions)
        Panel.SCENES -> SceneSheet(ui, actions)
        Panel.NONE -> Unit
    }
    if (ui.askMobile) AlertDialog(
        onDismissRequest = { actions.mobileData(false) }, title = { Text("Use mobile data?") }, text = { Text("This video comes from the internet, and the phone is on mobile data or a Wi-Fi marked as limited.") },
        confirmButton = { TextButton(onClick = { actions.mobileData(true) }) { Text("Play") } },
        dismissButton = { TextButton(onClick = { actions.mobileData(false) }) { Text("Not now") } },
    )
}

/** Says why the screen is black and what can be done. */
@Composable
private fun Trouble(ui: PlayerUi, actions: PlayerActions, modifier: Modifier) = Surface(modifier.padding(24.dp).widthIn(max = 440.dp), shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface) {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(ui.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(ui.problem, style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = actions::close) { Text("Close") }
            TextButton(onClick = actions::retry) { Text("Try again") }
            if (ui.queue.size > 1) Button(onClick = actions::next) { Text("Next") }
        }
    }
}

/** In place of a picture: the cover of the album, or a note. */
@Composable
private fun Cover(ui: PlayerUi) = Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
    Box(Modifier.fillMaxSize(0.7f).aspectRatio(1f, matchHeightConstraintsFirst = true).clip(RoundedCornerShape(28.dp)).background(Color.hsv(AmbientRules.hue(ui.title), 0.5f, 0.35f)), contentAlignment = Alignment.Center) {
        ui.artwork?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Icon(if (ui.music) Icons.Rounded.MusicNote else Icons.Rounded.Headphones, null, Modifier.size(96.dp), tint = Color(0x99FFFFFF))
    }
}



private fun Modifier.drawBehindShade(alpha: Float) = if (alpha == 0f) this else background(
    Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.7f * alpha), 0.3f to Color.Transparent, 0.6f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.8f * alpha)),
)

@Composable
private fun Spoken(ui: PlayerUi, modifier: Modifier, size: Float) {
    if (ui.spoken.isEmpty()) return
    Text(
        ui.spoken, modifier.padding(horizontal = 24.dp).background(if (ui.subtitleStyle.chosen) Color(SubtitleStyle.backs[ui.subtitleStyle.back].second) else Color(0x88000000), RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
        color = Color(SubtitleStyle.colours[ui.subtitleStyle.colour].second), textAlign = TextAlign.Center, fontWeight = if (ui.subtitleStyle.bold) FontWeight.Bold else FontWeight.Medium,
        style = TextStyle(fontSize = (size * ui.subtitlePercent / 100).sp, lineHeight = (size * 1.3f * ui.subtitlePercent / 100).sp, shadow = if (ui.subtitleStyle.edge == 2) null else Shadow(Color.Black, Offset(0f, 2f), 6f)),
    )
}

@Composable
private fun Tool(icon: ImageVector, name: String, on: Boolean = false, backplate: Boolean = false, modifier: Modifier = Modifier, iconSize: Dp = 24.dp, click: () -> Unit) = IconButton(
    onClick = click, modifier = modifier,
    // Transport tools can overlap bright video. Keep only the small control
    // backplate translucent black; the rest of the picture remains untouched.
    colors = IconButtonDefaults.iconButtonColors(
        containerColor = if (backplate) Color.Black.copy(alpha = 0.62f) else Color.Transparent,
        contentColor = if (on) MaterialTheme.colorScheme.primaryContainer else Color.White,
    ),
) { Icon(icon, name, Modifier.size(iconSize)) }

@Composable
private fun TopRow(ui: PlayerUi, canPip: Boolean, actions: PlayerActions) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
) {
    Tool(Icons.AutoMirrored.Rounded.ArrowBack, "Back", backplate = true, click = actions::close)
    Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
        Text(ui.title, Modifier.basicMarquee(), color = Color.White, maxLines = 1, style = MaterialTheme.typography.titleMedium)
        if (ui.showStats || ui.casting) ProcessorBadge(ui)
    }
    if (canPip) Tool(Icons.Rounded.PictureInPictureAlt, "Picture in picture", backplate = true, click = actions::enterPip)
    if (ui.queue.size > 1) Tool(Icons.Rounded.PlaylistPlay, "Up next", backplate = true) { ui.touch(); ui.panel = Panel.QUEUE }
    Tool(Icons.Rounded.Lock, "Lock", backplate = true) { actions.lock(true) }
}

/** Shows which processors are working right now; the colours change the moment work moves. */
@Composable
private fun ProcessorBadge(ui: PlayerUi) = Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
    if (ui.casting) { Text("Playing on TV", color = Color(0xFFB3E5FC), style = MaterialTheme.typography.labelSmall); return@Row }
    Chip("CPU", ui.aidx || ui.speechOn, Color(0xFF4FC3F7))
    Chip("Chip", !ui.aidx, Color(0xFFCE93D8))
    Chip("GPU", ui.picture, Color(0xFF81C784))
    Chip("NPU", ui.judging || ui.stage == EnhanceStage.NPU, Color(0xFFFFB74D))
}

@Composable
private fun Chip(name: String, on: Boolean, colour: Color) {
    val back by animateColorAsState(if (on) colour else Color(0x33FFFFFF), label = name)
    Text(name, color = if (on) Color.Black else Color(0x99FFFFFF), style = MaterialTheme.typography.labelSmall, modifier = Modifier.background(back, CircleShape).padding(horizontal = 7.dp, vertical = 1.dp))
}

internal fun showInlineQueueButtons(widthDp: Float, queueSize: Int): Boolean = widthDp >= 520f && queueSize > 1

@Composable
private fun Transport(ui: PlayerUi, actions: PlayerActions) {
    val haptics = LocalHapticFeedback.current
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val showQueue = showInlineQueueButtons(maxWidth.value, ui.queue.size)
        val small = maxWidth < 300.dp
        val secondarySize = if (small) 48.dp else 56.dp
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (small) 8.dp else 16.dp)) {
            if (showQueue) Tool(Icons.Rounded.SkipPrevious, "Previous video", backplate = true, modifier = Modifier.size(secondarySize), iconSize = 28.dp) { ui.touch(); actions.previous() }
            Tool(when (ui.skipSeconds) { 5 -> Icons.Rounded.Replay5; 10 -> Icons.Rounded.Replay10; 30 -> Icons.Rounded.Replay30; else -> Icons.Rounded.FastRewind },
                "Back ${ui.skipSeconds} seconds", backplate = true, modifier = Modifier.size(secondarySize), iconSize = 30.dp) { ui.touch(); actions.skip(false) }
            val corner by animateIntAsState(if (ui.playing) 32 else 50, spring(Spring.DampingRatioMediumBouncy), label = "corner")
            Surface(
                onClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); ui.touch(); actions.playPause() },
                shape = RoundedCornerShape(corner), color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(if (small) 72.dp else 84.dp).semantics { contentDescription = if (ui.playing) "Pause" else "Play" },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (ui.buffering) CircularProgressIndicator(Modifier.size(32.dp), color = LocalContentColor.current)
                    else Icon(if (ui.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, Modifier.size(44.dp))
                }
            }
            Tool(when (ui.skipSeconds) { 5 -> Icons.Rounded.Forward5; 10 -> Icons.Rounded.Forward10; 30 -> Icons.Rounded.Forward30; else -> Icons.Rounded.FastForward },
                "Forward ${ui.skipSeconds} seconds", backplate = true, modifier = Modifier.size(secondarySize), iconSize = 30.dp) { ui.touch(); actions.skip(true) }
            if (showQueue) Tool(Icons.Rounded.SkipNext, "Next video", backplate = true, modifier = Modifier.size(secondarySize), iconSize = 28.dp) { ui.touch(); actions.next() }
        }
    }
}

@Composable
private fun BottomArea(ui: PlayerUi, actions: PlayerActions) = Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
    val shown = ui.scrubMs ?: ui.positionMs
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(TimeText.clock(shown), color = Color.White, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.weight(1f))
        if (ui.batteryText.isNotEmpty() || ui.finishText.isNotEmpty()) Text(
            listOf(ui.finishText, ui.batteryText).filter { it.isNotEmpty() }.joinToString("  ·  "), color = Color(0xCCFFFFFF), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.weight(1f))
        Text(if (ui.live) "Live" else "-" + TimeText.clock(ui.durationMs - shown), color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
    Timeline(ui, actions)
    // The everyday controls stay visible; specialist features live in the settings menu.
    Surface(shape = RoundedCornerShape(22.dp), color = Color.Black.copy(alpha = 0.62f), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Pill(Icons.Rounded.Equalizer, "Sound", Modifier.weight(1f)) { ui.touch(); ui.moreTab = 1; ui.panel = Panel.MORE }
            Pill(Icons.Rounded.Subtitles, "Subtitles", Modifier.weight(1f), ui.speechOn || ui.textTracks.any { it.selected }) { ui.touch(); ui.moreTab = 2; ui.panel = Panel.MORE }
            Pill(Icons.Rounded.Speed, "%.2f×".format(ui.speed).replace(".00", ""), Modifier.weight(1f), ui.speed != 1f) { ui.touch(); ui.moreTab = 0; ui.panel = Panel.MORE }
            Pill(Icons.Rounded.MoreHoriz, "Options", Modifier.weight(1f), description = "All options") { ui.touch(); ui.moreTab = PLAYER_SETTINGS_HOME; ui.panel = Panel.MORE }
        }
    }
}

@Composable
private fun Pill(icon: ImageVector, label: String, modifier: Modifier, on: Boolean = false, description: String = label, click: () -> Unit) = Surface(
    onClick = click, modifier = modifier.heightIn(min = 52.dp).semantics { contentDescription = description },
    shape = RoundedCornerShape(16.dp),
    color = if (on) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
    contentColor = if (on) MaterialTheme.colorScheme.onPrimaryContainer else Color.White,
) {
    Column(Modifier.padding(horizontal = 2.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(icon, null, Modifier.size(22.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
    }
}

/** Seek bar: a wave while playing, straight while paused or dragged, with bookmarks and a picture of the target. */
@Composable
private fun Timeline(ui: PlayerUi, actions: PlayerActions) {
    val haptics = LocalHapticFeedback.current
    val duration = ui.durationMs.coerceAtLeast(1)
    val current by rememberUpdatedState(duration)
    val fraction = ((ui.scrubMs ?: ui.positionMs).toFloat() / duration).coerceIn(0f, 1f)
    var width by remember { mutableIntStateOf(0) }
    val wave by animateFloatAsState(if (ui.playing && ui.scrubMs == null) 1f else 0f, tween(400), label = "wave")
    val phase by rememberInfiniteTransition(label = "phase").animateFloat(0f, (2 * PI).toFloat(), infiniteRepeatable(tween(1800, easing = LinearEasing)), label = "phase")
    val thumb by animateDpAsState(if (ui.scrubMs != null) 12.dp else 8.dp, label = "thumb")
    val played = MaterialTheme.colorScheme.primaryContainer
    Box(Modifier.fillMaxWidth()) {
        ui.scrubMs?.let {
            val density = LocalDensity.current
            val card = with(density) { 176.dp.toPx() }
            Column(
                Modifier.offset { IntOffset((fraction * width - card / 2).coerceIn(0f, (width - card).coerceAtLeast(0f)).toInt(), -with(density) { 128.dp.roundToPx() }) }
                    .width(176.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xDD111111)),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ui.preview?.let { p -> Image(p.asImageBitmap(), null, Modifier.fillMaxWidth().height(99.dp), contentScale = ContentScale.Crop) }
                Text(TimeText.clock(it), color = Color.White, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(4.dp))
            }
        }
        Canvas(
            Modifier.fillMaxWidth().height(40.dp).onSizeChanged { width = it.width }
                .semantics {
                    contentDescription = "Position"
                    stateDescription = TimeText.clock(ui.positionMs)
                    progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                    setProgress { v -> actions.seek((v * current).toLong()); true }
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        fun at(x: Float) = (x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f).let { (it * current).toLong() }
                        down.consume()
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        var target = at(down.position.x)
                        actions.scrub(target)
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) break
                            target = at(change.position.x)
                            actions.scrub(target)
                        }
                        actions.scrub(null)
                        actions.seek(target)
                    }
                },
        ) {
            val y = size.height / 2
            val x = fraction * size.width
            val line = 5.dp.toPx()
            drawLine(Color(0x44FFFFFF), Offset(x, y), Offset(size.width, y), line, StrokeCap.Round)
            val ready = (ui.bufferedMs.toFloat() / duration).coerceIn(fraction, 1f) * size.width
            if (ready > x) drawLine(Color(0x66FFFFFF), Offset(x, y), Offset(ready, y), line, StrokeCap.Round)
            if (x > 0) {
                val high = 4.dp.toPx() * wave
                val long = 28.dp.toPx()
                val path = Path().apply {
                    moveTo(0f, y + high * sin(phase))
                    var at = 0f
                    while (at < x) { at = (at + 4f).coerceAtMost(x); lineTo(at, y + high * sin(phase + at / long * 2 * PI.toFloat())) }
                }
                drawPath(path, played, style = Stroke(line, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            ui.scenes.drop(1).forEach { s -> val at = s.atMs.toFloat() / duration * size.width; drawLine(Color(0x99FFFFFF), Offset(at, y - 7.dp.toPx()), Offset(at, y + 7.dp.toPx()), 1.5.dp.toPx()) }
            ui.bookmarks.forEach { drawCircle(Color(0xFFFFB74D), 4.dp.toPx(), Offset(it.toFloat() / duration * size.width, y)) }
            drawCircle(Color.White, thumb.toPx(), Offset(x, y))
        }
    }
}

@Composable
private fun BoxScope.SkipFlash(flash: Int) {
    if (flash == 0) return
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(flash) { alpha.snapTo(0.35f); alpha.animateTo(0f, tween(600)) }
    if (alpha.value == 0f) return
    val left = flash < 0
    Box(
        Modifier.align(if (left) Alignment.CenterStart else Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(0.33f)
            .background(Color.White.copy(alpha = alpha.value), if (left) RoundedCornerShape(topEndPercent = 100, bottomEndPercent = 100) else RoundedCornerShape(topStartPercent = 100, bottomStartPercent = 100)),
        contentAlignment = Alignment.Center,
    ) { Icon(if (left) Icons.Rounded.FastRewind else Icons.Rounded.FastForward, null, Modifier.size(40.dp), tint = Color.White) }
}

@Composable
private fun LevelPill(kind: DragKind, value: Float, modifier: Modifier) = Column(modifier.padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Icon(if (kind == DragKind.VOLUME) Icons.Rounded.GraphicEq else Icons.Rounded.BrightnessMedium, null, tint = Color.White)
    Box(Modifier.size(12.dp, 140.dp).clip(CircleShape).background(Color(0x55FFFFFF)), contentAlignment = Alignment.BottomCenter) {
        Box(Modifier.fillMaxWidth().fillMaxHeight(value.coerceIn(0f, 1f)).background(MaterialTheme.colorScheme.primaryContainer))
    }
    Text("${(value * 100).toInt()}%", color = Color.White, style = MaterialTheme.typography.labelMedium)
}
