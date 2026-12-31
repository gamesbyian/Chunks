package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import io.github.gamesbyian.chunks.l10n.tr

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
        if (!removalChoosing(row.key, open)) ActionTile(if (running) tr("common.removing", "Removing…") else tr("common.remove", "Remove"), RemovalColours.Keep,
            onClick = { TransferRemovals.dismiss(row.key); setOpen(true) }, enabled = !running,
            modifier = Modifier.fillMaxWidth().then(if (compact) Modifier.weight(1f) else Modifier).testTag(ChunksSemantics.TRANSFER_REMOVE).semantics {
                contentDescription = tr("transfer_removal_controls.remove", "Remove {displayName}", row.displayName)
                if (running) stateDescription = tr("common.in_progress", "In progress")
            }, icon = R.drawable.chunks_glyph_remove, stacked = compact, compact = compact, unavailable = target == null,
            identity = tr("common.remove", "Remove"), ink = RemovalColours.Ink)
        else RemovalChoices(row, target, privacyScope, problemWithFiles, close = { setOpen(false) }) { deleteFiles ->
            setOpen(false)
            onRemove(requireNotNull(target), deleteFiles)
        }
    }
}

/** True while this transfer's Remove shows its two outcomes. A removal under way never does. */
internal fun removalChoosing(key: UnifiedTransferKey, open: Boolean): Boolean =
    open && TransferRemovals.run(key)?.phase != RemovalPhase.RUNNING

/** Checking the files is a read. It never holds back the ordinary choice, which keeps them. */
internal sealed interface FileChoice {
    data object Checking : FileChoice
    data object Ready : FileChoice
    data class Unavailable(val reason: String) : FileChoice
}

/** Reads once, for as long as this transfer's choice may be used, whether its files can be deleted with it. */
@Composable
internal fun rememberFileChoice(row: UnifiedTransferObservation, target: RemovalTarget,
                                problem: suspend (UnifiedTransferObservation, RemovalTarget) -> String?): FileChoice {
    var files by remember(row.key) { mutableStateOf<FileChoice>(FileChoice.Checking) }
    val asked by rememberUpdatedState(target)
    LaunchedEffect(row.key) {
        files = problem(row, asked)?.let(FileChoice::Unavailable) ?: FileChoice.Ready
    }
    return files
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
            Text(tr("transfer_removal_controls.connect_to_this_transfers_client_to_remove",
                "Connect to this transfer's client to remove it."), Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall)
            CancelRemoval(row.displayName, close)
        }
        return
    }
    val files = rememberFileChoice(row, target, problemWithFiles)
    val confirmSensitive = rememberSensitiveActionGate(privacyScope)
    val keep: @Composable (Modifier) -> Unit = { cell ->
        ActionTile(tr("transfer_removal_controls.remove_transfer", "Remove transfer"), RemovalColours.Keep, onClick = { choose(false) },
            modifier = cell.testTag(ChunksSemantics.TRANSFER_REMOVE_KEEP).semantics {
                contentDescription = tr("transfer_removal_controls.remove_transfer_its_files_are_kept",
                    "Remove transfer {displayName}. Its files are kept",
                    row.displayName) }, stacked = false, ink = RemovalColours.Ink)
    }
    val delete: @Composable (Modifier) -> Unit = { cell ->
        ActionTile(tr("transfer_removal_controls.remove_transfer_data", "Remove transfer + data"), RemovalColours.WithData,
            onClick = { confirmSensitive(tr("common.delete_this_transfers_files", "Delete this transfer's files")) { choose(true) } },
            enabled = files == FileChoice.Ready,
            modifier = cell.testTag(ChunksSemantics.TRANSFER_REMOVE_DATA).semantics {
                contentDescription = tr("transfer_removal_controls.remove_transfer_and_permanently_delete_its_files",
                    "Remove transfer {displayName} and permanently delete its files",
                    row.displayName)
                if (files == FileChoice.Checking) stateDescription = tr("common.checking_2", "Checking")
            }, stacked = false, ink = RemovalColours.Ink)
    }
    // One line at ordinary text sizes. Large text gets full-width choices, so nothing is clipped.
    if (LocalDensity.current.fontScale >= 1.5f) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        keep(Modifier.fillMaxWidth())
        delete(Modifier.fillMaxWidth())
        TextButton(onClick = close, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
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
    modifier = Modifier.size(48.dp).semantics { contentDescription = tr("transfer_removal_controls.cancel_removing",
        "Cancel removing {name}",
        name) }) {
    Text("×", style = MaterialTheme.typography.headlineSmall)
}

