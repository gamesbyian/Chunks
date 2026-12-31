package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalShareModeOutcome
import io.github.gamesbyian.chunks.engine.LocalShareModeStatus
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun LocalDetailsPort.reviewShareMode(hash: String, expected: UnifiedTransferObservation?) =
    readSeedSetting(hash, expected, ::shareMode)?.takeIf { (row, _) ->
        row.metadataKnown && (expected == null || expected.matchesLocalLifecycle(row))
    }

/**
 * O217: expert share mode for one stopped Local transfer, off by default. Entry needs explicit
 * consent; the engine records every file choice first and Exit restores them. Read off the main thread.
 */
@Composable
internal fun LocalDetailsShareMode(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    expected: UnifiedTransferObservation? = null
) {
    val disclosures = LocalSeedDisclosureState.current
    val standaloneExpanded = if (disclosures == null) rememberSaveable(infoHash) { mutableStateOf(false) } else null
    val expanded = disclosures?.shareMode ?: requireNotNull(standaloneExpanded).value
    var view by remember(infoHash, expected?.key, expected?.localRegistration, expected?.reportedSaveFolder, expected?.started) {
        mutableStateOf<Pair<LocalTransferStatus, LocalShareModeStatus>?>(null)
    }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    LaunchedEffect(infoHash, expanded, revision, refresh, expected?.key, expected?.localRegistration, expected?.reportedSaveFolder, expected?.started) {
        view = null
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try { engine()?.reviewShareMode(infoHash, expected) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    OutlinedButton(onClick = {
        if (disclosures == null) requireNotNull(standaloneExpanded).value = !expanded
        else disclosures.shareMode = !expanded
    },
        modifier = Modifier.pairInDetails().fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_SHARE_MODE)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide share mode" else "Share mode (expert)…")
    }
    if (expanded) ShareModeBody(locked, view?.second, view?.first, change) { refresh++ }
}

@Composable
private fun ShareModeBody(
    locked: Boolean, status: LocalShareModeStatus?, reviewed: LocalTransferStatus?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    refresh: () -> Unit
) {
    var consent by remember(reviewed, status) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(SHARE_MODE_EXPLANATION, style = MaterialTheme.typography.bodySmall)
        Text(shareModeLine(status, reviewed != null), style = MaterialTheme.typography.bodySmall)
        when {
            status == null || reviewed == null -> Unit
            !reviewed.stopped -> Text("Stop this transfer before changing share mode.")
            status.recorded -> OutlinedButton(
                onClick = { change { port -> shareModeFeedback(port.exitShareMode(reviewed)) } },
                enabled = !locked,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_SHARE_MODE_EXIT)
            ) { Text("Leave share mode and restore file choices") }
            status.live -> OutlinedButton(
                onClick = { change { port -> shareModeFeedback(port.clearShareMode(reviewed)) } },
                enabled = !locked,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_SHARE_MODE_EXIT)
            ) { Text("Turn off share mode without restoring choices") }
            !status.live && status.durable -> {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(consent, enabled = !locked, role = Role.Checkbox) { consent = it },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("LocalDetailsShareMode.1", checked = consent, onCheckedChange = null)
                    Text("I understand this transfer may never finish, and its file choices are set aside until I leave share mode.",
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(
                    onClick = { consent = false; change { port -> shareModeFeedback(port.enterShareMode(reviewed)) } },
                    enabled = !locked && consent,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_SHARE_MODE_ENTER)
                ) { Text("Use share mode") }
            }
        }
        OutlinedButton(onClick = refresh, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh share mode") }
    }
}

internal const val SHARE_MODE_EXPLANATION =
    "Share mode helps the swarm instead of downloading this torrent for you. libtorrent fetches only pieces it " +
        "can pass on to other peers, ignores your file choices, and may never finish or keep whole files. It " +
        "uses upload and download traffic. Chunks records every file choice before entry and restores them when " +
        "you leave. Stop the transfer before entering or leaving; file choice changes wait until you leave."

internal fun shareModeLine(status: LocalShareModeStatus?, read: Boolean): String = when {
    !read || status == null -> "Share mode could not be read. The local engine may not be running."
    status.live && status.recorded -> "Share mode is on. Your original file choices are recorded."
    status.recorded -> "Leaving share mode was interrupted. Leave it again to restore your recorded file choices."
    status.live -> "Share mode is on, but Chunks has no record of the earlier file choices. Turning it off keeps " +
        "every file skipped until you choose files again."
    !status.durable -> "Share mode is unavailable because file choices cannot be recorded on this device."
    else -> "Share mode is off."
}

internal fun shareModeFeedback(outcome: LocalShareModeOutcome): String = when (outcome) {
    LocalShareModeOutcome.ENTERED -> "Share mode is on. Start the transfer to share. It may never finish."
    LocalShareModeOutcome.EXITED -> "Share mode is off and your file choices are restored."
    LocalShareModeOutcome.CLEARED -> "Share mode is off. No earlier choices were recorded; choose this transfer's files again."
    LocalShareModeOutcome.NOT_STOPPED -> "Not changed. Stop this transfer first."
    LocalShareModeOutcome.NOT_FOUND -> "Not changed. This transfer is no longer in the local engine."
    LocalShareModeOutcome.CHANGED -> "Not changed. This transfer, its folder or its file choices changed. Refresh and review it again."
    LocalShareModeOutcome.NO_RECORD -> "Not changed. Chunks has no record of this transfer's earlier file choices."
    LocalShareModeOutcome.UNAVAILABLE -> "Not changed. File choices could not be recorded on this device."
    LocalShareModeOutcome.UNCERTAIN ->
        "Requested, but the result could not be confirmed. Refresh before trying again; your recorded file choices are kept."
}
