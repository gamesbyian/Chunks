package io.github.gamesbyian.chunks.snapshots

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.Checkbox
import io.github.gamesbyian.chunks.OutlinedTextField
import io.github.gamesbyian.chunks.ResponsiveActionGroup

private const val PAGE_SIZE = 8

internal const val SNAPSHOT_PARTS = "One snapshot file holds ${SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS}. " +
    "Choose transfers instead, and prepare one file for each part."

@Composable
internal fun SnapshotSelection(items: List<Pair<String, String>>, chosen: Map<String, String>,
    enabled: Boolean, restoreLimit: Int? = null, minimum: Int = 2, parts: Boolean = false, change: (Map<String, String>) -> Unit
) {
    var query by remember(items) { mutableStateOf("") }
    val needle = query.trim()
    val matches = remember(items, needle) {
        if (needle.isEmpty()) items else items.filter { (hash, name) ->
            name.contains(needle, ignoreCase = true) || hash.contains(needle, ignoreCase = true)
        }
    }
    var page by remember(items, query) { mutableIntStateOf(0) }
    OutlinedTextField(query, { query = it.take(256) }, enabled = enabled,
        label = { Text("Find a transfer by name or hash") }, singleLine = true)
    Text("${chosen.size} selected across all pages · ${matches.size} matching. " +
        if (restoreLimit == null) "Only selected transfers enter the snapshot."
        else "Select $minimum to $restoreLimit definitions for stopped restore. Filtering keeps your selection.")
    if (parts && items.size > 1) {
        val all = remember(items) { SnapshotInventoryCaptureV1.parts(items) { it.first } }
        val at = remember(all, chosen) {
            all.indexOfFirst { part -> part.size == chosen.size && part.all { it.first in chosen } }
        }
        val next = if (at < 0) 0 else at + 1
        if (all.size > 1) Text("One snapshot file holds ${SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS} transfers. " +
            "Prepare one file for each of the ${all.size} parts to cover them all.")
        if (next < all.size) TextButton(onClick = { change(all[next].toMap()) }, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (all.size == 1) "Select all ${items.size}" else "Select part ${next + 1} of ${all.size}")
        }
    }
    val limit = restoreLimit ?: SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS
    val first = page * PAGE_SIZE
    val shown = matches.subList(first, minOf(first + PAGE_SIZE, matches.size))
    for ((hash, name) in shown) key(hash) {
        val checked = hash in chosen
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled = enabled &&
            (checked || chosen.size < limit), role = Role.Checkbox) {
            change(if (it) chosen + (hash to name) else chosen - hash)
        }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox("QBittorrentSnapshotExport.4", checked, onCheckedChange = null)
            Text("$name · $hash")
        }
    }
    if (matches.size > PAGE_SIZE) ResponsiveActionGroup(maxColumns = 2) { place ->
        TextButton(onClick = { page-- }, enabled = enabled && page > 0, modifier = place) { Text("Previous") }
        TextButton(onClick = { page++ }, enabled = enabled && first + PAGE_SIZE < matches.size, modifier = place) { Text("Next") }
    }
    if (chosen.isNotEmpty()) TextButton(onClick = { change(emptyMap()) }, enabled = enabled) { Text(if (restoreLimit == null) "Clear snapshot selection" else "Clear restore selection") }
}

/** Which part of a long list goes into this file. Nothing is shown when one file holds them all. */
@Composable
internal fun SnapshotPart(part: Int, count: Int, enabled: Boolean, change: (Int) -> Unit) {
    if (count < 2) return
    Text("One snapshot file holds ${SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS} transfers. This file is part ${part + 1} of $count. " +
        "Share one file for each part to cover them all.")
    Row {
        TextButton(onClick = { change(part - 1) }, enabled = enabled && part > 0, modifier = Modifier.heightIn(min = 48.dp)) { Text("Previous part") }
        TextButton(onClick = { change(part + 1) }, enabled = enabled && part < count - 1, modifier = Modifier.heightIn(min = 48.dp)) { Text("Next part") }
    }
}
