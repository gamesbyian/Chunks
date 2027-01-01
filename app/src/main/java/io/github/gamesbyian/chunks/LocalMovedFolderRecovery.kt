package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.l10n.tr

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
        Text(tr("local_moved_folder_recovery.files_moved_outside_chunks", "Files moved outside Chunks?"), style = MaterialTheme.typography.titleSmall,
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
                        } ?: LocalMovedFolderFinder.Result.Unknown(tr("local_moved_folder_recovery.this_transfer_must_be_stopped_with_known",
                            "This transfer must be stopped with known files"))
                    } finally {
                        scanJob = null
                        busy = false
                    }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND)
        ) { Text(if (busy && chosen == null) tr("local_moved_folder_recovery.looking_for_moved_files", "Looking for moved files…") else tr("local_moved_folder_recovery.find_moved_files_read_only",
            "Find moved files (read-only)")) }
        scanJob?.let { activeScan ->
            OutlinedButton(
                onClick = {
                    activeScan.cancel()
                    result = LocalMovedFolderFinder.Result.Unknown(tr("common.search_stopped", "Search stopped"))
                },
                enabled = activeScan.isActive,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(tr("common.cancel_search", "Cancel search")) }
        }
        Text(tr("local_moved_folder_recovery.looks_in_chunks_download_folders_for_this",
            "Looks in Chunks' download folders for this transfer's files under another folder. Only folder listings and file sizes " +
            "are read."), style = MaterialTheme.typography.bodySmall)
        when (val found = result) {
            null -> Unit
            is LocalMovedFolderFinder.Result.NotMoved -> Fact(
                tr("local_moved_folder_recovery.of_files_are_still_in_this_transfers",
                    "{presentAtOriginal} of {total} files are still in this transfer's folder, so it was not moved as a whole. " +
                    "Recheck files shows which pieces are there.",
                    found.presentAtOriginal, found.total))
            is LocalMovedFolderFinder.Result.NoneFound -> Fact(tr("local_moved_folder_recovery.no_moved_copy_of_this_transfers_files",
                "No moved copy of this transfer's files was found.{truncated, select, yes { Only part of the folders could be " +
                "searched.} other {}}",
                found.truncated))
            is LocalMovedFolderFinder.Result.Unknown -> Fact(tr("common.nothing_was_changed",
                "{reason}. Nothing was changed.",
                found.reason))
            is LocalMovedFolderFinder.Result.Found -> {
                if (found.truncated) Fact(tr("local_moved_folder_recovery.only_part_of_the_folders_could_be",
                    "Only part of the folders could be searched."))
                found.candidates.forEach { candidate ->
                    Text(candidateText(candidate), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = { chosen = candidate; outcome = null },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE)
                    ) { Text(tr("local_moved_folder_recovery.use_this_folder", "Use this folder…")) }
                }
            }
        }
        chosen?.let { candidate ->
            Text(tr("local_moved_folder_recovery.chunks_will_point_this_transfer_at_and",
                "Chunks will point this transfer at {path} and then check every piece. No file is moved, renamed or deleted, and the " +
                "transfer stays stopped. Names and sizes are not proof: only pieces that pass the check count.",
                candidate.saveFolder.path), style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = {
                    busy = true
                    scope.launch {
                        outcome = try {
                            if (!LocalMutationFence.revision.beginMutation())
                                tr("common.another_change_to_this_devices_transfers_is_2",
                                    "Another change to this device's transfers is in progress. Nothing was changed.")
                            else try {
                                withContext(Dispatchers.IO) {
                                    when (val done = rebind(candidate)) {
                                        null -> tr("common.this_transfer_is_no_longer_on_this_2",
                                            "This transfer is no longer on this device. Nothing was changed.")
                                        is LocalMovedFolderRebind.Refused -> tr("common.nothing_was_changed",
                                            "{reason}. Nothing was changed.",
                                            done.reason)
                                        is LocalMovedFolderRebind.Uncertain -> tr("local_moved_folder_recovery.reopen_details_to_see_which_folder_the",
                                            "{reason}. Reopen Details to see which folder the transfer uses.",
                                            done.reason)
                                        is LocalMovedFolderRebind.Rebound -> tr("local_moved_folder_recovery.now_using",
                                            "Now using {path}. {persisted, select, yes {} other {The new folder may not be remembered " +
                                            "after a restart. }}{recheckOutcomeText}",
                                            done.saveFolder.path, done.persisted, recheckOutcomeText(true, (if (recheck != null) recheck()
                                                else LocalEngineHolder.current()?.recheckRebound(candidate))
                                                .also { rememberFound(context, done.saveFolder, it, roots?.invoke(context), candidate.rebindReview?.originalResolved) }))
                                    }
                                }
                            } finally { LocalMutationFence.revision.settledMutation() }
                        } finally { busy = false; chosen = null; result = null }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CONFIRM)
            ) { Text(if (busy) tr("local_moved_folder_recovery.changing_folder_and_checking", "Changing folder and checking…") else tr("local_moved_folder_recovery.use_folder_and_check_pieces",
                "Use folder and check pieces")) }
        }
        outcome?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier
                .testTag(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
                .semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/** Only a folder whose every piece has just been checked helps later searches of the same Place. */
private fun rememberFound(context: android.content.Context, found: File, check: LocalCommandResult?, roots: List<File>?, was: File?) {
    if (check?.outcome != io.github.gamesbyian.chunks.engine.LocalCommandOutcome.VERIFIED || check.status?.progressPpm != 1_000_000) return
    try {
        val folder = found.canonicalPath
        (roots ?: LocalDownloadPlaces.searchRoots(context)).map { it.canonicalPath }
            .filter { folder == it || folder.startsWith("$it/") }.maxByOrNull { it.length }
            ?.let { RecoveryPlaceMemory(context).remember(RecoveryPlaceMemory.device(it), it, folder, was?.let { old -> old.path to folder }) }
    } catch (_: Exception) { /* Only an ordering hint was lost. */ }
}

/** Call off the main thread. */
internal fun localRecoveryClues(context: android.content.Context, key: io.github.gamesbyian.chunks.model.UnifiedTransferKey?, name: String?,
                                roots: List<File>) = RecoveryPlaceMemory(context).let { memory ->
    fun <T> each(read: (RecoveryPlaceMemory.Scope, String) -> List<T>) = roots.flatMap { root ->
        try { root.canonicalPath.let { read(RecoveryPlaceMemory.device(it), it) } } catch (_: Exception) { emptyList() }
    }
    RecoveryClues.of(context, key, name).copy(earlier = each(memory::earlier), moved = each(memory::moved))
}

@Composable
private fun Fact(text: String) = Text(text, style = MaterialTheme.typography.bodySmall,
    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })

internal fun candidateText(candidate: LocalMovedFolderFinder.Candidate): String =
    tr("local_moved_folder_recovery.of_files_found_at_full_size",
        "{path}: {present} of {total} files found, {complete} at full size.",
        candidate.saveFolder.path, candidate.present, candidate.total, candidate.complete)
