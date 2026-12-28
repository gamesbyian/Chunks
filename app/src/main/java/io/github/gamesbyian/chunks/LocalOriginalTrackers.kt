package io.github.gamesbyian.chunks

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTrackerRepairOutcome
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keep private tracker URLs in the transient document only. The picker never dispatches an edit. */
@Composable
internal fun LocalOriginalTrackers(expected: UnifiedTransferObservation, owner: DetailCopyOwner,
                                  locked: Boolean, change: (block: (LocalDetailsPort) -> String?) -> Unit) {
    val current by rememberUpdatedState(owner.current)
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<PendingLocalAdd?>(null) }
    var problem by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!choosing) return@rememberLauncherForActivityResult
        choosing = false
        if (uri == null || locked || !current()) return@rememberLauncherForActivityResult
        reading = true
        scope.launch {
            try {
                val document = withContext(Dispatchers.IO) {
                    try {
                        SharedTorrentDocument.readLocal(resolver, uri).takeIf {
                            it.preview.identity == expected.key.identity && !it.preview.isPrivate && it.preview.trackerCount > 0
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                }
                if (current()) {
                    chosen = document
                    if (document == null) problem = "Choose the matching public .torrent with usable trackers. Nothing changed."
                }
            } finally { reading = false }
        }
    }
    val touch = Modifier.heightIn(min = 48.dp)
    val source = chosen
    if (source == null) {
        if (problem.isNotEmpty()) Text(problem)
        OutlinedButton(onClick = {
            if (current()) {
                choosing = true
                problem = ""
                try { picker.launch(arrayOf("*/*")) }
                catch (_: android.content.ActivityNotFoundException) {
                    choosing = false
                    problem = "No document picker is available."
                }
            }
        }, modifier = touch, enabled = !locked && !reading && !choosing) {
            Text(if (reading) "Checking original…" else "Restore missing trackers from a .torrent")
        }
        return
    }
    Text("${source.preview.name} · ${source.preview.trackerCount} trackers\n${expected.key.storedIdentity()}\n${expected.reportedSaveFolder}")
    Text(source.preview.trackerHosts.joinToString(" · "))
    Text("Restore the original tracker tiers and keep this transfer stopped. Only choose a trusted document. Tracker addresses may include passkeys and may reveal your IP when you start.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = {
            if (current() && chosen === source) {
                chosen = null
                change { port ->
                    val row = port.sourceOwner(expected)
                    if (row == null || !current() || !source.stillMatchesReviewedSource(source.bytes))
                        "The transfer or document changed. Nothing was restored."
                    else when (port.restoreTrackers(row, source.bytes, current)) {
                        LocalTrackerRepairOutcome.VERIFIED -> "Tracker tiers restored and verified. The transfer remains stopped."
                        LocalTrackerRepairOutcome.UNCERTAIN -> "Saving the tracker list could not be confirmed. Refresh before another change."
                        else -> "Could not confirm the stopped transfer and empty tracker list. Nothing changed."
                    }
                }
            }
        }, enabled = !locked, modifier = place) { Text("Restore tracker tiers") }
        OutlinedButton(onClick = { chosen = null }, modifier = place) { Text("Cancel") }
    }
}
