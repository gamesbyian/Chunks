package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFolderHistory
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalFolderHistoryReview(history: LocalFolderHistory, owner: LocalFolderOwner, engine: LocalTorrentEngine) {
    val scope = key(owner, engine) { rememberCoroutineScope() }
    var entries by remember(owner, engine) { mutableStateOf<List<String>?>(null) }
    var busy by remember(owner, engine) { mutableStateOf(false) }
    var page by remember(owner, engine) { mutableStateOf(0) }
    OutlinedButton(
        enabled = !busy,
        modifier = Modifier.heightIn(min = 48.dp),
        onClick = {
            if (entries != null) entries = null
            else {
                busy = true
                page = 0
                scope.launch {
                    try {
                        entries = withContext(Dispatchers.IO) {
                            val records = history.review(owner, engine) { ensureActive() }
                            if (LocalEngineHolder.current() !== engine) listOf("Transfer changed. Reopen Details.")
                            else records
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        entries = listOf("Folder history unavailable. Check both folders.")
                    } finally { busy = false }
                }
            }
        }
    ) { Text(if (entries == null) "Review folder operations" else "Hide folder operations") }
    entries?.let { records ->
        Column {
            Text(if (records.isEmpty()) "No folder operations recorded." else
                "Folder history at review time. No action was repeated. Unconfirmed operations may have changed files.",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            records.drop(page * 5).take(5).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                if (page > 0) OutlinedButton(onClick = { page-- }, modifier = place) { Text("Newer records") }
                if ((page + 1) * 5 < records.size) OutlinedButton(onClick = { page++ }, modifier = place) { Text("Older records") }
            }
        }
    }
}
