package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units

@Composable
internal fun CreationFileReview(source: CreateTorrentSource, enabled: Boolean, change: (CreateTorrentSource) -> Unit) {
    val catalog = source.catalog
    if (catalog.size < 2) return
    key(catalog) { FileChoices(source, enabled, change) }
}

@Composable
private fun FileChoices(source: CreateTorrentSource, enabled: Boolean, change: (CreateTorrentSource) -> Unit) {
    val catalog = source.catalog
    var open by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button, enabled = enabled) {
        Text((if (open) "Hide file choices" else "Review files to include") +
            " · ${source.entries.size} of ${catalog.size}")
    }
    if (source.entries.size != catalog.size) Text("Excluded files stay on your device and are left out of this torrent. Picking the folder again starts with every file.")
    if (!open) return
    Text("Only checked paths will be hashed and shared. Keep at least one file. Changing the selection resets web seeds, alignment, DHT nodes and public torrent links.")
    OutlinedTextField(query, { query = it.take(256); page = 0 }, label = { Text("Filter paths without changing selection") },
        singleLine = true, enabled = enabled)
    val search = query
    val visible by key(search) { produceState<List<Int>?>(null, search, catalog) {
        val filter = search.trim()
        value = null
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            catalog.indices.filter { filter.isEmpty() || catalog[it].path.joinToString("/").contains(filter, true) }
        }
    } }
    val indices = visible ?: return
    if (indices.isEmpty()) Text("No matching paths. Other files remain selected.")
    val start = page * 12
    for (position in start until minOf(start + 12, indices.size)) {
        val index = indices[position]
        val entry = catalog[index]
        val included = source.included(index)
        val editable = enabled && (!included || source.entries.size > 1)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            included, enabled = editable, role = Role.Checkbox, onValueChange = { change(source.withFile(index, it)) }
        ), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(included, null, enabled = editable)
            Text("${index + 1}. ${entry.path.joinToString("/")} · ${Units.bytes(entry.sizeBytes)}")
        }
        if (source.entries.size > 1 || !included) TextButton({ change(source.only(index)) }, button, enabled = enabled) {
            Text("Include only file ${index + 1}")
        }
    }
    if (indices.size > 12) {
        Text("Page ${page + 1} of ${(indices.size + 11) / 12}")
        OutlinedButton({ if (page > 0) page-- }, button, enabled = enabled && page > 0) { Text("Previous paths") }
        OutlinedButton({ if ((page + 1) * 12 < indices.size) page++ }, button, enabled = enabled && start + 12 < indices.size) { Text("Next paths") }
    }
}
