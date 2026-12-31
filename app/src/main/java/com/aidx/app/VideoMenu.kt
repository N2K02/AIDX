@file:OptIn(ExperimentalMaterial3Api::class)

package com.aidx.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val VideoAction.icon: ImageVector get() = when (this) {
    VideoAction.PLAY -> Icons.Rounded.PlayArrow
    VideoAction.START -> Icons.Rounded.Replay
    VideoAction.LISTEN -> Icons.Rounded.Headphones
    VideoAction.SELECT -> Icons.Rounded.Checklist
    VideoAction.PLAYLIST -> Icons.AutoMirrored.Rounded.PlaylistAdd
    VideoAction.UNLIST -> Icons.Rounded.PlaylistRemove
    VideoAction.FAVOURITE -> Icons.Rounded.Star
    VideoAction.WATCHED -> Icons.Rounded.CheckCircle
    VideoAction.DETAILS -> Icons.Rounded.Info
    VideoAction.SHARE -> Icons.Rounded.Share
    VideoAction.OTHER_APP -> Icons.AutoMirrored.Rounded.OpenInNew
    VideoAction.RENAME -> Icons.Rounded.Edit
    VideoAction.PRIVATE -> Icons.Rounded.Lock
    VideoAction.FORGET -> Icons.Rounded.Close
    VideoAction.BIN -> Icons.Rounded.Delete
}

/**
 * Everything that can be done with one video, after pressing and holding it. [info] is its entry in the phone's library.
 * [onChange] is called when the file or its marks are different now.
 */
