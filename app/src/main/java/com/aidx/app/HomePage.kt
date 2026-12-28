@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun HomePage(recent: List<RecentVideo>, modifier: Modifier, play: (List<RecentVideo>, String) -> Unit, onNetwork: () -> Unit, onPrivate: () -> Unit, onRemove: (RecentVideo) -> Unit, onChange: () -> Unit) {
    val context = LocalContext.current
    val library = remember(context) { VideoLibrary(context) }
    val marks = remember(context) { Marks(context) }
    var allowed by remember { mutableStateOf(library.allowed()) }
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { allowed = library.allowed(); refresh++; onPauseOrDispose { } }
    val all by produceState<List<LibraryVideo>?>(null, allowed, refresh) {
        value = if (allowed) withContext(Dispatchers.IO) { runCatching { library.load() }.getOrDefault(emptyList()) } else emptyList()
    }
    val videos = all.orEmpty()
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(LibrarySort.NEWEST) }
    var wide by rememberSaveable { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf(false) }
    var favourites by remember { mutableStateOf(marks.favourites()) }
    var onlyFavourites by rememberSaveable { mutableStateOf(false) }
    var watched by remember(refresh) { mutableStateOf(marks.watched()) }
    /** The video whose menu is open. */
    var held by remember { mutableStateOf<RecentVideo?>(null) }
    val series = remember(videos) { SeriesRules.group(videos) }
    var openSeries by rememberSaveable { mutableStateOf<String?>(null) }
    /** An episode plays with its series behind it, everything else with the list it was chosen from. */
    fun playVideo(uri: String, list: List<LibraryVideo>) = play((SeriesRules.of(series, uri)?.episodes?.map { it.second } ?: list).map { RecentVideo(it.uri, it.title) }, uri)
    val shown = remember(videos, folder, query, sort, onlyFavourites, favourites) {
        LibraryRules.view(if (onlyFavourites) videos.filter { it.uri in favourites } else videos, folder?.takeIf { f -> videos.any { it.folder == f } }, query, sort)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = library.allowed(); refresh++ }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            play(listOf(RecentVideo(uri.toString(), PlayerActivity.displayName(context, uri))), uri.toString())
        }
    }
    val full: androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }

    LazyVerticalGrid(
        columns = if (wide) GridCells.Fixed(1) else GridCells.Adaptive(164.dp), modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val newest = recent.firstOrNull()
        // A finished episode makes room for the one after it.
        val follow = newest?.takeIf { it.uri in watched }?.let { SeriesRules.of(series, it.uri) }?.let { SeriesRules.next(it, watched, recent) }
        if (newest != null) item(key = "hero", span = full) {
            val v = follow?.let { f -> recent.firstOrNull { it.uri == f.uri } ?: RecentVideo(f.uri, f.title) } ?: newest
            Hero(context, v, if (follow == null) "Continue watching" else "Next episode", Modifier.animateItem(), onPlay = { playVideo(v.uri, listOfNotNull(follow).ifEmpty { listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0)) }) }, onRemove = { onRemove(newest) }, onHold = { held = v })
        }
        if (recent.size > 1) item(key = "recent", span = full) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(recent.drop(1).take(RecentCodec.SHOWN - 1), key = { it.uri }) { v ->
                    VideoCard(context, v.uri, v.title, null, v.progress, null, Modifier.width(168.dp).animateItem(), onHold = { held = v }) { playVideo(v.uri, listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0))) }
                }
            }
        }
        item(key = "sources", span = full) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Source(Icons.Rounded.FolderOpen, "File", Modifier.weight(1f)) { picker.launch(arrayOf("video/*")) }
                Source(Icons.Rounded.Link, "Link", Modifier.weight(1f)) { link = true }
                Source(Icons.Rounded.Lan, "Network", Modifier.weight(1f), onNetwork)
                Source(Icons.Rounded.Lock, "Private", Modifier.weight(1f), onPrivate)
            }
        }
        if (!allowed) {
            item(key = "allow", span = full) {
                Card(shape = RoundedCornerShape(24.dp)) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Your videos, all in one place", style = MaterialTheme.typography.titleLarge)
                        Text("Allow access to list the videos stored on your phone.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick = { ask.launch(VideoLibrary.permissions) }) { Text("Allow") }
                    }
                }
            }
            return@LazyVerticalGrid
        }
        if (series.isNotEmpty()) item(key = "series", span = full) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(series, key = { it.show + it.episodes.first().second.uri }) { s ->
                    val now = SeriesRules.next(s, watched, recent)
                    VideoCard(context, (now ?: s.episodes.first().second).uri, s.show, null, s.episodes.count { it.second.uri in watched }.toFloat() / s.episodes.size, null, Modifier.width(168.dp).animateItem(), detail = now?.let { n -> "Next: " + s.episodes.first { it.second.uri == n.uri }.first.label } ?: "All watched") { openSeries = s.episodes.first().second.uri }
                }
            }
        }
        item(key = "search", span = full) {
            TextField(
                query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, shape = CircleShape, placeholder = { Text("Search ${videos.size} videos") },
                colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "Clear search") } },
            )
        }
        item(key = "filters", span = full) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalIconButton(onClick = { wide = !wide }) { Icon(if (wide) Icons.Rounded.GridView else Icons.Rounded.ViewAgenda, if (wide) "Show as grid" else "Show large") }
                AssistChip(onClick = { sort = LibrarySort.entries[(sort.ordinal + 1) % LibrarySort.entries.size] }, label = { Text(sort.label) }, leadingIcon = { Icon(Icons.Rounded.SwapVert, "Sort by") })
                FilterChip(selected = onlyFavourites, onClick = { onlyFavourites = !onlyFavourites }, label = { Text("Favourites") }, leadingIcon = { Icon(Icons.Rounded.Star, null) })
                FilterChip(selected = folder == null, onClick = { folder = null }, label = { Text("All") })
                LibraryRules.folders(videos).forEach { f -> FilterChip(selected = folder == f, onClick = { folder = f }, label = { Text(f) }) }
            }
        }
        if (all == null) item(key = "loading", span = full) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (shown.isEmpty()) item(key = "empty", span = full) {
            Text(if (query.isEmpty() && !onlyFavourites) "No videos found." else "No videos match.", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(shown, key = { it.uri }) { v ->
            VideoCard(
                context, v.uri, v.title, v, recent.firstOrNull { it.uri == v.uri }?.progress ?: 0f,
                favourite = (v.uri in favourites) to { favourites = MarkRules.toggle(favourites, v.uri); marks.setFavourites(favourites) },
                modifier = Modifier.animateItem(), onHold = { held = recent.firstOrNull { it.uri == v.uri }?.copy(title = v.title) ?: RecentVideo(v.uri, v.title) },
            ) { playVideo(v.uri, shown) }
        }
    }
    openSeries?.let { first -> SeriesRules.of(series, first) }?.let { s ->
        SeriesSheet(s, watched, recent, onDismiss = { openSeries = null }, onMark = { uri, on -> marks.setWatched(uri, on); watched = marks.watched() }) { uri -> openSeries = null; playVideo(uri, emptyList()) }
    }
    held?.let { v ->
        VideoMenu(v, videos.firstOrNull { it.uri == v.uri }, recent.any { it.uri == v.uri }, marks, onDismiss = { held = null }, onChange = { favourites = marks.favourites(); refresh++; onChange() }) {
            playVideo(v.uri, shown.takeIf { list -> list.any { it.uri == v.uri } } ?: listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0)))
        }
    }
    if (link) LinkDialog(onDismiss = { link = false }) { url -> link = false; play(listOf(RecentVideo(url, StreamLink.title(url))), url) }
}

