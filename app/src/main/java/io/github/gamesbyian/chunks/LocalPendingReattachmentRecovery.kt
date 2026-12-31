package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import io.github.gamesbyian.chunks.engine.LocalPendingReattachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * TRANSFER-FILE-RECOVERY: a reattachment stays pending until a stopped check confirms the
 * reviewed files. While pending, or when its backing no longer matches the review, the explicit
 * recovery is to restore the snapshot it replaced. Nothing is read from disk during composition;
 * the pending state is engine memory, read off the main thread.
 */
@Composable
internal fun LocalPendingReattachmentRecovery(owner: io.github.gamesbyian.chunks.engine.LocalFolderOwner,
    engine: () -> LocalDetailsPort? = { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }
) = key(owner) {
    val infoHash = owner.identity.legacyLocator()
    val scope = rememberCoroutineScope()
    val currentEngine by rememberUpdatedState(engine)
    val fence = LocalMutationFence.revision
    var pending by remember { mutableStateOf<LocalPendingReattachment?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(refresh) {
        while (true) {
            pending = withContext(Dispatchers.IO) {
                val port = currentEngine()
                if (port == null || !LocalFileRenamePlan.matches(port, infoHash, owner)) null
                else port.pendingReattachment(infoHash)
            }
            delay(2_000)
        }
    }
    fun restore() {
        confirm = false
        busy = true
        message = tr("local_pending_reattachment_recovery.restoring_the_previous_file_layout", "Restoring the previous file layout…")
        val sampledAt = fence.snapshot()
        scope.launch {
            try {
                message = if (!fence.isCurrent(sampledAt) || !fence.beginMutation())
                    tr("common.another_change_to_this_devices_transfers_is_2",
                        "Another change to this device's transfers is in progress. Nothing was changed.")
                else try {
                    when (val result = withContext(Dispatchers.IO) {
                        val port = currentEngine()
                        val row = port?.status(infoHash)
                        if (port == null || row == null || row.nativeReviewToken != owner.token ||
                            row.savePath != owner.place || !LocalFileRenamePlan.matches(port, infoHash, owner))
                            LocalFileRelink.Refused(tr("common.the_transfer_changed_since_review", "The transfer changed since review"))
                        else port.restorePriorLayout(infoHash, owner.token)
                    }) {
                        is LocalFileRelink.Relinked -> tr("local_pending_reattachment_recovery.restored_the_previous_file_layout_no_file",
                            "Restored the previous file layout. No file was moved or changed.")
                        is LocalFileRelink.Refused -> tr("local_pending_reattachment_recovery.not_restored",
                            "Not restored: {trimEnd}.",
                            result.reason.trimEnd('.'))
                        is LocalFileRelink.Uncertain -> tr("local_pending_reattachment_recovery.restoring_could_not_be_confirmed",
                            "Restoring could not be confirmed: {trimEnd}.",
                            result.reason.trimEnd('.'))
                    }
                } finally { fence.settledMutation() }
            } finally {
                busy = false
                refresh++
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.testTag(PENDING_REATTACHMENT_TAG)) {
        pending?.let { state ->
            if (!state.canRestore) {
                Text(tr("local_pending_reattachment_recovery.the_previous_layout_is_no_longer_retained",
                    "The previous layout is no longer retained. Put the original checked file back at its reviewed path, then use " +
                    "Recheck files. A replacement with the same contents cannot take its place. Start stays blocked until the check " +
                    "succeeds."),
                    style = MaterialTheme.typography.bodySmall)
                return@let
            }
            Text(if (state.unresolved) tr("local_pending_reattachment_recovery.a_reattached_file_is_no_longer_the",
                "A reattached file is no longer the file that was checked. Nothing is read or started. Restore the previous file " +
                "layout, or remove the transfer and keep its files.")
                else tr("local_pending_reattachment_recovery.a_reattachment_is_waiting_for_recheck_files",
                    "A reattachment is waiting for Recheck files to confirm it. Start stays refused until then, and both file layouts " +
                    "stay reserved."),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { confirm = true }, enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp).testTag("$PENDING_REATTACHMENT_TAG.restore")) {
                GlyphLabel(R.drawable.chunks_glyph_restore, tr("local_pending_reattachment_recovery.restore_previous_file_layout",
                    "Restore previous file layout…"))
            }
            if (confirm) ReviewableAlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text(tr("local_pending_reattachment_recovery.restore_the_previous_file_layout",
                    "Restore the previous file layout?")) },
                text = {
                    Text(tr("local_pending_reattachment_recovery.the_transfer_goes_back_to_the_files",
                        "The transfer goes back to the files it used before the reattachment. No file is moved, renamed or deleted. " +
                        "Run Recheck files before starting if any of those files changed."))
                },
                confirmButton = {
                    TextButton(onClick = ::restore, modifier = Modifier.testTag("$PENDING_REATTACHMENT_TAG.confirm")) {
                        Text(tr("local_pending_reattachment_recovery.restore_layout", "Restore layout"))
                    }
                },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr("common.cancel", "Cancel")) } }
            )
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$PENDING_REATTACHMENT_TAG.message"))
        }
    }
}

internal const val PENDING_REATTACHMENT_TAG = "local.pendingReattachment"
