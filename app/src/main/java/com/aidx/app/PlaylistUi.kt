package com.aidx.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

internal object MusicFiles {
    private val ends = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "wma", "mka", "ac3", "dts")
    /** Music in the phone's library, or a file whose name says so. */
    fun isMusic(uri: String) = uri.startsWith("content://media/", true) && "/audio/" in uri || uri.substringBefore('?').substringAfterLast('.', "").lowercase() in ends
}

/** Puts [items] into a playlist that exists or into a new one. */
@Composable
internal fun PlaylistDialog(items: List<RecentVideo>, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    val lists = LocalContext.current.let { c -> remember(c) { Playlists(c) } }
    var name by remember { mutableStateOf("") }
    fun add(to: String) { lists.add(to, items); onDone("Added to $to") }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("Add to playlist") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                lists.names().forEach { n -> ListItem(headlineContent = { Text(n) }, leadingContent = { Icon(Icons.Rounded.PlaylistPlay, null) }, modifier = Modifier.clickable { add(n) }) }
                OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true, label = { Text("New playlist") })
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { add(name.trim()) }) { Text("Create") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
