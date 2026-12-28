package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate

/**
 * Remove for one exact transfer, the same in its list row and in Details. Pressing Remove replaces the
 * button with its two outcomes, so the choice itself is the consent and nothing else is shown unless
 * deleting the files is not possible. [open] is held by the screen, so only one transfer asks at a time.
 */
@Composable
internal fun TransferRemoveControl(
    row: UnifiedTransferObservation, target: RemovalTarget?, open: Boolean, setOpen: (Boolean) -> Unit,
    privacyScope: String?, modifier: Modifier = Modifier,
    problemWithFiles: suspend (UnifiedTransferObservation, RemovalTarget) -> String? = ::fileDeletionProblem,
    /** One of the everyday actions in a row of Details. */
    compact: Boolean = false,
    onRemove: (RemovalTarget, deleteFiles: Boolean) -> Unit
) {
    val run = TransferRemovals.run(row.key)
    val running = run?.phase == RemovalPhase.RUNNING
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!removalChoosing(row.key, open)) ActionTile(if (running) "Removing…" else "Remove", ChunksColors.Orange,
            onClick = { TransferRemovals.dismiss(row.key); setOpen(true) }, enabled = !running,
            modifier = Modifier.fillMaxWidth().then(if (compact) Modifier.weight(1f) else Modifier).testTag(ChunksSemantics.TRANSFER_REMOVE).semantics {
                contentDescription = "Remove ${row.displayName}"
                if (running) stateDescription = "In progress"
            }, icon = R.drawable.chunks_glyph_remove, stacked = compact, compact = compact, unavailable = target == null)
        else RemovalChoices(row, target, privacyScope, problemWithFiles, close = { setOpen(false) }) { deleteFiles ->
            setOpen(false)
            onRemove(requireNotNull(target), deleteFiles)
        }
    }
}

/** True while this transfer's Remove shows its two outcomes. A removal under way never does. */
internal fun removalChoosing(key: UnifiedTransferKey, open: Boolean): Boolean =
    open && TransferRemovals.run(key)?.phase != RemovalPhase.RUNNING

/** The last result of this transfer's own removal, until the next attempt. */
@Composable
internal fun TransferRemovalResult(key: UnifiedTransferKey) {
    val run = TransferRemovals.run(key)?.takeIf { it.phase != RemovalPhase.RUNNING } ?: return
    Text(run.text, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag(ChunksSemantics.TRANSFER_REMOVE_RESULT)
            .semantics { liveRegion = LiveRegionMode.Polite })
}

/** Checking the files is a read. It never holds back the ordinary choice, which keeps them. */
private sealed interface FileChoice {
    data object Checking : FileChoice
    data object Ready : FileChoice
    data class Unavailable(val reason: String) : FileChoice
}

