package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import io.github.gamesbyian.chunks.engine.LocalMovedFolderRebind
import io.github.gamesbyian.chunks.engine.LocalOriginalRemoval
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.engine.LocalRelocationCopy
import io.github.gamesbyian.chunks.model.Units
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Move files to another place" (TRANSFER-FILE-RECOVERY, O102 Local) for a STOPPED, complete
 * job in canonical Details. Two separate actions:
 *  1. Copy and switch (non-destructive): copies the declared files into an unoccupied Chunks
 *     download Place, points the transfer at the copy and checks every piece. The originals stay.
 *  2. Remove the original files (destructive, separately confirmed): runs a fresh check of the
 *     copy first, then deletes only the exact original files no transfer claims.
 * The copied result lives only in this screen: leaving Details before step 2 keeps the originals.
 */
@Composable
internal fun LocalPayloadRelocation(
    infoHash: String,
    places: (android.content.Context) -> List<File> = { context ->
        LocalDownloadPlaces.choices(context).filter { it.verified }.mapNotNull { LocalDownloadPlaces.materialize(it.place) }
    },
    copy: (File, () -> Boolean, (Long) -> Unit) -> Pair<LocalRelocationCopy?, LocalPayloadCopy.Result>? = { to, cancelled, progress ->
        LocalEngineHolder.current()?.copyStoppedPayload(infoHash, to, cancelled, progress)
    },
    switch: (LocalRelocationCopy) -> LocalMovedFolderRebind? = { LocalEngineHolder.current()?.switchToCopy(it) },
    recheck: (() -> LocalCommandResult?)? = null,
    removeOriginals: (LocalRelocationCopy) -> LocalOriginalRemoval? = { LocalEngineHolder.current()?.removeOriginalFiles(it) }
) {
    val context = LocalContext.current.applicationContext
    var roots by remember(infoHash) { mutableStateOf<List<File>?>(null) }
    var target by remember(infoHash) { mutableStateOf<File?>(null) }
    var busy by remember(infoHash) { mutableStateOf(false) }
    var copied by remember(infoHash) { mutableLongStateOf(0L) }
    // Set while a copy runs; Stop copying sets the flag so the copy ends, cleans up and reports.
    var stopFlag by remember(infoHash) { mutableStateOf<AtomicBoolean?>(null) }
    var moved by remember(infoHash) { mutableStateOf<LocalRelocationCopy?>(null) }
    var confirmRemoval by remember(infoHash) { mutableStateOf(false) }
    var outcome by remember(infoHash) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_RELOCATE),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Move files to another place", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Text("Copies this stopped transfer's files to another Chunks download place, switches the " +
            "transfer to the copy and checks every piece. The original files are kept until you remove them.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(
            onClick = {
                busy = true
                target = null
                outcome = null
                scope.launch {
                    roots = try {
                        withContext(Dispatchers.IO) {
                            try { places(context) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                        }
                    } finally { busy = false }
                }
            },
            enabled = !busy && moved == null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_RELOCATE_CHOOSE)
        ) { Text("Choose a place…") }
        roots?.let { found ->
            if (found.isEmpty()) RelocationFact("No download place is available right now. Nothing was changed.")
            found.forEach { root ->
                OutlinedButton(
                    onClick = { target = root; outcome = null },
                    enabled = !busy && moved == null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_RELOCATE_PLACE)
                ) { Text(root.path) }
            }
        }
        target?.let { to ->
            Text("Chunks will copy the files into ${to.path}, then point this transfer at the copy and check " +
                "every piece. Nothing in this place is replaced: if a file or folder with the same name is there, " +
                "nothing is copied. The transfer stays stopped and the original files stay where they are.",
                style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = {
                    busy = true
                    copied = 0L
                    val stop = AtomicBoolean(false)
                    stopFlag = stop
                    scope.launch {
                        // Publish removal review on Main only after the recheck report is ready.
                        var rebound: LocalRelocationCopy? = null
                        outcome = try {
                            val (made, result) = withContext(Dispatchers.IO) {
                                copy(to, { stop.get() || !isActive }, { copied = it })
                            } ?: (null to null)
                            // Close cancellation on Main before dispatching the separate switch.
                            // A completed copy may have acquired another owner. Never unlink it here.
                            stopFlag = null
                            when {
                                result == null -> "This transfer is no longer on this device. Nothing was changed."
                                made == null -> copyOutcomeText(result)
                                stop.get() -> "Stopped before switching. The original files were not changed. " +
                                    "Review the completed copy in ${made.destination.path}."
                                !LocalMutationFence.revision.beginMutation() -> {
                                    "Another change to this device's transfers is in progress. The copy was not used. " +
                                        "Review the files left in ${made.destination.path}."
                                }
                                else -> try {
                                    withContext(Dispatchers.IO) {
                                        when (val done = switch(made)) {
                                            null -> "This transfer is no longer on this device."
                                            is LocalMovedFolderRebind.Refused -> done.reason + ". The original files were not changed."
                                            is LocalMovedFolderRebind.Uncertain -> done.reason +
                                                ". Reopen Details to see which folder the transfer uses. The original files were not changed."
                                            is LocalMovedFolderRebind.Rebound -> {
                                                rebound = made
                                                "Copied ${Units.bytes(made.bytes)} and now using ${done.saveFolder.path}. " +
                                                    (if (done.persisted) "" else "The new folder may not be remembered after a restart. ") +
                                                    recheckOutcomeText(true, if (recheck != null) recheck()
                                                else LocalEngineHolder.current()?.recheckRebound(made.candidate))
                                            }
                                        }
                                    }
                                } finally { LocalMutationFence.revision.settledMutation() }
                            }
                        } finally {
                            stopFlag = null
                            busy = false
                            target = null
                            roots = null
                        }
                        moved = rebound
                    }
                },
                enabled = !busy && moved == null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_RELOCATE_CONFIRM)
            ) { Text(when {
                !busy -> "Copy files and switch"
                stopFlag != null -> "Copying ${Units.bytes(copied)}…"
                else -> "Switching folders and checking files…"
            }) }
        }
        stopFlag?.let { stop ->
            OutlinedButton(
                onClick = { stop.set(true) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_RELOCATE_CANCEL)
            ) { Text("Stop copying") }
        }
        outcome?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier
                .testTag(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
                .semantics { liveRegion = LiveRegionMode.Polite })
        }
        moved?.let { made ->
            val files = made.originals.size
            Text("Remove the original files", style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { heading() })
            Text("Deletes only the $files original ${if (files == 1) "file" else "files"} " +
                "(${Units.bytes(made.bytes)} logical size) in ${made.original.path}. Space released can differ. Every piece of the new copy is checked " +
                "again first. A file changed since it was copied, or used by another transfer, is kept, and other " +
                "files in that folder are never touched. This cannot be undone.",
                style = MaterialTheme.typography.bodySmall)
            if (!confirmRemoval) OutlinedButton(
                onClick = { confirmRemoval = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE)
            ) { Text("Remove original files…") }
            else {
                val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                Button(
                    onClick = { confirmSensitive("Delete the original files") {
                        busy = true
                        scope.launch {
                            outcome = try {
                                if (!LocalMutationFence.revision.beginMutation())
                                    "Another change to this device's transfers is in progress. Nothing was removed."
                                else try {
                                    withContext(Dispatchers.IO) {
                                        val before = DownloadsSpaceChange.originals(made)
                                        when (val done = removeOriginals(made)) {
                                            null -> "This transfer is no longer on this device. Nothing was removed."
                                            is LocalOriginalRemoval.Refused -> done.reason + "."
                                            is LocalOriginalRemoval.Partial -> "${done.removed} of ${done.total} original " +
                                                "files were removed, then: ${done.reason}. The rest were kept."
                                            is LocalOriginalRemoval.Removed -> {
                                                moved = null
                                                "Removed ${done.files} original ${if (done.files == 1) "file" else "files"} " +
                                                    "(${Units.bytes(done.bytes)}). The transfer uses only the new copy." +
                                                    (if (done.keptFolders > 0) " ${done.keptFolders} folders were kept because they hold other files." else "") +
                                                    "\n" + DownloadsSpaceChange.describe(before, DownloadsSpaceChange.originals(made), "source")
                                            }
                                        }
                                    }
                                } finally { LocalMutationFence.revision.settledMutation() }
                            } finally { busy = false; confirmRemoval = false }
                        }
                    } },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE_CONFIRM)
                ) { Text(if (busy) "Checking, then removing…" else "Check copy and remove $files original ${if (files == 1) "file" else "files"}") }
                OutlinedButton(
                    onClick = { confirmRemoval = false },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text("Keep the original files") }
            }
        }
    }
}

@Composable
private fun RelocationFact(text: String) = Text(text, style = MaterialTheme.typography.bodySmall,
    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })

internal fun copyOutcomeText(result: LocalPayloadCopy.Result): String = when (result) {
    is LocalPayloadCopy.Result.Copied -> "The copy could not be confirmed and was removed. The original files were not changed."
    is LocalPayloadCopy.Result.Refused -> result.reason + ". Nothing was copied."
    is LocalPayloadCopy.Result.Stopped -> result.reason + ". " + (if (result.cleaned)
        "The partial copy was removed." else "Part of the copy was left in place for review.") +
        " The original files were not changed."
}
