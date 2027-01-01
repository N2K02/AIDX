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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HomePage(recent: List<RecentVideo>, modifier: Modifier, wantsLink: MutableState<Boolean>, wantsList: MutableState<String?>, guarded: (() -> Unit) -> Unit, play: (List<RecentVideo>, String, Boolean) -> Unit, onNetwork: () -> Unit, onPrivate: () -> Unit, onRemove: (RecentVideo) -> Unit, onChange: () -> Unit) {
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
    /** The part of a channel list that is shown, such as one country. */
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    /** A list is being loaded: from where, and the work that can be stopped. */
    var loading by remember { mutableStateOf<Pair<String, Job>?>(null) }
    /** What went wrong with a list, and how to try again. */
    var trouble by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    /** A channel that is a web page instead of a stream. */
    var webPage by remember { mutableStateOf<LibraryVideo?>(null) }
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
    var videoList by rememberSaveable { mutableStateOf(false) }
    var musicList by rememberSaveable { mutableStateOf(true) }
    var playlistList by rememberSaveable { mutableStateOf(true) }
    val wide = libraryUsesList(playlist != null, music, videoList, musicList, playlistList)
    fun toggleLayout() { when { playlist != null -> playlistList = !playlistList; music -> musicList = !musicList; else -> videoList = !videoList } }
    var recentExpanded by rememberSaveable { mutableStateOf(false) }
    var seriesExpanded by rememberSaveable { mutableStateOf(false) }
    var sortExpanded by remember { mutableStateOf(false) }
    var playlistsExpanded by remember { mutableStateOf(false) }
    var favourites by remember { mutableStateOf(marks.favourites()) }
    var onlyFavourites by rememberSaveable { mutableStateOf(false) }
    val silent = remember(refresh) { marks.silent() }
    var watched by remember(refresh) { mutableStateOf(marks.watched()) }
    /** The video whose menu is open. */
    var held by remember { mutableStateOf<RecentVideo?>(null) }
    val series = remember(videos) { if (music) emptyList() else SeriesRules.group(videos) }
    val folders = remember(videos) { LibraryRules.folders(videos) }
    var openSeries by rememberSaveable { mutableStateOf<String?>(null) }
    /** An episode plays with its series behind it, everything else with the list it was chosen from. */
    fun playVideo(uri: String, list: List<LibraryVideo>, soundOnly: Boolean = false) = play((SeriesRules.of(series, uri)?.episodes?.map { it.second }?.takeIf { playlist == null } ?: if (playlist != null && list.any { it.folder.isNotEmpty() }) ChannelRules.queue(list, uri) else list).map { RecentVideo(it.uri, it.title) }, uri, soundOnly)
    /** What the open playlist holds. A channel's group stands in place of the folder. Read beside the page: such lists can be long. */
    val entries by produceState<Pair<String, List<LibraryVideo>>?>(null, playlist, refresh, all, songs) {
        val name = playlist
        if (value?.first != name) value = null
        if (name != null) value = name to withContext(Dispatchers.Default) {
            val known = (all.orEmpty() + songs.orEmpty()).associateBy { it.uri }
            lists.load(name).channels.map { c -> known[c.uri]?.copy(folder = c.group, logo = c.logo) ?: LibraryVideo(c.uri, c.title, c.group, c.durationMs, 0, 0, 0, c.logo) }
        }
    }
    val groups = remember(entries) { ChannelRules.groups(entries?.second.orEmpty()) }
    val shown = remember(videos, folder, query, sort, onlyFavourites, favourites, playlist, entries, group) {
        if (playlist != null) ChannelRules.view(entries?.takeIf { it.first == playlist }?.second.orEmpty(), group?.takeIf { g -> groups.any { it.first == g } }, query)
        else LibraryRules.view(if (onlyFavourites) videos.filter { it.uri in favourites } else videos, folder?.takeIf { f -> videos.any { it.folder == f } }, query, sort)
    }
    val rows = remember(shown, group, groups) { if (groups.isEmpty()) emptyList() else ChannelRules.rows(shown, titles = group == null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = library.allowed(); refresh++ }
    val askMusic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) { music = true; playlist = null; group = null; folder = null; picked = emptySet(); query = "" } else say("Android needs your permission to list music") }
    /** Keeps the entries of a playlist file under its name and shows them. */
    fun show(name: String) { listNames = lists.names(); refresh++; query = ""; picked = emptySet(); if (playlist != name) group = null; music = false; playlist = name }
    fun take(from: String, again: () -> Unit, stream: () -> Unit, look: () -> Opened) {
        loading?.second?.cancel()
        loading = from to scope.launch {
            val found = withContext(Dispatchers.IO) { look() }
            val name = if (found is Opened.Listed) withContext(Dispatchers.IO) { runCatching { lists.keep(found.name, found.list) }.getOrNull() } else ""
            loading = null
            if (name == null) { say("The list could not be stored. Is the phone full?"); return@launch }
            when (found) {
                is Opened.Listed -> { show(name); say(ChannelRules.summary(name, found.list)) }
                is Opened.Failed -> trouble = found.why to again
                Opened.Stream -> stream()
            }
        }
    }
    fun openLink(url: String) {
        val single = { play(listOf(RecentVideo(url, StreamLink.title(url))), url, false) }
        if (M3u.maybe(url)) take(StreamLink.title(url), { openLink(url) }, single) { ListOpener.web(url) } else single()
    }
    LaunchedEffect(wantsList.value) { wantsList.value?.let { wantsList.value = null; if (it in lists.names()) { music = false; show(it) } } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = PlayerActivity.displayName(context, uri)
            val single = {
                runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                play(listOf(RecentVideo(uri.toString(), name)), uri.toString(), false)
            }
            fun open() { take(name, ::open, single) { ListOpener.file(context, uri, name) } }
            if (M3u.maybe(uri.toString(), name, runCatching { context.contentResolver.getType(uri) }.getOrNull())) open() else single()
        }
    }
    var exporting by rememberSaveable { mutableStateOf("") }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        val text = lists.export(exporting)
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(text.toByteArray()) } }.isSuccess }
            say(if (ok) "Playlist saved" else "The playlist could not be saved")
        }
    }
    val bin = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == android.app.Activity.RESULT_OK) { val recents = RecentVideos(context); picked.forEach(recents::remove); picked = emptySet(); refresh++; onChange(); say("Moved to the bin. Android deletes them after 30 days.") }
    }
    val full: androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }

    val compactLibrary = playlist != null || music
    LazyVerticalGrid(
        columns = if (wide || LocalDensity.current.fontScale >= 1.6f) GridCells.Fixed(1) else GridCells.Adaptive(LIBRARY_GRID_MIN_DP.dp), modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(if (compactLibrary) 10.dp else 16.dp),
    ) {
        // Music and playlists start without video history.
        val videosFirst = !music && playlist == null
        val newest = recent.firstOrNull().takeIf { videosFirst }
        // A finished episode makes room for the one after it.
        val follow = newest?.takeIf { it.uri in watched }?.let { SeriesRules.of(series, it.uri) }?.let { SeriesRules.next(it, watched, recent) }
        if (newest != null) item(key = "hero", span = full) {
            val v = follow?.let { f -> recent.firstOrNull { it.uri == f.uri } ?: RecentVideo(f.uri, f.title) } ?: newest
            Hero(context, v, if (follow == null) "Continue watching" else "Next episode", Modifier.animateItem(), onPlay = { playVideo(v.uri, listOfNotNull(follow).ifEmpty { listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0)) }) }, onRemove = { onRemove(newest) }, onHold = { held = v })
        }
        item(key = "sources", span = full) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!compactLibrary) HomeSectionTitle("Open media")
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columns = homeSourceColumns(maxWidth.value, LocalDensity.current.fontScale)
                    val actions = listOf<Triple<ImageVector, String, () -> Unit>>(
                        Triple(Icons.Rounded.FolderOpen, "File", { picker.launch(arrayOf("video/*", "audio/*", "application/x-mpegurl", "application/vnd.apple.mpegurl", "application/octet-stream", "text/plain")) }),
                        Triple(Icons.Rounded.Link, "Link", { guarded { wantsLink.value = true } }),
                        Triple(Icons.Rounded.Lan, "Network", onNetwork),
                        Triple(Icons.Rounded.Lock, "Private", onPrivate),
                    )
                    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            actions.chunked(columns).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    row.forEach { (icon, label, click) ->
                                        Source(icon, label, Modifier.weight(1f), compact = columns == 4, click = click)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (videosFirst && (recent.size > 1 || series.isNotEmpty())) item(key = "shelves", span = full) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 340.dp || LocalDensity.current.fontScale >= 1.3f
                val recentShelf: @Composable (Modifier) -> Unit = { m ->
                    HomeShelf(Icons.Rounded.History, "Recently watched", minOf(recent.size - 1, RecentCodec.SHOWN - 1),
                        recentExpanded, m) { recentExpanded = !recentExpanded; if (recentExpanded) seriesExpanded = false }
                }
                val seriesShelf: @Composable (Modifier) -> Unit = { m ->
                    HomeShelf(Icons.Rounded.VideoLibrary, "Series", series.size, seriesExpanded, m) {
                        seriesExpanded = !seriesExpanded; if (seriesExpanded) recentExpanded = false
                    }
                }
                if (stacked) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (recent.size > 1) recentShelf(Modifier.fillMaxWidth())
                    if (series.isNotEmpty()) seriesShelf(Modifier.fillMaxWidth())
                } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (recent.size > 1) recentShelf(Modifier.weight(1f))
                    if (series.isNotEmpty()) seriesShelf(Modifier.weight(1f))
                }
            }
        }
        if (videosFirst && recent.size > 1 && recentExpanded) item(key = "recent", span = full) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(recent.drop(1).take(RecentCodec.SHOWN - 1), key = { it.uri }) { v ->
                    VideoCard(context, v.uri, v.title, null, v.progress, null, Modifier.width(168.dp).animateItem(), onHold = { held = v }) { playVideo(v.uri, listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0))) }
                }
            }
        }
        if (videosFirst && series.isNotEmpty() && seriesExpanded) item(key = "series", span = full) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(series, key = { it.show + it.episodes.first().second.uri }) { s ->
                    val now = SeriesRules.next(s, watched, recent)
                    VideoCard(context, (now ?: s.episodes.first().second).uri, s.show, null, s.episodes.count { it.second.uri in watched }.toFloat() / s.episodes.size, null, Modifier.width(168.dp).animateItem(), detail = now?.let { n -> "Next: " + s.episodes.first { it.second.uri == n.uri }.first.label } ?: "All watched") { openSeries = s.episodes.first().second.uri }
                }
            }
        }
        item(key = "library_modes", span = full) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val count = if (playlist != null) entries?.takeIf { it.first == playlist }?.second?.size else if (music) songs?.size else all?.size
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Library", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    if (count != null && (allowed || music || playlist != null)) Text(libraryCount(count, if (playlist != null) "entry" else if (music) "song" else "video"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End)
                }
                Box {
                    val selected = if (playlist != null) 2 else if (music) 1 else 0
                    val labels = listOf("Videos", "Music", "Playlists")
                    LibraryModeSelector(selected, labels) { index ->
                                when (index) {
                                    0 -> if (music || playlist != null) { music = false; playlist = null; group = null; folder = null; picked = emptySet(); query = "" }
                                    1 -> if (!music || playlist != null) {
                                        if (musicLibrary.allowed()) { music = true; playlist = null; group = null; folder = null; picked = emptySet(); query = "" }
                                        else askMusic.launch(MusicLibrary.permission)
                                    }
                                    else -> playlistsExpanded = true
                                }
                    }
                    DropdownMenu(expanded = playlistsExpanded, onDismissRequest = { playlistsExpanded = false }) {
                        if (listNames.isEmpty()) DropdownMenuItem(text = { Text("No playlists yet") }, onClick = {}, enabled = false)
                        listNames.forEach { n ->
                            DropdownMenuItem(text = { Text(n) }, onClick = { playlistsExpanded = false; show(n) },
                                leadingIcon = { Icon(if (playlist == n) Icons.Rounded.Check else Icons.AutoMirrored.Rounded.PlaylistPlay, null) })
                        }
                    }
                }
                if (allowed || music || playlist != null) {
                    if (playlist != null) Text(checkNotNull(playlist), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    val searchLabel = if (playlist != null) "Search ${shown.size} entries" else if (music) "Search songs" else "Search videos"
                    OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(),
                        singleLine = true, shape = RoundedCornerShape(18.dp), placeholder = { Text(searchLabel) },
                        leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        trailingIcon = if (query.isNotEmpty()) ({ IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "Clear search") } }) else null,
                        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (playlist == null) {
                    LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        item {
                            Box {
                                OutlinedButton(onClick = { sortExpanded = true }, shape = RoundedCornerShape(14.dp), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface)) { Text(sort.label); Icon(Icons.Rounded.KeyboardArrowDown, "Sort", Modifier.size(18.dp)) }
                                DropdownMenu(expanded = sortExpanded, onDismissRequest = { sortExpanded = false }) {
                                    LibrarySort.entries.forEach { choice ->
                                        DropdownMenuItem(text = { Text(choice.label) }, onClick = { sort = choice; sortExpanded = false },
                                            leadingIcon = { if (choice == sort) Icon(Icons.Rounded.Check, null) })
                                    }
                                }
                            }
                        }
                        item { LibraryFilter("Favourites", onlyFavourites, outlined = true, icon = Icons.Rounded.StarBorder) { onlyFavourites = !onlyFavourites } }
                    }
                } else {
                    val open = checkNotNull(playlist)
                    var menu by remember { mutableStateOf(false) }
                    Box(Modifier.weight(1f)) {
                        OutlinedButton(onClick = { menu = true }) {
                            Icon(Icons.Rounded.MoreHoriz, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Playlist actions")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            val source = lists.source(open)
                            if (source.isNotEmpty()) DropdownMenuItem(text = { Text("Refresh") }, onClick = { menu = false; openLink(source) }, leadingIcon = { Icon(Icons.Rounded.Refresh, null) })
                            DropdownMenuItem(text = { Text("Edit") }, onClick = { menu = false; editing = open }, leadingIcon = { Icon(Icons.Rounded.Edit, null) })
                            DropdownMenuItem(text = { Text("Save as file") }, onClick = { menu = false; exporting = open; exporter.launch("$open.m3u") }, leadingIcon = { Icon(Icons.Rounded.Save, null) })
                        }
                    }
                }
                IconButton(onClick = { toggleLayout() }) {
                    Icon(if (wide) Icons.Rounded.GridView else Icons.Rounded.ViewAgenda, if (wide) "Show as grid" else "Show as list")
                }
            }

                    if (playlist == null && folders.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            item { LibraryFilter("All", folder == null) { folder = null } }
                            items(folders, key = { "folder $it" }) { f -> LibraryFilter(f, folder == f) { folder = f } }
                        }
                    }
                    if (playlist != null && groups.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            item { LibraryFilter("All", group == null) { group = null } }
                            items(groups, key = { it.first }) { (g, count) -> LibraryFilter("$g  $count", group == g) { group = if (group == g) null else g } }
                        }
                    }
                }
            }
            }
        }
        // A list from the web needs no access to the phone's videos.
        if (!allowed && !music && playlist == null) {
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
        if (picked.isNotEmpty()) item(key = "picked", span = full) {
            val chosen = shown.filter { it.uri in picked }.map { RecentVideo(it.uri, it.title) }
            Card(shape = RoundedCornerShape(22.dp)) {
                Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { picked = emptySet() }) { Icon(Icons.Rounded.Close, "Stop selecting") }
                    Text("${chosen.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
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
        if (if (playlist != null) entries?.first != playlist else if (music) songs == null else all == null) item(key = "loading", span = full) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (shown.isEmpty()) item(key = "empty", span = full) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (music) Icons.Rounded.MusicNote else Icons.Rounded.VideoLibrary, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (playlist?.let(lists::source).orEmpty().isNotEmpty() && query.isEmpty() && entries?.second.isNullOrEmpty()) "Tap Refresh to load this list." else if (playlist != null && query.isEmpty()) "This playlist is empty. Press and hold a video to add it." else if (query.isEmpty() && !onlyFavourites) (if (music) "No music found." else "No videos found.") else "Nothing matches.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (query.isNotBlank() || onlyFavourites || folder != null || group != null) TextButton(onClick = { query = ""; onlyFavourites = false; folder = null; group = null }) { Text("Clear filters") }
            }
        }
        if (playlist != null) {
            // Channels stand under the name of their group, as cards or as rows.
            items(if (groups.isEmpty()) ChannelRules.rows(shown, titles = false) else rows, key = { it.key }, span = { GridItemSpan(if (it.video == null) maxLineSpan else 1) }, contentType = { it.video == null }) { row ->
                val v = row.video
                if (v == null) Text(row.group.ifEmpty { "Other" }, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                else ChannelCard(v, wide, v.uri in favourites, v.uri in picked, v.uri in silent,
                    onFavourite = { favourites = MarkRules.toggle(favourites, v.uri); marks.setFavourites(favourites) },
                    onHold = { if (picked.isNotEmpty()) picked = picked.toggled(v.uri) else held = RecentVideo(v.uri, v.title) },
                ) { if (picked.isNotEmpty()) picked = picked.toggled(v.uri) else if (ChannelRules.page(v.uri) != null) webPage = v else playVideo(v.uri, shown) }
            }
        } else items(shown, key = { it.uri }) { v ->
            if (wide) MediaListRow(context, v, music, v.uri in favourites, v.uri in picked, recent.firstOrNull { it.uri == v.uri }?.progress ?: 0f,
                onFavourite = { favourites = MarkRules.toggle(favourites, v.uri); marks.setFavourites(favourites) },
                onHold = { if (picked.isNotEmpty()) picked = picked.toggled(v.uri) else held = recent.firstOrNull { it.uri == v.uri }?.copy(title = v.title) ?: RecentVideo(v.uri, v.title) },
                onClick = { if (picked.isNotEmpty()) picked = picked.toggled(v.uri) else playVideo(v.uri, shown) })
            else VideoCard(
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
            playlist = playlist?.takeIf { lists.source(it).isEmpty() && shown.any { it.uri == v.uri } }, onSelect = if (shown.any { it.uri == v.uri }) ({ picked = setOf(v.uri) }) else null, guarded = guarded) { soundOnly ->
            playVideo(v.uri, shown.takeIf { list -> list.any { it.uri == v.uri } } ?: listOf(LibraryVideo(v.uri, v.title, "", 0, 0, 0, 0)), soundOnly)
        }
    }
    if (wantsLink.value) LinkDialog(onDismiss = { wantsLink.value = false }) { url -> wantsLink.value = false; openLink(url) }
    loading?.let { (from, work) ->
        fun stop() { work.cancel(); loading = null }
        AlertDialog(
            onDismissRequest = ::stop, title = { Text("Opening the list") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { Text(from, maxLines = 1, overflow = TextOverflow.Ellipsis); LinearProgressIndicator(Modifier.fillMaxWidth()) } },
            confirmButton = {}, dismissButton = { TextButton(onClick = ::stop) { Text("Cancel") } },
        )
    }
    trouble?.let { (why, again) ->
        AlertDialog(
            onDismissRequest = { trouble = null }, title = { Text("The list did not open") }, text = { Text(why) },
            confirmButton = { TextButton(onClick = { trouble = null; again() }) { Text("Try again") } },
            dismissButton = { TextButton(onClick = { trouble = null }) { Text("Close") } },
        )
    }
    webPage?.let { v ->
        val site = ChannelRules.page(v.uri)
        AlertDialog(
            onDismissRequest = { webPage = null }, title = { Text(v.title) }, text = { Text("This entry is a $site page, not a stream, so AIDX cannot play it. It opens in $site or in your browser.") },
            confirmButton = { TextButton(onClick = { webPage = null; runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(v.uri))) }.onFailure { say("No app for this was found") } }) { Text("Open $site") } },
            dismissButton = { TextButton(onClick = { webPage = null }) { Text("Close") } },
        )
    }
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