@Composable
private fun RemovalChoices(
    row: UnifiedTransferObservation, target: RemovalTarget?, privacyScope: String?,
    problemWithFiles: suspend (UnifiedTransferObservation, RemovalTarget) -> String?,
    close: () -> Unit, choose: (Boolean) -> Unit
) {
    PartBackHandler(onBack = close)
    if (target == null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Connect to this transfer's client to remove it.", Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall)
            CancelRemoval(row.displayName, close)
        }
        return
    }
    var files by remember(row.key) { mutableStateOf<FileChoice>(FileChoice.Checking) }
    val asked by rememberUpdatedState(target)
    LaunchedEffect(row.key) {
        files = problemWithFiles(row, asked)?.let(FileChoice::Unavailable) ?: FileChoice.Ready
    }
    val confirmSensitive = rememberSensitiveActionGate(privacyScope)
    val keep: @Composable (Modifier) -> Unit = { cell ->
        ActionTile("Remove transfer", ChunksColors.Orange, onClick = { choose(false) },
            modifier = cell.testTag(ChunksSemantics.TRANSFER_REMOVE_KEEP).semantics {
                contentDescription = "Remove transfer ${row.displayName}. Its files are kept" }, stacked = false)
    }
    val delete: @Composable (Modifier) -> Unit = { cell ->
        ActionTile("Remove transfer + data", ChunksColors.Red,
            onClick = { confirmSensitive("Delete this transfer's files") { choose(true) } },
            enabled = files == FileChoice.Ready,
            modifier = cell.testTag(ChunksSemantics.TRANSFER_REMOVE_DATA).semantics {
                contentDescription = "Remove transfer ${row.displayName} and permanently delete its files"
                if (files == FileChoice.Checking) stateDescription = "Checking"
            }, stacked = false)
    }
    // One line at ordinary text sizes. Large text gets full-width choices, so nothing is clipped.
    if (LocalDensity.current.fontScale >= 1.5f) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        keep(Modifier.fillMaxWidth())
        delete(Modifier.fillMaxWidth())
        TextButton(onClick = close, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Cancel") }
    } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        keep(Modifier.weight(1f))
        delete(Modifier.weight(1f))
        CancelRemoval(row.displayName, close)
    }
    (files as? FileChoice.Unavailable)?.let {
        Text(it.reason, style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics {
            liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun CancelRemoval(name: String, close: () -> Unit) = IconButton(onClick = close,
    modifier = Modifier.size(48.dp).semantics { contentDescription = "Cancel removing $name" }) {
    Text("×", style = MaterialTheme.typography.headlineSmall)
}

/** Results that no longer have a row to stand on: unproven file deletion, or a removal that was not confirmed. Only the person dismisses one. */
@Composable
internal fun TransferRemovalNotices(runs: List<RemovalRun>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        runs.forEach { run ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${run.name}: ${run.text}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                IconButton(onClick = { TransferRemovals.dismiss(run.key) },
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Dismiss result for ${run.name}" }) {
                    Text("×", style = MaterialTheme.typography.headlineSmall)
                }
            }
        }
    }
}

/** What the Transfers screen gives every Remove it shows, in its list and in Details. */
internal class RemovalHost(
    private val opened: androidx.compose.runtime.MutableState<String?>,
    val target: (UnifiedTransferObservation) -> RemovalTarget?,
    val privacyScope: (UnifiedTransferKey) -> String?,
    val start: (UnifiedTransferObservation, RemovalTarget, Boolean) -> Unit
) {
    fun asking(key: UnifiedTransferKey) = opened.value == rowKeyText(key)
    fun ask(key: UnifiedTransferKey, open: Boolean) { opened.value = if (open) rowKeyText(key) else null }
}

@Composable
internal fun HostedRemoveControl(host: RemovalHost, row: UnifiedTransferObservation, modifier: Modifier = Modifier,
                                 compact: Boolean = false) =
    TransferRemoveControl(row, host.target(row), host.asking(row.key), { host.ask(row.key, it) },
        host.privacyScope(row.key), modifier, compact = compact) { target, deleteFiles -> host.start(row, target, deleteFiles) }

/** Move and Remove of one expanded row, with this row's own last removal result below them. */
@Composable
internal fun HostedRowActions(host: RemovalHost, row: UnifiedTransferObservation, available: Boolean, onMove: () -> Unit) {
    TransferRowActions(row.displayName, available, removalChoosing(row.key, host.asking(row.key)), onMove) {
        HostedRemoveControl(host, row, it)
    }
    TransferRemovalResult(row.key)
}

/**
 * Leaves Details once its transfer is confirmed gone while it is open. An earlier removal whose result is still
 * shown must not close the Details of the same torrent added again.
 */
@Composable
internal fun CloseRemovedDetails(key: UnifiedTransferKey?, close: () -> Unit) {
    val gone = key != null && TransferRemovals.run(key)?.phase?.jobGone == true
    val leave by rememberUpdatedState(close)
    val listed = remember(key) { booleanArrayOf(!gone) }
    LaunchedEffect(key, gone) { if (!gone) listed[0] = true else if (listed[0]) leave() }
}

/** Hides what was confirmed removed until the owning client's own newer list agrees. */
@Composable
internal fun rememberListedSources(
    observed: List<io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot>
): List<io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot> {
    LaunchedEffect(observed) { RemovedTransfers.settle(observed) }
    val shown by remember(observed) { androidx.compose.runtime.derivedStateOf { RemovedTransfers.visible(observed) } }
    return shown
}
