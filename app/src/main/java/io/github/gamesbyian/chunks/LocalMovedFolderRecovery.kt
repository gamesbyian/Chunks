package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandResult
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder
import io.github.gamesbyian.chunks.engine.LocalMovedFolderRebind
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Find files to restore transfer" (TRANSFER-FILE-RECOVERY), Local whole-folder case, for a
 * STOPPED job in canonical Details. The scan only reads folder listings and file sizes inside
 * Chunks' download Places. Using a found folder needs its own confirmation: it changes only the
 * transfer's save folder (no file is moved, renamed or deleted), then checks every piece while
 * the transfer stays stopped.
 */
@Composable
internal fun LocalMovedFolderRecovery(
    infoHash: String,
    find: (List<File>, () -> Boolean) -> LocalMovedFolderFinder.Result? = { roots, cancelled ->
        LocalEngineHolder.current()?.findMovedFolder(infoHash, roots, cancelled)
    },
    rebind: (LocalMovedFolderFinder.Candidate) -> LocalMovedFolderRebind? = { candidate ->
        LocalEngineHolder.current()?.rebindMovedFolder(infoHash, candidate)
    },
    recheck: (() -> LocalCommandResult?)? = null,
    roots: ((android.content.Context) -> List<File>)? = null
) {
    val context = LocalContext.current.applicationContext
    var result by remember(infoHash) { mutableStateOf<LocalMovedFolderFinder.Result?>(null) }
    var chosen by remember(infoHash) { mutableStateOf<LocalMovedFolderFinder.Candidate?>(null) }
    var busy by remember(infoHash) { mutableStateOf(false) }
    var outcome by remember(infoHash) { mutableStateOf<String?>(null) }
    var scanJob by remember(infoHash) { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_MOVED_FOLDER),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Files moved outside Chunks?", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        OutlinedButton(
            onClick = {
                busy = true
                chosen = null
                result = null
                outcome = null
                scanJob = scope.launch {
                    result = try {
                        withContext(Dispatchers.IO) {
                            val scan = currentCoroutineContext()
                            val searchRoots = roots?.invoke(context) ?: LocalDownloadPlaces.searchRoots(context)
                            find(searchRoots) { !scan.isActive }
                        } ?: LocalMovedFolderFinder.Result.Unknown("This transfer must be stopped with known files")
                    } finally {
                        scanJob = null
                        busy = false
                    }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND)
        ) { Text(if (busy && chosen == null) "Looking for moved files…" else "Find moved files (read-only)") }
        scanJob?.let { activeScan ->
            OutlinedButton(
                onClick = {
                    activeScan.cancel()
                    result = LocalMovedFolderFinder.Result.Unknown("Search stopped")
                },
                enabled = activeScan.isActive,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("Cancel search") }
        }
        Text("Looks in Chunks' download folders for this transfer's files under another folder. " +
            "Only folder listings and file sizes are read.", style = MaterialTheme.typography.bodySmall)
        when (val found = result) {
            null -> Unit
            is LocalMovedFolderFinder.Result.NotMoved -> Fact(
                "${found.presentAtOriginal} of ${found.total} files are still in this transfer's folder, so it was not " +
                    "moved as a whole. Recheck files shows which pieces are there.")
            is LocalMovedFolderFinder.Result.NoneFound -> Fact("No moved copy of this transfer's files was found." +
                if (found.truncated) " Only part of the folders could be searched." else "")
            is LocalMovedFolderFinder.Result.Unknown -> Fact(found.reason + ". Nothing was changed.")
            is LocalMovedFolderFinder.Result.Found -> {
                if (found.truncated) Fact("Only part of the folders could be searched.")
                found.candidates.forEach { candidate ->
                    Text(candidateText(candidate), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = { chosen = candidate; outcome = null },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE)
                    ) { Text("Use this folder…") }
                }
            }
        }
        chosen?.let { candidate ->
            Text("Chunks will point this transfer at ${candidate.saveFolder.path} and then check every piece. " +
                "No file is moved, renamed or deleted, and the transfer stays stopped. Names and sizes are not " +
                "proof: only pieces that pass the check count.", style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = {
                    busy = true
                    scope.launch {
                        outcome = try {
                            if (!LocalMutationFence.revision.beginMutation())
                                "Another change to this device's transfers is in progress. Nothing was changed."
                            else try {
                                withContext(Dispatchers.IO) {
                                    when (val done = rebind(candidate)) {
                                        null -> "This transfer is no longer on this device. Nothing was changed."
                                        is LocalMovedFolderRebind.Refused -> done.reason + ". Nothing was changed."
                                        is LocalMovedFolderRebind.Uncertain -> done.reason +
                                            ". Reopen Details to see which folder the transfer uses."
                                        is LocalMovedFolderRebind.Rebound -> "Now using ${done.saveFolder.path}. " +
                                            (if (done.persisted) "" else "The new folder may not be remembered after a restart. ") +
                                            recheckOutcomeText(true, if (recheck != null) recheck()
                                                else LocalEngineHolder.current()?.recheckRebound(candidate))
                                    }
                                }
                            } finally { LocalMutationFence.revision.settledMutation() }
                        } finally { busy = false; chosen = null; result = null }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CONFIRM)
            ) { Text(if (busy) "Changing folder and checking…" else "Use folder and check pieces") }
        }
        outcome?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier
                .testTag(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
                .semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

@Composable
private fun Fact(text: String) = Text(text, style = MaterialTheme.typography.bodySmall,
    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })

internal fun candidateText(candidate: LocalMovedFolderFinder.Candidate): String =
    "${candidate.saveFolder.path}: ${candidate.present} of ${candidate.total} files found, " +
        "${candidate.complete} at full size."
