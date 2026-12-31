package com.aidx.app

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface Listing { data object Loading : Listing; data class Failed(val why: String) : Listing; data class Ready(val items: List<SmbEntry>) : Listing }

/** Shared folders on computers and NAS boxes. */
@Composable
internal fun NetworkPage(modifier: Modifier, play: (List<RecentVideo>, String) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { SmbStore(context) }
    var servers by remember { mutableStateOf(store.servers()) }
    var open by remember { mutableStateOf<SmbServer?>(null) }
    var path by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var blocked by remember { mutableStateOf(LocalNetwork.needed(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { blocked = LocalNetwork.needed(context) }
    var found by remember { mutableStateOf<List<MediaServer>?>(null) }
    var searching by remember { mutableStateOf(0) }
    /** The media server that is open, and the way to the folder shown. */
    var media by remember { mutableStateOf<MediaServer?>(null) }
    var way by remember { mutableStateOf(listOf("0" to "")) }
    LaunchedEffect(searching) { if (searching > 0) { found = null; found = withContext(Dispatchers.IO) { runCatching { Dlna.find() }.getOrDefault(emptyList()) } } }
    fun up() { if (way.size > 1) way = way.dropLast(1) else media = null }
    BackHandler(enabled = media != null, onBack = ::up)
    val shelf by produceState<Result<List<ServerEntry>>?>(null, media, way, attempt) {
        value = null
        media?.let { m -> value = withContext(Dispatchers.IO) { runCatching { Dlna.list(m, way.last().first) } } }
    }
    BackHandler(enabled = open != null) { if (path.isEmpty()) open = null else path = SmbPath.parent(path) }

    val server = open
    val listing by produceState<Listing>(Listing.Loading, server, path, attempt) {
        value = Listing.Loading
        if (server != null) value = withContext(Dispatchers.IO) {
            runCatching { SmbLink.connect(server, store.password(server)).use { it.list(path) } }
                .fold({ Listing.Ready(it) }, { AppLog.add("smb", "listing failed: ${it.javaClass.simpleName}"); Listing.Failed(it.message ?: "Could not connect") })
        }
    }

    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (blocked) {
            item {
                Text("Android asks for your permission before AIDX may reach devices on your home network.")
                Button(onClick = { ask.launch(LocalNetwork.PERMISSION) }) { Text("Allow") }
            }
            return@LazyColumn
        }
        media?.let { m ->
            item {
                ListItem(headlineContent = { Text(way.last().second.ifEmpty { m.name }) }, leadingContent = { Icon(Icons.Rounded.ArrowUpward, "Up") }, modifier = Modifier.clickable(onClick = ::up))
                HorizontalDivider()
            }
            val list = shelf?.getOrNull()
            if (shelf == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else if (list == null) item { Text(shelf?.exceptionOrNull()?.message ?: "Could not connect", color = MaterialTheme.colorScheme.error); OutlinedButton(onClick = { attempt++ }) { Text("Try again") } }
            else {
                if (list.isEmpty()) item { Text("No folders or videos here.") }
                items(list) { e ->
                    ListItem(
                        headlineContent = { Text(e.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = if (e.durationMs > 0) ({ Text(TimeText.clock(e.durationMs)) }) else null,
                        leadingContent = { Icon(if (e.folder) Icons.Rounded.Folder else Icons.Rounded.VideoFile, null) },
                        modifier = Modifier.clickable { if (e.folder) way = way + (e.id to e.title) else play(list.filter { !it.folder }.map { RecentVideo(it.address, it.title) }, e.address) },
                    )
                }
            }
            return@LazyColumn
        }
        if (server == null) {
            item { Button(onClick = { adding = true }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(8.dp)); Text("Add shared folder") } }
            if (servers.isEmpty()) item { Text("Play videos from a computer or NAS that shares folders (SMB 2 or 3).", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(servers, key = { it.id }) { s ->
                ListItem(
                    headlineContent = { Text(s.label) },
                    supportingContent = { Text(s.user.ifEmpty { "Guest" }) },
                    leadingContent = { Icon(Icons.Rounded.Storage, null) },
                    trailingContent = { IconButton(onClick = { store.remove(s); servers = store.servers() }) { Icon(Icons.Rounded.Delete, "Remove ${s.label}") } },
                    modifier = Modifier.clickable { path = ""; open = s },
                )
            }
            item {
                HorizontalDivider()
                OutlinedButton(enabled = searching == 0 || found != null, onClick = { searching++ }, modifier = Modifier.fillMaxWidth()) { Text(if (searching > 0 && found == null) "Searching…" else "Find media servers") }
                if (found?.isEmpty() == true) Text("No media server answered. The phone has to be in the same Wi-Fi.")
                else if (searching == 0) Text("NAS, routers and programs such as Jellyfin or Plex that share videos with DLNA.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(found.orEmpty(), key = { it.control }) { m -> ListItem(headlineContent = { Text(m.name) }, leadingContent = { Icon(Icons.Rounded.Dns, null) }, modifier = Modifier.clickable { way = listOf("0" to ""); media = m }) }
            return@LazyColumn
        }
        item {
            ListItem(
                headlineContent = { Text(if (path.isEmpty()) server.label else path.substringAfterLast('/')) },
                leadingContent = { Icon(Icons.Rounded.ArrowUpward, "Up") },
                modifier = Modifier.clickable { if (path.isEmpty()) open = null else path = SmbPath.parent(path) },
            )
            HorizontalDivider()
        }
        when (val l = listing) {
            Listing.Loading -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            is Listing.Failed -> item { Text(l.why, color = MaterialTheme.colorScheme.error); OutlinedButton(onClick = { attempt++ }) { Text("Try again") } }
            is Listing.Ready -> {
                if (l.items.isEmpty()) item { Text("No folders or videos here.") }
                val videos = l.items.filter { !it.folder }.map { RecentVideo(SmbPath.uri(server, SmbPath.join(path, it.name)), it.name) }
                items(l.items, key = { it.name }) { e ->
                    ListItem(
                        headlineContent = { Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = if (e.folder) null else ({ Text("%.0f MB".format(e.bytes / 1e6)) }),
                        leadingContent = { Icon(if (e.folder) Icons.Rounded.Folder else Icons.Rounded.VideoFile, null) },
                        modifier = Modifier.clickable {
                            if (e.folder) path = SmbPath.join(path, e.name) else play(videos, SmbPath.uri(server, SmbPath.join(path, e.name)))
                        },
                    )
                }
            }
        }
    }
    if (adding) AddServer(onDismiss = { adding = false }) { s, password -> store.save(s, password); servers = store.servers(); adding = false }
}

@Composable
private fun AddServer(onDismiss: () -> Unit, onSave: (SmbServer, String) -> Unit) {
    var host by remember { mutableStateOf("") }
    var share by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Shared folder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(host, { host = it.trim() }, singleLine = true, label = { Text("Computer name or IP") })
                OutlinedTextField(share, { share = it }, singleLine = true, label = { Text("Share name") })
                OutlinedTextField(user, { user = it }, singleLine = true, label = { Text("User (empty for guest)") })
                OutlinedTextField(password, { password = it }, singleLine = true, label = { Text("Password") }, visualTransformation = PasswordVisualTransformation())
            }
        },
        confirmButton = {
            TextButton(enabled = host.isNotEmpty() && share.isNotBlank(), onClick = {
                val domain = user.substringBefore('\\', "")
                onSave(SmbServer(host, share.trim().trim('/', '\\'), user.substringAfter('\\').trim(), domain), password)
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
