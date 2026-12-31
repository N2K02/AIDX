package com.aidx.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Music that goes on while the user looks through the lists. The player screen stays behind them and owns it. */
internal object NowPlaying {
    interface Owner { fun toggle(); fun next(); fun end(); fun open() }
    var owner by mutableStateOf<Owner?>(null); private set
    var title by mutableStateOf("")
    var playing by mutableStateOf(false)

    fun show(by: Owner, name: String, plays: Boolean) { title = name; playing = plays; owner = by }
    /** Only the owner itself may clear the bar; an older screen that ends late must not. */
    fun hide(by: Owner) { if (owner === by) owner = null }
}

/** The bar above the navigation while music goes on. */
@Composable
internal fun NowPlayingBar() {
    val owner = NowPlaying.owner ?: return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Open the player", onClick = owner::open).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.MusicNote, null)
            Text(NowPlaying.title, Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            IconButton(onClick = owner::toggle) { Icon(if (NowPlaying.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (NowPlaying.playing) "Pause" else "Play") }
            IconButton(onClick = owner::next) { Icon(Icons.Rounded.SkipNext, "Next") }
            IconButton(onClick = owner::end) { Icon(Icons.Rounded.Close, "Stop the music") }
        }
    }
}
