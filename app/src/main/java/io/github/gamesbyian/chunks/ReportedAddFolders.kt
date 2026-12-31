package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientHashes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/** Keep exact server paths. Never infer a parent, normalize ambiguous components or suggest root. */
internal fun reportedAddFolders(paths: List<String?>): List<String> = paths.filterNotNull().filter { path ->
    path.length in 2..4096 && path == path.trim() && "//" !in path && '\\' !in path &&
        path.none { Character.getType(it) == Character.FORMAT.toInt() } &&
        path.toByteArray().decodeToString() == path &&
        try { ClientHashes.requireDirectory(path) == path } catch (_: IllegalArgumentException) { false }
}.groupingBy { it }.eachCount().entries.sortedWith(
    compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }
).map { it.key }

@Composable
internal fun ReportedAddFolders(owner: DetailCopyOwner, read: suspend () -> List<String?>, choose: (String) -> Unit) =
    key(owner.generation) {
        ReportedAddFolderList(owner, read, choose)
    }

@Composable
private fun ReportedAddFolderList(owner: DetailCopyOwner, read: suspend () -> List<String?>, choose: (String) -> Unit) {
    var request by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var folders by remember { mutableStateOf<List<String>?>(null) }
    var query by remember(request) { mutableStateOf("") }
    var start by remember(request, query) { mutableIntStateOf(0) }
    val live by rememberUpdatedState(owner.current)
    LaunchedEffect(request) {
        if (request == 0 || !live()) return@LaunchedEffect
        val result = try {
            withTimeoutOrNull(30_000L) { withContext(Dispatchers.IO) { reportedAddFolders(read()) } }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (live()) folders = result
        loading = false
    }
    val touch = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = {
        if (live() && !loading) {
            folders = null
            loading = true
            request++
        }
    }, enabled = !loading, modifier = touch) {
        Text(if (request == 0) tr("reported_add_folders.find_folders_used_by_transfers", "Find folders used by transfers") else tr("reported_add_folders.refresh_reported_folders",
            "Refresh reported folders"))
    }
    if (request == 0 || !live()) return
    val rows = folders
    val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (rows == null || rows.isEmpty()) {
        Text(when {
            loading -> tr("reported_add_folders.reading_transfer_folders", "Reading transfer folders…")
            rows == null -> tr("reported_add_folders.could_not_read_transfer_folders_your_draft",
                "Could not read transfer folders. Your draft is unchanged.")
            else -> tr("reported_add_folders.no_usable_transfer_folders_were_reported", "No usable transfer folders were reported.")
        }, modifier = feedback)
        return
    }
    Text(tr("reported_add_folders.these_paths_come_from_this_clients_transfers",
        "These paths come from this client's transfers. Check the folder before adding. Write access has not been tested."))
    if (rows.size > 1) OutlinedTextField(query, { query = it.take(256) }, singleLine = true,
        label = { Text(tr("reported_add_folders.filter_reported_folders", "Filter reported folders")) })
    val matches = remember(rows, query) { rows.filter { it.contains(query, ignoreCase = true) } }
    val displayed = matches.drop(start).take(8)
    Text(if (matches.isEmpty()) tr("reported_add_folders.no_matching_folders", "No matching folders") else
        tr("reported_add_folders.showing_of_folders",
            "Showing {start}–{start2} of {matchesCount} folders",
            start + 1, start + displayed.size, matches.size), modifier = feedback)
    if (start > 0) OutlinedButton(onClick = { start -= 8 }, modifier = touch) { Text(tr("common.previous_folders", "Previous folders")) }
    if (displayed.isNotEmpty()) RemoteAddFolderText(emptyList(), displayed, owner, available = true) {
        displayed.forEach { path ->
            OutlinedButton(onClick = {
                if (live() && folders === rows && !loading) choose(path)
            }, modifier = touch) { Text(tr("reported_add_folders.use", "Use {path}", path)) }
        }
    }
    if (start + displayed.size < matches.size)
        OutlinedButton(onClick = { start += 8 }, modifier = touch) { Text(tr("common.more_folders", "More folders")) }
}
