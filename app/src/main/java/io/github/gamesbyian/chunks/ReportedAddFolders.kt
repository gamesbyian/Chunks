package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
            Text(if (request == 0) "Find folders used by transfers" else "Refresh reported folders")
        }
        if (request == 0 || !live()) return@key
        val rows = folders
        val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        if (rows == null || rows.isEmpty()) {
            Text(when {
                loading -> "Reading transfer folders…"
                rows == null -> "Could not read transfer folders. Your draft is unchanged."
                else -> "No usable transfer folders were reported."
            }, modifier = feedback)
            return@key
        }
        Text("These paths come from this client's transfers. Check the folder before adding. Write access has not been tested.")
        if (rows.size > 1) OutlinedTextField(query, { query = it.take(256) }, singleLine = true,
            label = { Text("Filter reported folders") })
        val matches = remember(rows, query) { rows.filter { it.contains(query, ignoreCase = true) } }
        val displayed = matches.drop(start).take(8)
        Text(if (matches.isEmpty()) "No matching folders" else
            "Showing ${start + 1}–${start + displayed.size} of ${matches.size} folders", modifier = feedback)
        if (start > 0) OutlinedButton(onClick = { start -= 8 }, modifier = touch) { Text("Previous folders") }
        if (displayed.isNotEmpty()) RemoteAddFolderText(emptyList(), displayed, owner, available = true) {
            displayed.forEach { path ->
                OutlinedButton(onClick = {
                    if (live() && folders === rows && !loading) choose(path)
                }, modifier = touch) { Text("Use $path") }
            }
        }
        if (start + displayed.size < matches.size)
            OutlinedButton(onClick = { start += 8 }, modifier = touch) { Text("More folders") }
    }