/** One channel of a list: its logo, or a letter in the colour that always belongs to its name. */
@Composable
private fun ChannelCard(v: LibraryVideo, row: Boolean, favourite: Boolean, picked: Boolean, silent: Boolean, onFavourite: () -> Unit, onHold: () -> Unit, onClick: () -> Unit) {
    val site = remember(v.uri) { ChannelRules.page(v.uri) }
    val note = if (site != null) "$site page" else if (silent) "Did not play last time" else ""
    val star = @Composable { tint: Color -> IconButton(onClick = onFavourite) { Icon(if (favourite) Icons.Rounded.Star else Icons.Rounded.StarBorder, if (favourite) "Remove from favourites" else "Add to favourites", tint = if (favourite) Color(0xFFFFB300) else tint) } }
    val scheme = MaterialTheme.colorScheme
    val titleInk = if (picked) scheme.primary else scheme.onSurface
    // Match mRadio's neutral selected-card pattern; only selected outline/title
    // use the system accent, so supporting text remains on a neutral surface.
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (picked) scheme.surfaceContainerHigh else scheme.surfaceContainerLow,
        border = if (picked) BorderStroke(1.5.dp, scheme.primary) else null,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).combinedClickable(onLongClickLabel = "Options", onLongClick = onHold, onClick = onClick),
    ) {
        if (row) Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Logo(v, site != null, Modifier.size(72.dp, 44.dp).clip(RoundedCornerShape(14.dp)))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(v.title, color = titleInk, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            star(MaterialTheme.colorScheme.onSurfaceVariant)
        } else Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                Logo(v, site != null, Modifier.fillMaxSize())
                Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(40.dp).clip(CircleShape).background(Color(0x66000000)), contentAlignment = Alignment.Center) { star(Color.White) }
            }
            Column(Modifier.padding(12.dp)) {
                Text(v.title, color = titleInk, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Logo(v: LibraryVideo, page: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val logo by produceState(Logos.ready(v.logo), v.logo) { value = Logos.ready(v.logo) ?: Logos.load(context, v.logo) }
    val picture = logo
    // Logos are made for white or for black; a middle grey shows both.
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        if (picture != null) Image(picture.asImageBitmap(), null, Modifier.fillMaxSize().padding(6.dp), contentScale = ContentScale.Fit)
        else if (page) Icon(Icons.Rounded.Public, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        else Text(v.title.trim().take(1).uppercase(), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge)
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

/** A single compact dock on typical phones; accessible rows for narrow or enlarged text. */
internal fun homeSourceColumns(widthDp: Float, fontScale: Float): Int = when {
    widthDp < 280f || fontScale >= 1.6f -> 1
    widthDp >= 320f && fontScale < 1.3f -> 4
    else -> 2
}

internal const val LIBRARY_GRID_MIN_DP = 144

/** One neutral pill with equal-width tabs; stack only for very large text or narrow windows. */
@Composable
private fun LibraryModeSelector(selected: Int, labels: List<String>, change: (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 250.dp || LocalDensity.current.fontScale >= 1.6f
        val tab: @Composable (Int, Modifier) -> Unit = { index, modifier ->
            val active = selected == index
            Surface(modifier = modifier.heightIn(min = 48.dp).clip(CircleShape)
                .selectable(selected = active, role = Role.Tab, onClick = { change(index) }),
                shape = CircleShape, color = if (active) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurface) {
                Box(Modifier.padding(horizontal = 6.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                    Text(labels[index], style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                }
            }
        }
        Surface(shape = RoundedCornerShape(if (stacked) 18.dp else 50.dp), color = Color.Transparent,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            if (stacked) Column(Modifier.fillMaxWidth().selectableGroup().padding(2.dp)) { labels.indices.forEach { tab(it, Modifier.fillMaxWidth()) } }
            else Row(Modifier.fillMaxWidth().selectableGroup().padding(2.dp)) { labels.indices.forEach { tab(it, Modifier.weight(1f)) } }
        }
    }
}

@Composable
private fun LibraryFilter(label: String, selected: Boolean, outlined: Boolean = false, icon: ImageVector? = null, change: () -> Unit) {
    Surface(modifier = Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(14.dp))
        .selectable(selected = selected, role = Role.Checkbox, onClick = change),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else if (outlined) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = if (outlined) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (icon != null) Icon(if (selected) Icons.Rounded.Star else icon, null, Modifier.size(18.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun HomeShelf(icon: ImageVector, label: String, count: Int, expanded: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = modifier.heightIn(min = 64.dp), shape = RoundedCornerShape(18.dp),
        color = if (expanded) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (expanded) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(20.dp), tint = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                Text(count.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, if (expanded) "Collapse $label" else "Expand $label", Modifier.size(18.dp))
        }
    }
}

@Composable
private fun HomeSectionTitle(label: String) {
    Text(label, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
}

internal fun libraryUsesList(playlist: Boolean, music: Boolean, videoList: Boolean, musicList: Boolean, playlistList: Boolean): Boolean =
    when { playlist -> playlistList; music -> musicList; else -> videoList }

internal fun libraryCount(count: Int, singular: String): String =
    "$count " + if (count == 1) singular else if (singular == "entry") "entries" else singular + "s"

@Composable
private fun MediaListRow(context: Context, v: LibraryVideo, music: Boolean, favourite: Boolean, picked: Boolean, progress: Float,
    onFavourite: () -> Unit, onHold: () -> Unit, onClick: () -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (picked) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).combinedClickable(onClick = onClick, onLongClick = onHold, onLongClickLabel = "Options")) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(if (music) 56.dp else 96.dp, 56.dp).clip(RoundedCornerShape(12.dp))) { Picture(context, v.uri, v.title, 192) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(v.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(listOf(v.folder, LibraryRules.detail(v)).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (progress > 0f) LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
            IconButton(onClick = onFavourite) { Icon(if (favourite) Icons.Rounded.Star else Icons.Rounded.StarBorder, if (favourite) "Remove from favourites" else "Add to favourites", tint = if (favourite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun HomeDisclosure(label: String, expanded: Boolean, onClick: () -> Unit, detail: String) {
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, if (expanded) "Collapse $label" else "Expand $label")
        }
    }
}

@Composable
private fun Hero(context: Context, v: RecentVideo, label: String, modifier: Modifier, onPlay: () -> Unit, onRemove: () -> Unit, onHold: () -> Unit) =
    Card(modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).combinedClickable(onLongClickLabel = "Options", onLongClick = onHold, onClick = onPlay), shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.History, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text(label, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = onRemove, modifier = Modifier.size(48.dp)) { Icon(Icons.Rounded.Close, "Remove ${v.title} from recent") }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 280.dp || LocalDensity.current.fontScale >= 1.6f
                val art: @Composable (Modifier) -> Unit = { m ->
                    Box(m.clip(RoundedCornerShape(18.dp))) {
                        Picture(context, v.uri, v.title, 480)
                        Box(Modifier.align(Alignment.Center).size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.PlayArrow, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                    }
                }
                val info: @Composable (Modifier) -> Unit = { m ->
                    Column(m, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(v.title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        if (v.progress > 0) LinearProgressIndicator(progress = { v.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(if (label == "Next episode") "Play episode" else "Resume playback", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Icon(Icons.Rounded.ArrowForward, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                if (stacked) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    art(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                    info(Modifier.fillMaxWidth())
                } else Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    art(Modifier.width(112.dp).aspectRatio(4f / 3f))
                    info(Modifier.weight(1f))
                }
            }
        }
    }

@Composable
private fun Source(icon: ImageVector, label: String, modifier: Modifier, compact: Boolean, click: () -> Unit) =
    Surface(onClick = click, modifier = modifier.heightIn(min = if (compact) 72.dp else 56.dp), shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        if (compact) {
            Column(Modifier.padding(horizontal = 2.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurface)
                }
                Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        }
    }

@Composable
private fun VideoCard(context: Context, uri: String, title: String, info: LibraryVideo?, progress: Float, favourite: Pair<Boolean, () -> Unit>?, modifier: Modifier, detail: String = "", onHold: (() -> Unit)? = null, play: () -> Unit) =
    Card(modifier = modifier.clip(RoundedCornerShape(20.dp)).combinedClickable(onLongClickLabel = if (onHold == null) null else "Options", onLongClick = onHold, onClick = play), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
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
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (info != null) Text(listOf(LibraryRules.detail(info.copy(durationMs = 0)), info.folder).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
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
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Icon(if (MusicFiles.isMusic(uri)) Icons.Rounded.MusicNote else Icons.Rounded.Movie, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LinkDialog(onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val url = StreamLink.parse(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open link") },
        text = { OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("https://…") },
            // A keyboard that corrects words turns iptv into IPTV, and then nothing is at the address.
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri), supportingText = { Text("Video files, HLS, DASH, RTSP and M3U playlists") }) },
        confirmButton = { TextButton(enabled = url != null, onClick = { url?.let(onOpen) }) { Text("Play") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