/** All episodes in order. The tick says that one was watched and can be set by hand. */
@Composable
private fun SeriesSheet(s: Series, watched: Set<String>, recent: List<RecentVideo>, onDismiss: () -> Unit, onMark: (String, Boolean) -> Unit, play: (String) -> Unit) = ModalBottomSheet(onDismissRequest = onDismiss) {
    val next = SeriesRules.next(s, watched, recent)
    Text(s.show, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
    LazyColumn(contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
        items(s.episodes, key = { it.second.uri }) { (e, v) ->
            val seen = v.uri in watched
            val progress = recent.firstOrNull { it.uri == v.uri }?.progress ?: 0f
            ListItem(
                headlineContent = { Text(if (s.seasons.size > 1) e.label else "Episode ${e.number}", color = if (v == next) MaterialTheme.colorScheme.primary else Color.Unspecified) },
                supportingContent = { Column { Text(listOfNotNull(TimeText.clock(v.durationMs).takeIf { v.durationMs > 0 }, "continue here".takeIf { v == next }).joinToString(" · ")); if (progress > 0 && !seen) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) } },
                trailingContent = { IconButton(onClick = { onMark(v.uri, !seen) }) { Icon(if (seen) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, if (seen) "Mark ${e.label} as not watched" else "Mark ${e.label} as watched", tint = if (seen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) } },
                modifier = Modifier.clickable { play(v.uri) },
            )
        }
    }
}

@Composable
private fun Hero(context: Context, v: RecentVideo, label: String, modifier: Modifier, onPlay: () -> Unit, onRemove: () -> Unit, onHold: () -> Unit) = Card(modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).combinedClickable(onLongClickLabel = "Options", onLongClick = onHold, onClick = onPlay), shape = RoundedCornerShape(28.dp)) {
    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
        Picture(context, v.uri, v.title, 960)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color(0xDD000000))))
        IconButton(onClick = onRemove, modifier = Modifier.align(Alignment.TopEnd), colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White)) { Icon(Icons.Rounded.Close, "Remove ${v.title} from recent") }
        Row(Modifier.align(Alignment.BottomStart).padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(label, color = Color(0xCCFFFFFF), style = MaterialTheme.typography.labelLarge)
                Text(v.title, color = Color.White, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (v.progress > 0) LinearProgressIndicator(progress = { v.progress }, modifier = Modifier.fillMaxWidth(0.8f), color = MaterialTheme.colorScheme.primaryContainer, trackColor = Color(0x55FFFFFF))
            }
            Spacer(Modifier.width(12.dp))
            Box(Modifier.size(56.dp).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.PlayArrow, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}

@Composable
private fun Source(icon: ImageVector, label: String, modifier: Modifier, click: () -> Unit) = Surface(onClick = click, modifier = modifier, shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
    Column(Modifier.padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, null); Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun VideoCard(context: Context, uri: String, title: String, info: LibraryVideo?, progress: Float, favourite: Pair<Boolean, () -> Unit>?, modifier: Modifier, detail: String = "", onHold: (() -> Unit)? = null, play: () -> Unit) =
    Card(modifier = modifier.clip(RoundedCornerShape(20.dp)).combinedClickable(onLongClickLabel = if (onHold == null) null else "Options", onLongClick = onHold, onClick = play), shape = RoundedCornerShape(20.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
            Picture(context, uri, title, 480)
            if (info != null && info.durationMs > 0) Text(
                TimeText.clock(info.durationMs), color = Color.White, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).background(Color(0xAA000000), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
            )
            favourite?.let { (on, toggle) ->
                IconButton(onClick = toggle, modifier = Modifier.align(Alignment.TopEnd), colors = IconButtonDefaults.iconButtonColors(contentColor = if (on) Color(0xFFFFD54F) else Color.White)) {
                    Icon(if (on) Icons.Rounded.Star else Icons.Rounded.StarBorder, if (on) "Remove from favourites" else "Add to favourites")
                }
            }
            if (progress > 0) LinearProgressIndicator(progress = { progress }, modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp))
        }
        Column(Modifier.padding(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (info != null) Text(LibraryRules.detail(info.copy(durationMs = 0)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }

/** The video's own picture, or a colour that always belongs to the same title. */
@Composable
private fun Picture(context: Context, uri: String, title: String, width: Int) {
    val picture by produceState<Bitmap?>(null, uri) {
        if (Build.VERSION.SDK_INT >= 29 && uri.startsWith("content:")) value = withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(Uri.parse(uri), Size(width, width * 9 / 16), null) }.getOrNull()
        }
    }
    val hue = AmbientRules.hue(title)
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color.hsv(hue, 0.55f, 0.55f), Color.hsv((hue + 50) % 360, 0.6f, 0.3f)))), contentAlignment = Alignment.Center) {
        picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Icon(Icons.Rounded.Movie, null, Modifier.size(36.dp), tint = Color(0x88FFFFFF))
    }
}

@Composable
private fun LinkDialog(onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val url = StreamLink.parse(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open link") },
        text = { OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("https://…") }, supportingText = { Text("Direct video files, HLS, DASH and RTSP") }) },
        confirmButton = { TextButton(enabled = url != null, onClick = { url?.let(onOpen) }) { Text("Play") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