/** What the Transfers screen gives every Remove it shows, in its list and in Details. */
internal class RemovalHost(
    private val opened: androidx.compose.runtime.MutableState<String?>,
    val target: (UnifiedTransferObservation) -> RemovalTarget?,
    val privacyScope: (UnifiedTransferKey) -> String?,
    val start: (UnifiedTransferObservation, RemovalTarget, Boolean) -> Unit,
    /** Says why a choice is not possible, away from the list, so no card moves. */
    val explain: (String) -> Unit = {},
    val problemWithFiles: suspend (UnifiedTransferObservation, RemovalTarget) -> String? = ::fileDeletionProblem
) {
    fun asking(key: UnifiedTransferKey) = opened.value == rowKeyText(key)
    fun ask(key: UnifiedTransferKey, open: Boolean) { opened.value = if (open) rowKeyText(key) else null }
}

@Composable
internal fun HostedRemoveControl(host: RemovalHost, row: UnifiedTransferObservation, modifier: Modifier = Modifier,
                                 compact: Boolean = false) =
    TransferRemoveControl(row, host.target(row), host.asking(row.key), { host.ask(row.key, it) },
        host.privacyScope(row.key), modifier, host.problemWithFiles, compact = compact) { target, deleteFiles -> host.start(row, target, deleteFiles) }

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

/** The removal that one row's swipe can offer in place of its actions. */
internal class SwipeRemoval(val host: RemovalHost, val row: UnifiedTransferObservation) {
    val asking: Boolean get() = removalChoosing(row.key, host.asking(row.key))
    fun ask(open: Boolean) = host.ask(row.key, open)
}

/**
 * Remove, Remove + data and Cancel, in the room of Move, Remove and Share. [files] is read ahead from the moment the
 * actions show, so the choice is normally ready when it is asked for. It decides only whether the tile can be pressed: the
 * removal checks the exact client, transfer and its files again before anything is sent.
 */
@Composable
internal fun SwipeRemovalChoices(removal: SwipeRemoval, target: RemovalTarget?, files: FileChoice?, stacked: Boolean,
                                 modifier: Modifier, close: () -> Unit, done: () -> Unit) {
    PartBackHandler(onBack = close)
    val name = removal.row.displayName
    val confirmSensitive = rememberSensitiveActionGate(removal.host.privacyScope(removal.row.key))
    fun start(deleteFiles: Boolean) {
        done()
        removal.host.start(removal.row, requireNotNull(target), deleteFiles)
    }
    val connect = tr("transfer_removal_controls.connect_to_this_transfers_client_to_remove",
        "Connect to this transfer's client to remove it.")
    val refusal = if (target == null) connect else (files as? FileChoice.Unavailable)?.reason
    val keep: @Composable (Modifier) -> Unit = { cell ->
        ActionTile(tr("common.remove", "Remove"), RemovalColours.Keep, { if (target == null) removal.host.explain(connect) else start(false) },
            cell.testTag(ChunksSemantics.TRANSFER_REMOVE_KEEP).semantics {
                contentDescription = tr("transfer_removal_controls.remove_transfer_its_files_are_kept_2",
                    "Remove transfer {name}. Its files are kept{detail}",
                    name, if (target == null) ". $connect" else "")
            }, unavailable = target == null, compact = true, identity = tr("transfer_removal_controls.remove_transfer", "Remove transfer"), ink = RemovalColours.Ink)
    }
    val delete: @Composable (Modifier) -> Unit = { cell ->
        ActionTile(tr("transfer_removal_controls.remove_data", "Remove + data"), RemovalColours.WithData, {
            if (refusal != null) removal.host.explain(refusal)
            else confirmSensitive(tr("common.delete_this_transfers_files", "Delete this transfer's files")) { start(true) }
        }, cell.testTag(ChunksSemantics.TRANSFER_REMOVE_DATA).semantics {
            contentDescription = tr("transfer_removal_controls.remove_transfer_and_permanently_delete_its_files_2",
                "Remove transfer {name} and permanently delete its files{refusal}",
                name, refusal?.let { ". $it" }.orEmpty())
            if (refusal == null && files != FileChoice.Ready) stateDescription = tr("common.checking_2", "Checking")
        }, enabled = refusal != null || files == FileChoice.Ready, unavailable = refusal != null, compact = true,
            identity = tr("transfer_removal_controls.remove_transfer_data", "Remove transfer + data"), ink = RemovalColours.Ink)
    }
    val cancel: @Composable (Modifier) -> Unit = { cell ->
        TextButton(onClick = close, modifier = cell.heightIn(min = 48.dp).semantics { contentDescription = tr("transfer_removal_controls.cancel_removing",
            "Cancel removing {name}",
            name) },
            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
            // On the canvas beside the card, so it takes the canvas's own ink.
            Text(if (stacked) tr("common.cancel", "Cancel") else "×", color = ChunksColors.Text,
                style = if (stacked) MaterialTheme.typography.labelMedium else MaterialTheme.typography.headlineSmall)
        }
    }
    if (stacked) Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        val cell = Modifier.weight(1f, fill = false).fillMaxWidth()
        keep(cell); delete(cell); cancel(Modifier.fillMaxWidth())
    } else Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        val cell = Modifier.weight(1f).height(SwipeChoiceHeight)
        keep(cell); delete(cell); cancel(Modifier.width(36.dp))
    }
}

private val SwipeChoiceHeight = 64.dp
