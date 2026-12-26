package com.aidx.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun HomePage(recent: List<RecentVideo>, modifier: Modifier, play: (List<RecentVideo>, String) -> Unit, onNetwork: () -> Unit, onRemove: (RecentVideo) -> Unit) {
    val context = LocalContext.current
    val library = remember(context) { VideoLibrary(context) }
    var allowed by remember { mutableStateOf(library.allowed()) }
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { allowed = library.allowed(); refresh++; onPauseOrDispose { } }
    val all by produceState(emptyList<LibraryVideo>(), allowed, refresh) {
        value = if (allowed) withContext(Dispatchers.IO) { runCatching { library.load() }.getOrDefault(emptyList()) } else emptyList()
    }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(LibrarySort.NEWEST) }
    val marks = remember(context) { Marks(context) }
    var favourites by remember { mutableStateOf(marks.favourites()) }
    var onlyFavourites by rememberSaveable { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf(false) }
    val shown = remember(all, folder, query, sort, onlyFavourites, favourites) {
        LibraryRules.view(if (onlyFavourites) all.filter { it.uri in favourites } else all, folder?.takeIf { f -> all.any { it.folder == f } }, query, sort)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = library.allowed(); refresh++ }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            play(listOf(RecentVideo(uri.toString(), PlayerActivity.displayName(context, uri))), uri.toString())
        }
    }

    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { picker.launch(arrayOf("video/*")) }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.FolderOpen, null); Spacer(Modifier.width(8.dp)); Text("Open file")
                }
                FilledTonalButton(onClick = { link = true }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Link, null); Spacer(Modifier.width(8.dp)); Text("Open link")
                }
            }
        }
        item {
            FilledTonalButton(onClick = onNetwork, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Lan, null); Spacer(Modifier.width(8.dp)); Text("Network folders")
            }
        }
        if (recent.isNotEmpty()) {
            item { Text("Recent", style = MaterialTheme.typography.titleMedium) }
            items(recent.take(4), key = { "recent:" + it.uri }) { v ->
                ListItem(
                    headlineContent = { Text(v.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { LinearProgressIndicator(progress = { v.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) },
                    leadingContent = { Icon(Icons.Rounded.PlayCircle, null) },
                    trailingContent = { IconButton(onClick = { onRemove(v) }) { Icon(Icons.Rounded.Close, "Remove ${v.title}") } },
                    modifier = Modifier.clickable { play(listOf(v), v.uri) },
                )
            }
        }
        item { Text("On this phone", style = MaterialTheme.typography.titleMedium) }
        if (!allowed) {
            item {
                Text("Allow access to list the videos stored on your phone.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { ask.launch(VideoLibrary.permissions) }) { Text("Allow") }
            }
            return@LazyColumn
        }
        item {
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Search videos") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "Clear search") } },
            )
        }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(
                    onClick = { sort = LibrarySort.entries[(sort.ordinal + 1) % LibrarySort.entries.size] },
                    label = { Text(sort.label) }, leadingIcon = { Icon(Icons.Rounded.Sort, "Sort by") },
                )
                FilterChip(selected = onlyFavourites, onClick = { onlyFavourites = !onlyFavourites }, label = { Text("Favourites") })
                FilterChip(selected = folder == null, onClick = { folder = null }, label = { Text("All folders") })
                LibraryRules.folders(all).forEach { f -> FilterChip(selected = folder == f, onClick = { folder = f }, label = { Text(f) }) }
            }
        }
        if (shown.isEmpty()) item { Text(if (query.isEmpty()) "No videos found." else "No videos match.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        items(shown, key = { it.uri }) { v ->
            ListItem(
                headlineContent = { Text(v.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text(LibraryRules.detail(v)) },
                leadingContent = { Thumbnail(context, v.uri) },
                trailingContent = {
                    val on = v.uri in favourites
                    IconButton(onClick = { favourites = MarkRules.toggle(favourites, v.uri); marks.setFavourites(favourites) }) {
                        Icon(if (on) Icons.Rounded.Star else Icons.Rounded.StarBorder, if (on) "Remove from favourites" else "Add to favourites")
                    }
                },
                modifier = Modifier.clickable { play(shown.map { RecentVideo(it.uri, it.title) }, v.uri) },
            )
        }
    }
    if (link) LinkDialog(onDismiss = { link = false }) { url -> link = false; play(listOf(RecentVideo(url, StreamLink.title(url))), url) }
}

@Composable
private fun LinkDialog(onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val url = StreamLink.parse(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open link") },
        text = {
            OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("https://…") },
                supportingText = { Text("Direct video files, HLS, DASH and RTSP") })
        },
        confirmButton = { TextButton(enabled = url != null, onClick = { url?.let(onOpen) }) { Text("Play") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Thumbnail(context: Context, uri: String) {
    val picture by produceState<Bitmap?>(null, uri) {
        if (Build.VERSION.SDK_INT >= 29) value = withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(Uri.parse(uri), Size(240, 136), null) }.getOrNull()
        }
    }
    Box(Modifier.size(96.dp, 54.dp).clip(MaterialTheme.shapes.small), contentAlignment = androidx.compose.ui.Alignment.Center) {
        picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Icon(Icons.Rounded.VideoFile, null)
    }
}