@Composable
internal fun VideoMenu(v: RecentVideo, info: LibraryVideo?, recent: Boolean, marks: Marks, onDismiss: () -> Unit, onChange: () -> Unit, playlist: String? = null, onSelect: (() -> Unit)? = null, guarded: (() -> Unit) -> Unit = { it() }, play: (Boolean) -> Unit) {
    val music = MusicFiles.isMusic(v.uri)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recents = remember(context) { RecentVideos(context) }
    var step by rememberSaveable { mutableStateOf<VideoAction?>(null) }
    var after by remember { mutableStateOf<(() -> Unit)?>(null) }
    var refused by remember { mutableStateOf<String?>(null) }
    var moving by remember { mutableStateOf("") }
    fun done(text: String? = null) { if (text != null) Toast.makeText(context, text, Toast.LENGTH_LONG).show(); onChange(); onDismiss() }
    /** The video is gone from its old place. */
    fun gone() { recents.remove(v.uri); marks.setFavourites(marks.favourites() - v.uri); marks.setWatched(v.uri, false); marks.setBookmarks(v.uri, emptyList()) }
    // Android itself asks the user before a file of another app may be changed.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val next = after; after = null
        if (r.resultCode == android.app.Activity.RESULT_OK) next?.invoke() else done(refused)
    }
    fun allowed(request: android.app.PendingIntent, no: String? = null, then: () -> Unit) { after = then; refused = no; ask.launch(IntentSenderRequest.Builder(request.intentSender).build()) }

    fun act(a: VideoAction) {
        when (a) {
            VideoAction.PLAY -> { onDismiss(); play(false) }
            VideoAction.LISTEN -> { onDismiss(); play(true) }
            VideoAction.SELECT -> { onDismiss(); onSelect?.invoke() }
            VideoAction.UNLIST -> { playlist?.let { Playlists(context).remove(it, v.uri) }; done() }
            VideoAction.START -> { recents.find(v.uri)?.let { recents.save(it.copy(positionMs = 0)) }; onDismiss(); play(false) }
            VideoAction.FAVOURITE -> { marks.setFavourites(MarkRules.toggle(marks.favourites(), v.uri)); done() }
            VideoAction.WATCHED -> { marks.setWatched(v.uri, v.uri !in marks.watched()); done() }
            VideoAction.SHARE -> { VideoSharing.share(context, v); onDismiss() }
            VideoAction.OTHER_APP -> { VideoSharing.open(context, v); onDismiss() }
            VideoAction.FORGET -> { recents.remove(v.uri); done() }
            VideoAction.BIN -> guarded { if (Build.VERSION.SDK_INT >= 30) allowed(MediaStore.createTrashRequest(context.contentResolver, listOf(Uri.parse(v.uri)), true)) { gone(); done("Moved to the bin. Android deletes it after 30 days.") } }
            VideoAction.DETAILS, VideoAction.PLAYLIST -> step = a
            VideoAction.RENAME, VideoAction.PRIVATE -> guarded { step = a }
        }
    }

    when {
        moving.isNotEmpty() -> AlertDialog(
            onDismissRequest = {}, title = { Text("Moving to the private folder") }, confirmButton = {},
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { Text(moving); LinearProgressIndicator(Modifier.fillMaxWidth()) } },
        )
        step == VideoAction.DETAILS -> DetailsDialog(v, info, onDismiss)
        step == VideoAction.PLAYLIST -> PlaylistDialog(listOf(v), onDismiss) { done(it) }
        step == VideoAction.RENAME -> {
            var text by rememberSaveable { mutableStateOf(VideoMenuRules.stem(v.title)) }
            val name = VideoMenuRules.rename(v.title, text)
            AlertDialog(
                onDismissRequest = onDismiss, title = { Text("Rename") },
                text = { OutlinedTextField(text, { text = it }, singleLine = true, isError = name == null) },
                confirmButton = {
                    TextButton(enabled = name != null && name != v.title, onClick = {
                        if (Build.VERSION.SDK_INT >= 30 && name != null) allowed(MediaStore.createWriteRequest(context.contentResolver, listOf(Uri.parse(v.uri)))) {
                            scope.launch {
                                val ok = withContext(NonCancellable + Dispatchers.IO) { runCatching { context.contentResolver.update(Uri.parse(v.uri), ContentValues().apply { put(MediaStore.Video.Media.DISPLAY_NAME, name) }, null, null) > 0 }.getOrDefault(false) }
                                if (ok) recents.rename(v.uri, name)
                                done(if (ok) null else "Android did not allow this name.")
                            }
                        }
                    }) { Text("Rename") }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
            )
        }
        step == VideoAction.PRIVATE -> AlertDialog(
            onDismissRequest = onDismiss, title = { Text("Move to the private folder?") },
            text = { Text("AIDX copies the video, checks the copy, and then Android asks whether the original may be deleted. Uninstalling AIDX deletes private videos.") },
            confirmButton = {
                TextButton(onClick = {
                    moving = v.title
                    scope.launch {
                        val r = withContext(NonCancellable + Dispatchers.IO) { runCatching { PrivateStore(context).hide(Uri.parse(v.uri), v.title) { n -> moving = "${v.title}: ${n / 1_000_000} MB" } } }
                        moving = ""
                        when {
                            r.isFailure -> done("Not moved: ${r.exceptionOrNull()?.message}")
                            r.getOrDefault(false) || Build.VERSION.SDK_INT < 30 -> { gone(); done("Moved to the private folder") }
                            else -> allowed(MediaStore.createDeleteRequest(context.contentResolver, listOf(Uri.parse(v.uri))), "Copied to the private folder. The original stays where it is.") { gone(); done("Moved to the private folder") }
                        }
                    }
                }) { Text("Move") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
        else -> ModalBottomSheet(onDismissRequest = onDismiss) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
                Text(v.title, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val favourite = v.uri in marks.favourites()
                val watched = v.uri in marks.watched()
                VideoMenuRules.actions(v.uri, info != null, recent, v.progress > 0, Build.VERSION.SDK_INT, music, playlist != null, onSelect != null).forEach { a ->
                    ListItem(
                        headlineContent = { Text(VideoMenuRules.label(a, favourite, watched)) },
                        leadingContent = { Icon(a.icon, null, tint = if (a == VideoAction.BIN) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { act(a) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun DetailsDialog(v: RecentVideo, info: LibraryVideo?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val facts by produceState<VideoFacts?>(null, v.uri) { value = withContext(Dispatchers.IO) { VideoReader.read(context.applicationContext, v, info) } }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("Details") },
        text = {
            val f = facts
            if (f == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    VideoMenuRules.rows(f) { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(it * 1000)) }.forEach { (name, text) ->
                        Row { Text(name, Modifier.width(88.dp), color = MaterialTheme.colorScheme.onSurfaceVariant); Text(text, Modifier.weight(1f)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

internal object VideoSharing {
    fun share(context: Context, v: RecentVideo) {
        val send = Intent(Intent.ACTION_SEND)
        if (v.uri.startsWith("content:")) {
            val uri = Uri.parse(v.uri)
            send.setType(type(context, v)).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newUri(context.contentResolver, v.title, uri) // carries the permission to the chosen app
        } else send.setType("text/plain").putExtra(Intent.EXTRA_TEXT, WebAddress.plain(v.uri))
        go(context, Intent.createChooser(send, "Share"))
    }
    /** Several at once. Addresses at home stay out: they mean nothing to others. */
    fun share(context: Context, list: List<RecentVideo>) {
        val all = list.filter { it.uri.startsWith("content:") }.map { Uri.parse(it.uri) }
        val files = all.take(MOST)
        if (all.size > MOST) Toast.makeText(context, "Android passes on $MOST at once. The first $MOST are shared.", Toast.LENGTH_LONG).show()
        val links = list.filter { it.uri.startsWith("http", true) }.joinToString("\n") { WebAddress.plain(it.uri) }
        if (files.isEmpty() && links.isEmpty()) return
        val send = if (files.isEmpty()) Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, links)
            else Intent(Intent.ACTION_SEND_MULTIPLE).setType(if (list.all { MusicFiles.isMusic(it.uri) }) "audio/*" else "video/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).also { s ->
                s.clipData = ClipData.newUri(context.contentResolver, "AIDX", files[0]).apply { files.drop(1).forEach { addItem(ClipData.Item(it)) } }
            }
        go(context, Intent.createChooser(send, "Share"))
    }
    fun open(context: Context, v: RecentVideo) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(WebAddress.plain(v.uri)), type(context, v)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        go(context, Intent.createChooser(view, "Open with").putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(android.content.ComponentName(context, PlayerActivity::class.java))))
    }
    private fun type(context: Context, v: RecentVideo) = (if (v.uri.startsWith("content:")) runCatching { context.contentResolver.getType(Uri.parse(v.uri)) }.getOrNull() else VideoFiles.mime(StreamLink.title(WebAddress.plain(v.uri)))) ?: "video/*"
    private const val MOST = 200
    private fun go(context: Context, i: Intent) {
        try { context.startActivity(i) }
        catch (e: ActivityNotFoundException) { Toast.makeText(context, "No app for this was found.", Toast.LENGTH_LONG).show() }
        catch (e: SecurityException) { Toast.makeText(context, "Android does not let AIDX pass this video on.", Toast.LENGTH_LONG).show() }
    }
}

/** Looks into a video without playing it. Whatever cannot be read is left out. */
internal object VideoReader {
    fun read(context: Context, v: RecentVideo, info: LibraryVideo?): VideoFacts {
        val uri = Uri.parse(v.uri)
        var f = VideoFacts(v.title, durationMs = info?.durationMs?.takeIf { it > 0 } ?: v.durationMs, bytes = info?.bytes ?: 0, addedSec = info?.addedSec ?: 0, place = info?.folder ?: "")
        if (uri.scheme != "content" && uri.scheme != "file") return f.copy(place = v.uri.replace(Regex("//[^/@]*@"), "//"))
        if (Build.VERSION.SDK_INT >= 29 && info != null) runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.Video.Media.RELATIVE_PATH), null, null, null)?.use { c -> if (c.moveToFirst()) f = f.copy(place = c.getString(0) ?: f.place) }
        }
        if (f.bytes == 0L && uri.scheme == "content") runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst()) f = f.copy(bytes = c.getLong(0)) }
        }
        runCatching {
            val m = MediaMetadataRetriever()
            try {
                m.setDataSource(context, uri)
                f = f.copy(
                    container = VideoMenuRules.codec(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()),
                    durationMs = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: f.durationMs,
                    turned = (m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0) % 180 != 0,
                )
            } finally { m.release() }
        }
        runCatching {
            val x = MediaExtractor()
            try {
                x.setDataSource(context, uri, null)
                for (i in 0 until x.trackCount) {
                    val t = x.getTrackFormat(i)
                    fun number(key: String) = runCatching { t.getInteger(key) }.getOrDefault(0)
                    val mime = t.getString(MediaFormat.KEY_MIME).orEmpty()
                    when {
                        mime.startsWith("video/") && f.videoMime.isEmpty() -> f = f.copy(
                            videoMime = mime, width = number(MediaFormat.KEY_WIDTH), height = number(MediaFormat.KEY_HEIGHT), transfer = number(MediaFormat.KEY_COLOR_TRANSFER),
                            fps = number(MediaFormat.KEY_FRAME_RATE).toFloat().takeIf { it > 0 } ?: runCatching { t.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0f),
                        )
                        mime.startsWith("audio/") -> f = f.copy(sounds = f.sounds + VideoFacts.Sound(mime, number(MediaFormat.KEY_CHANNEL_COUNT), number(MediaFormat.KEY_SAMPLE_RATE),
                            t.getString(MediaFormat.KEY_LANGUAGE)?.takeIf { it.isNotEmpty() && it != "und" }?.let { java.util.Locale.forLanguageTag(it).displayLanguage }.orEmpty()))
                        mime.startsWith("text/") || mime.startsWith("application/") && "sub" in mime -> f = f.copy(subtitles = f.subtitles + 1)
                    }
                }
            } finally { x.release() }
        }
        return f
    }
}
