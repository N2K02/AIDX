package com.aidx.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

internal object ChoiceRules {
    const val SEARCH_THRESHOLD = 8
    fun selectedLabel(labels: List<String>, selected: Int, fallback: String) = labels.getOrNull(selected) ?: fallback
    fun matching(labels: List<String>, query: String): List<Int> {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        return labels.indices.filter { index -> words.all { labels[index].contains(it, ignoreCase = true) } }
    }
}

/** Consistent rounded selector. Short lists use a Material menu; long lists open a searchable, lazy vertical picker. */
@Composable
internal fun AidxChoiceField(title: String, labels: List<String>, selected: Int, modifier: Modifier = Modifier,
    fallback: String = "Choose", onRemove: ((Int) -> Unit)? = null, onPick: (Int) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val large = labels.size >= ChoiceRules.SEARCH_THRESHOLD || onRemove != null
    Box(modifier.fillMaxWidth()) {
        Surface(onClick = { open = true }, enabled = labels.isNotEmpty(), shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(ChoiceRules.selectedLabel(labels, selected, fallback), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Icon(if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null)
            }
        }
        if (!large) DropdownMenu(expanded = open, onDismissRequest = { open = false },
            modifier = Modifier.widthIn(min = 200.dp, max = 340.dp)) {
            labels.forEachIndexed { index, label ->
                DropdownMenuItem(text = { Text(label) }, onClick = { open = false; onPick(index) },
                    leadingIcon = if (index == selected) ({ Icon(Icons.Rounded.Check, "Selected", tint = MaterialTheme.colorScheme.primary) }) else null)
            }
        }
    }
    if (open && large) AidxChoiceDialog(title, labels, selected, { open = false }, onRemove) { index -> open = false; onPick(index) }
}

/** Search keeps the original index, including duplicate labels, so the original callback remains exact. */
@Composable
internal fun AidxChoiceDialog(title: String, labels: List<String>, selected: Int, dismiss: () -> Unit,
    onRemove: ((Int) -> Unit)? = null, onPick: (Int) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val indices = remember(labels, query) { ChoiceRules.matching(labels, query) }
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth().heightIn(max = 540.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, "Close $title") }
                }
                if (labels.size >= ChoiceRules.SEARCH_THRESHOLD || query.isNotEmpty()) OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp), placeholder = { Text("Search options") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    trailingIcon = if (query.isNotEmpty()) ({ IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "Clear search") } }) else null)
                if (indices.isEmpty()) Text(if (labels.isEmpty()) "No options available" else "No matching options",
                    Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                else LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(indices, key = { it }) { index ->
                        val active = index == selected
                        Surface(shape = RoundedCornerShape(14.dp),
                            color = if (active) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLow) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                                Row(Modifier.weight(1f).selectable(active, role = Role.RadioButton, onClick = { onPick(index) }).padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (active) Icon(Icons.Rounded.Check, "Selected", tint = MaterialTheme.colorScheme.primary)
                                    Text(labels[index], Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                }
                                if (onRemove != null) IconButton(onClick = { onRemove(index) }) { Icon(Icons.Rounded.Close, "Remove ${labels[index]}") }
                            }
                        }
                    }
                }
                TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.End)) { Text("Close") }
            }
        }
    }
}
