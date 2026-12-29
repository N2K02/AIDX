@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.aidx.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Size
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HomePage(recent: List<RecentVideo>, modifier: Modifier, wantsLink: MutableState<Boolean>, guarded: (() -> Unit) -> Unit, play: (List<RecentVideo>, String, Boolean) -> Unit, onNetwork: () -> Unit, onPrivate: () -> Unit, onRemove: (RecentVideo) -> Unit, onChange: () -> Unit) {
    val context = LocalContext.current
    val library = remember(context) { VideoLibrary(context) }
    val marks = remember(context) { Marks(context) }
    var allowed by remember { mutableStateOf(library.allowed()) }
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { allowed = library.allowed(); refresh++; onPauseOrDispose { } }
    val all by produceState<List<LibraryVideo>?>(null, allowed, refresh) {
        value = if (allowed) withContext(Dispatchers.IO) { LibraryRules.visible(runCatching { library.load() }.getOrDefault(emptyList()), AppSettings(context).hiddenFolders) } else emptyList()
    }
    val musicLibrary = remember(context) { MusicLibrary(context) }
    /** Music in place of videos. */
    var music by rememberSaveable { mutableStateOf(false) }
    val songs by produceState<List<LibraryVideo>?>(null, music, refresh) { if (music) value = withContext(Dispatchers.IO) { runCatching { musicLibrary.load().map { it.card } }.getOrDefault(emptyList()) } }
    val videos = if (music) songs.orEmpty() else all.orEmpty()
    val lists = remember(context) { Playlists(context) }
    var listNames by remember(refresh) { mutableStateOf(lists.names()) }
    var playlist by rememberSaveable { mutableStateOf<String?>(null) }
    /** Videos ticked for one common action. */
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var adding by remember { mutableStateOf<List<RecentVideo>?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = picked.isNotEmpty() || playlist != null) { if (picked.isNotEmpty()) picked = emptySet() else playlist = null }
    val scope = rememberCoroutineScope()
    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(LibrarySort.NEWEST) }
    var wide by rememberSaveable { mutableStateOf(false) }
    var favourites by remember { mutableStateOf(marks.favourites()) }
    var onlyFavourites by rememberSaveable { mutableStateOf(false) }
    var watched by remember(refresh) { mutableStateOf(marks.watched()) }
    /** The video whose menu is open. */
    var held by remember { mutableStateOf<RecentVideo?>(null) }
    val series = remember(videos) { if (music) emptyList() else SeriesRules.group(videos) }
    val folders = remember(videos) { LibraryRules.folders(videos) }
    var openSeries by rememberSaveable { mutableStateOf<String?>(null) }
    /** An episode plays with its series behind it, everything else with the list it was chosen from. */
    fun playVideo(uri: String, list: List<LibraryVideo>, soundOnly: Boolean = false) = play((SeriesRules.of(series, uri)?.episodes?.map { it.second }?.takeIf { playlist == null } ?: list).map { RecentVideo(it.uri, it.title) }, uri, soundOnly)
    val shown = remember(videos, folder, query, sort, onlyFavourites, favourites, playlist, listNames, refresh) {
        val list = playlist
        if (list != null) { val known = (all.orEmpty() + songs.orEmpty()).associateBy { it.uri }; lists.items(list).map { known[it.uri] ?: LibraryVideo(it.uri, it.title, "", it.durationMs, 0, 0, 0) }.filter { v -> query.lowercase().split(' ').all { it in v.title.lowercase() } } }
        else LibraryRules.view(if (onlyFavourites) videos.filter { it.uri in favourites } else videos, folder?.takeIf { f -> videos.any { it.folder == f } }, query, sort)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = library.allowed(); refresh++ }
    val askMusic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { music = it; folder = null; if (!it) say("Android needs your permission to list music") }
    /** Keeps the entries of a playlist file under its name and shows them. */
    fun keep(name: String, found: List<RecentVideo>) {
        if (found.isEmpty()) { say("This playlist has no addresses AIDX can open"); return }
        val n = lists.free(name); lists.set(n, found); listNames = lists.names(); query = ""; playlist = n
        say(if (found.size == 1) "1 entry in $n" else "${found.size} entries in $n")
    }
    fun openLink(url: String) {
        if (!M3u.isList(url)) { play(listOf(RecentVideo(url, StreamLink.title(url))), url, false); return }
        scope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { WebText.read(url, 8_000_000) }.getOrNull() }
            if (text == null || M3u.isStream(text)) play(listOf(RecentVideo(url, StreamLink.title(url))), url, false) else keep(M3u.name(url), M3u.read(text, url))
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = PlayerActivity.displayName(context, uri)
            if (M3u.isList(name)) scope.launch {
                val text = withContext(Dispatchers.IO) { runCatching { Reading.text(context, uri, 8_000_000) }.getOrDefault("") }
                keep(M3u.name(name), M3u.read(text))
            } else {
                runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                play(listOf(RecentVideo(uri.toString(), name)), uri.toString(), false)
            }
        }
    }
    var exporting by rememberSaveable { mutableStateOf("") }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        val text = M3u.write(lists.items(exporting))
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(text.toByteArray()) } }.isSuccess }
            say(if (ok) "Playlist saved" else "The playlist could not be saved")
        }
    }
    val bin = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == android.app.Activity.RESULT_OK) { val recents = RecentVideos(context); picked.forEach(recents::remove); picked = emptySet(); refresh++; onChange(); say("Moved to the bin. Android deletes them after 30 days.") }
    }
    val full: androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }

    LazyVerticalGrid(
        columns = if (wide) GridCells.Fixed(1) else GridCells.Adaptive(164.dp), modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Music and playlists start at the top instead of below the videos.
        val videosFirst = !music && playlist == null
        val newest = recent.firstOrNull().takeIf { videosFirst }
        // A finished episode makes room for the one after it.
        val follow = newest?.takeIf { it.uri in watched }?.let { SeriesRules.of(series, it.uri) }?.let { SeriesRules.next(it, watched, recent) }
        if (newest != null) item(key = "hero", span = full) {
            val v = follow?.let { f -> recent.firstOrNull { it.uri == f.uri } ?: RecentVideo(f.uri, f.title) } ?: newest
            Hero(context, v, if (follow == null) "Continue watching" else "Next episode", Modifier.animateItem(), onPlay = { playVideo(v.uri, listOfNotNull(follow).ifEmpty { listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0)) }) }, onRemove = { onRemove(newest) }, onHold = { held = v })
        }
        if (videosFirst && recent.size > 1) item(key = "recent", span = full) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(recent.drop(1).take(RecentCodec.SHOWN - 1), key = { it.uri }) { v ->
                    VideoCard(context, v.uri, v.title, null, v.progress, null, Modifier.width(168.dp).animateItem(), onHold = { held = v }) { playVideo(v.uri, listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0))) }
                }
            }
        }
        item(key = "sources", span = full) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Source(Icons.Rounded.FolderOpen, "File", Modifier.weight(1f)) { picker.launch(arrayOf("video/*", "audio/*", "application/x-mpegurl", "application/vnd.apple.mpegurl", "application/octet-stream")) }
                Source(Icons.Rounded.Link, "Link", Modifier.weight(1f)) { guarded { wantsLink.value = true } }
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
        if (videosFirst && series.isNotEmpty()) item(key = "series", span = full) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(series, key = { it.show + it.episodes.first().second.uri }) { s ->
                    val now = SeriesRules.next(s, watched, recent)
                    VideoCard(context, (now ?: s.episodes.first().second).uri, s.show, null, s.episodes.count { it.second.uri in watched }.toFloat() / s.episodes.size, null, Modifier.width(168.dp).animateItem(), detail = now?.let { n -> "Next: " + s.episodes.first { it.second.uri == n.uri }.first.label } ?: "All watched") { openSeries = s.episodes.first().second.uri }
                }
            }
        }
        item(key = "search", span = full) {
            TextField(
                query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, shape = CircleShape, placeholder = { Text("Search ${if (playlist == null) videos.size else shown.size} ${if (playlist != null) "entries" else if (music) "songs" else "videos"}") },
                colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "Clear search") } },
            )
        }
        if (picked.isNotEmpty()) item(key = "picked", span = full) {
            val chosen = shown.filter { it.uri in picked }.map { RecentVideo(it.uri, it.title) }
            Card(shape = RoundedCornerShape(22.dp)) {
                Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { picked = emptySet() }) { Icon(Icons.Rounded.Close, "Stop selecting") }
                    Text("${chosen.size}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = { picked = shown.mapTo(HashSet()) { it.uri } }) { Icon(Icons.Rounded.SelectAll, "Select all") }
                    IconButton(enabled = chosen.isNotEmpty(), onClick = { picked = emptySet(); play(chosen, chosen[0].uri, false) }) { Icon(Icons.Rounded.PlayArrow, "Play selected") }
                    IconButton(enabled = chosen.isNotEmpty(), onClick = { adding = chosen }) { Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, "Add selected to playlist") }
                    IconButton(enabled = chosen.isNotEmpty(), onClick = { VideoSharing.share(context, chosen) }) { Icon(Icons.Rounded.Share, "Share selected") }
                    if (Build.VERSION.SDK_INT >= 30 && playlist == null) IconButton(enabled = chosen.size in 1..2000, onClick = { guarded {
                        bin.launch(IntentSenderRequest.Builder(MediaStore.createTrashRequest(context.contentResolver, chosen.map { Uri.parse(it.uri) }, true).intentSender).build())
                    } }) { Icon(Icons.Rounded.Delete, "Move selected to bin", tint = MaterialTheme.colorScheme.error) }
                }
            }
        }
        item(key = "filters", span = full) {
            // Lazy, because music has a chip for every album.
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                item { FilledTonalIconButton(onClick = { wide = !wide }) { Icon(if (wide) Icons.Rounded.GridView else Icons.Rounded.ViewAgenda, if (wide) "Show as grid" else "Show large") } }
                item { FilterChip(selected = music, onClick = { playlist = null; folder = null; picked = emptySet(); if (music) music = false else if (musicLibrary.allowed()) music = true else askMusic.launch(MusicLibrary.permission) }, label = { Text("Music") }, leadingIcon = { Icon(Icons.Rounded.MusicNote, null) }) }
                val open = playlist
                items(if (open == null) listNames else listOf(open), key = { "list $it" }) { n -> FilterChip(selected = open == n, onClick = { picked = emptySet(); playlist = if (open == n) null else n }, label = { Text(n) }, leadingIcon = { Icon(Icons.AutoMirrored.Rounded.PlaylistPlay, null) }) }
                if (open != null) {
                    item { AssistChip(onClick = { editing = open }, label = { Text("Edit") }, leadingIcon = { Icon(Icons.Rounded.Edit, null) }) }
                    item { AssistChip(onClick = { exporting = open; exporter.launch("$open.m3u") }, label = { Text("Save as file") }, leadingIcon = { Icon(Icons.Rounded.Save, null) }) }
                    return@LazyRow
                }
                item { AssistChip(onClick = { sort = LibrarySort.entries[(sort.ordinal + 1) % LibrarySort.entries.size] }, label = { Text(sort.label) }, leadingIcon = { Icon(Icons.Rounded.SwapVert, "Sort by") }) }
                item { FilterChip(selected = onlyFavourites, onClick = { onlyFavourites = !onlyFavourites }, label = { Text("Favourites") }, leadingIcon = { Icon(Icons.Rounded.Star, null) }) }
                item { FilterChip(selected = folder == null, onClick = { folder = null }, label = { Text("All") }) }
                items(folders, key = { "folder $it" }) { f -> FilterChip(selected = folder == f, onClick = { folder = f }, label = { Text(f) }) }
            }
        }
        if (if (music) songs == null else all == null) item(key = "loading", span = full) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (shown.isEmpty()) item(key = "empty", span = full) {
            Text(if (playlist != null && query.isEmpty()) "This playlist is empty. Press and hold a video to add it." else if (query.isEmpty() && !onlyFavourites) (if (music) "No music found." else "No videos found.") else "Nothing matches.", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(shown, key = { it.uri }) { v ->
            VideoCard(
                context, v.uri, v.title, v, recent.firstOrNull { it.uri == v.uri }?.progress ?: 0f,
                favourite = (v.uri in favourites) to { favourites = MarkRules.toggle(favourites, v.uri); marks.setFavourites(favourites) },
                modifier = Modifier.animateItem().then(if (v.uri in picked) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(20.dp)) else Modifier),
                onHold = { if (picked.isNotEmpty()) picked = picked.toggled(v.uri) else held = recent.firstOrNull { it.uri == v.uri }?.copy(title = v.title) ?: RecentVideo(v.uri, v.title) },
            ) { if (picked.isNotEmpty()) picked = picked.toggled(v.uri) else playVideo(v.uri, shown) }
        }
    }
    openSeries?.let { first -> SeriesRules.of(series, first) }?.let { s ->
        SeriesSheet(s, watched, recent, onDismiss = { openSeries = null }, onMark = { uri, on -> marks.setWatched(uri, on); watched = marks.watched() }) { uri -> openSeries = null; playVideo(uri, emptyList()) }
    }
    held?.let { v ->
        VideoMenu(v, videos.firstOrNull { it.uri == v.uri }, recent.any { it.uri == v.uri }, marks, onDismiss = { held = null }, onChange = { favourites = marks.favourites(); refresh++; onChange() },
            playlist = playlist?.takeIf { shown.any { it.uri == v.uri } }, onSelect = if (shown.any { it.uri == v.uri }) ({ picked = setOf(v.uri) }) else null, guarded = guarded) { soundOnly ->
            playVideo(v.uri, shown.takeIf { list -> list.any { it.uri == v.uri } } ?: listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0)), soundOnly)
        }
    }
    if (wantsLink.value) LinkDialog(onDismiss = { wantsLink.value = false }) { url -> wantsLink.value = false; openLink(url) }
    adding?.let { list -> PlaylistDialog(list, onDismiss = { adding = null }) { adding = null; picked = emptySet(); listNames = lists.names(); say(it) } }
    editing?.let { n ->
        var name by remember(n) { mutableStateOf(n) }
        val taken = name.trim() != n && name.trim() in listNames
        AlertDialog(
            onDismissRequest = { editing = null }, title = { Text("Playlist") },
            text = { OutlinedTextField(name, { name = it.take(60) }, singleLine = true, label = { Text("Name") }, isError = taken, supportingText = if (taken) ({ Text("This name exists already") }) else null) },
            confirmButton = { TextButton(enabled = name.isNotBlank() && !taken, onClick = { lists.rename(n, name.trim()); listNames = lists.names(); playlist = name.trim(); editing = null }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { lists.delete(n); listNames = lists.names(); playlist = null; editing = null }) { Text("Delete playlist", color = MaterialTheme.colorScheme.error) } },
        )
    }
}

private fun Set<String>.toggled(uri: String) = if (uri in this) this - uri else this + uri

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
        picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Icon(if (MusicFiles.isMusic(uri)) Icons.Rounded.MusicNote else Icons.Rounded.Movie, null, Modifier.size(36.dp), tint = Color(0x88FFFFFF))
    }
}

@Composable
private fun LinkDialog(onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val url = StreamLink.parse(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open link") },
        text = { OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("https://…") }, supportingText = { Text("Video files, HLS, DASH, RTSP and M3U playlists") }) },
        confirmButton = { TextButton(enabled = url != null, onClick = { url?.let(onOpen) }) { Text("Play") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
