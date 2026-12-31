package com.aidx.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Videos behind the phone's fingerprint, face or screen lock. Locks itself again as soon as AIDX is left. */
@Composable
internal fun PrivatePage(modifier: Modifier, play: (List<RecentVideo>, String) -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val store = remember(context) { PrivateStore(context) }
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var videos by remember { mutableStateOf(emptyList<PrivateVideo>()) }
    var note by remember { mutableStateOf("") }
    var work by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<PrivateVideo?>(null) }
    var details by remember { mutableStateOf<PrivateVideo?>(null) }
    var chosen by remember { mutableStateOf(emptyList<Uri>()) }
    fun refresh() { scope.launch { videos = withContext(Dispatchers.IO) { store.list() } } }
    fun opened() { open = true; note = ""; refresh() }

    // No screenshots and no picture of this page in the list of recent apps.
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    LifecycleStartEffect(Unit) { onStopOrDispose { if (!picking && work.isEmpty()) { open = false; videos = emptyList() } } }

    val old = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == Activity.RESULT_OK) opened() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picking = false; chosen = it }
    fun unlock() {
        val a = activity ?: return
        if (!PrivateStore.lockable(context)) { note = "Set a screen lock on this phone first."; return }
        if (Build.VERSION.SDK_INT >= 30) BiometricPrompt.Builder(a).setTitle("Private folder").setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL).build()
            .authenticate(CancellationSignal(), a.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = opened()
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) { note = errString.toString() }
            })
        else @Suppress("DEPRECATION") context.getSystemService(KeyguardManager::class.java).createConfirmDeviceCredentialIntent("Private folder", null)?.let(old::launch)
    }

    if (!open) {
        Column(modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Rounded.Fingerprint, null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
            Text("Opens with your fingerprint, face or screen lock.", textAlign = TextAlign.Center)
            Button(onClick = ::unlock) { Text("Unlock") }
            if (note.isNotEmpty()) Text(note, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        }
        return
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Button(enabled = work.isEmpty(), onClick = { picking = true; picker.launch(arrayOf("video/*")) }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(8.dp)); Text("Move videos here") }
            Text("Other apps cannot see these videos. They are deleted if you uninstall AIDX or clear its data, so move them out first.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            if (work.isNotEmpty()) { LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp)); Text(work, style = MaterialTheme.typography.bodySmall) }
            if (note.isNotEmpty()) Text(note, Modifier.padding(top = 8.dp))
        }
        items(videos, key = { it.id }) { v ->
            var menu by remember { mutableStateOf(false) }
            ListItem(
                headlineContent = { Text(v.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }, supportingContent = { Text("%.0f MB".format(v.bytes / 1e6)) },
                leadingContent = { Icon(Icons.Rounded.Lock, null) },
                trailingContent = {
                    IconButton(enabled = work.isEmpty(), onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "Options for ${v.title}") }
                    DropdownMenu(menu, { menu = false }) {
                        if (Build.VERSION.SDK_INT >= 29) DropdownMenuItem(text = { Text("Move back to the gallery") }, onClick = {
                            menu = false; work = v.title
                            scope.launch {
                                note = withContext(Dispatchers.IO) { runCatching { store.show(v) { n -> work = "${v.title}: ${n / 1_000_000} MB" } } }.fold({ "Moved to Movies/AIDX" }, { "Not moved: ${it.message}" })
                                work = ""; refresh()
                            }
                        })
                        DropdownMenuItem(text = { Text("Details") }, onClick = { menu = false; details = v })
                        DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; deleting = v })
                    }
                },
                modifier = Modifier.clickable { play(videos.map { RecentVideo(store.uri(it), it.title) }, store.uri(v)) },
            )
        }
    }
    if (chosen.isNotEmpty()) AlertDialog(
        onDismissRequest = { chosen = emptyList() }, title = { Text(if (chosen.size == 1) "Move this video?" else "Move ${chosen.size} videos?") },
        text = { Text("AIDX copies them into the private folder, checks the copy and then deletes the original.") },
        confirmButton = {
            TextButton(onClick = {
                val list = chosen; chosen = emptyList(); work = "Moving"
                scope.launch {
                    var left = 0; var failed = ""
                    for (uri in list) {
                        val title = PlayerActivity.displayName(context, uri)
                        withContext(Dispatchers.IO) { runCatching { store.hide(uri, title) { n -> work = "$title: ${n / 1_000_000} MB" } } }.onSuccess { if (!it) left++ }.onFailure { failed = "$title was not moved: ${it.message}" }
                    }
                    note = listOfNotNull(failed.ifEmpty { null }, if (left > 0) "$left copied, but Android did not let AIDX delete the original. Delete it in your gallery." else null).joinToString("\n")
                    work = ""; refresh()
                }
            }) { Text("Move") }
        },
        dismissButton = { TextButton(onClick = { chosen = emptyList() }) { Text("Cancel") } },
    )
    details?.let { v -> DetailsDialog(RecentVideo(store.uri(v), v.title), LibraryVideo(store.uri(v), v.title, "Private folder", 0, v.bytes, 0, 0)) { details = null } }
    deleting?.let { v ->
        AlertDialog(
            onDismissRequest = { deleting = null }, title = { Text("Delete this video?") }, text = { Text("${v.title} cannot be restored.") },
            confirmButton = { TextButton(onClick = { deleting = null; scope.launch { withContext(Dispatchers.IO) { store.delete(v) }; refresh() } }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}
