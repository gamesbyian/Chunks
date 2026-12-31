package io.github.gamesbyian.chunks

import android.content.Context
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.BatchLocalCopy
import io.github.gamesbyian.chunks.model.PublicTrackerHandoff
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal data class BatchCopyFeedback(val text: String, val verified: Boolean)

private enum class LocalBatchHandoff { COPY, MOVE }

/** Batch Copy Transfer to the local device for the selected server transfers (job-only). */
@Composable
internal fun RemoteBatchLocalCopyPanel(
    selected: List<RemoteTransfer>,
    enabled: Boolean,
    run: suspend (List<BatchLocalCopy.Item>) -> BatchCopyFeedback,
    /** Batch Move step 1 (local Adds + journal); null hides it. */
    move: (suspend (List<BatchLocalCopy.Item>) -> BatchCopyFeedback)? = null,
    activity: ((StripItem?) -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val items = remember(selected) { selected.map { BatchLocalCopy.Item(it.hash, it.name, it.directory) } }
    var review by remember(items) { mutableStateOf<LocalBatchHandoff?>(null) }
    var running by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    fun publish(result: BatchCopyFeedback, ongoing: Boolean = false) {
        if (activity == null) {
            if (!ongoing) message = result.text
            return
        }
        val lines = result.text.lines()
        activity(StripItem("legacy-remote-batch-copy", lines.first(), ongoing, problem = !ongoing && !result.verified,
            justNow = result.verified, details = if (lines.first().length > 70) lines else lines.drop(1),
            dismiss = if (ongoing || result.verified) null else ({ activity(null) })))
    }
    fun submit(runBatch: suspend (List<BatchLocalCopy.Item>) -> BatchCopyFeedback, unexpected: String) {
        running = true
        publish(BatchCopyFeedback(tr("remote_batch_local_copy_panel.adding_to_the_local_device_one_at",
            "Adding to the local device one at a time…"), false), ongoing = true)
        scope.launch {
            try {
                publish(runBatch(items))
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                publish(BatchCopyFeedback(tr("remote_batch_local_copy_panel.batch_interrupted_check_the_local_device_list",
                    "Batch interrupted. Check the local device list before trying again."), false))
                throw cancel
            } catch (_: Exception) {
                publish(BatchCopyFeedback(unexpected, false))
            } finally {
                running = false
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("remote_batch_local_copy_panel.batch_copy_transfer_to_the_local_device", "Batch Copy Transfer to the local device"), fontWeight = FontWeight.Bold)
        OutlinedButton(onClick = { review = LocalBatchHandoff.COPY.takeUnless { it == review }; message = null },
            enabled = enabled && !running && selected.isNotEmpty() && selected.size <= BatchLocalCopy.MAX_ITEMS,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("remote_batch_local_copy_panel.copy_transfer_to_the_local_device",
                "Copy Transfer to the local device ({selectedCount})…",
                selected.size))
        }
        if (review == LocalBatchHandoff.COPY) {
            Text(tr("remote_batch_local_copy_panel.adds_each_selected_torrent_to_this_device",
                "Adds each selected torrent to this device as a new job at the local device's default download location, one at a " +
                "time, in metadata-only mode: nothing downloads until you start it. Downloaded remote files are not transferred and " +
                "the remote transfers stay as they are. Public tracker addresses are included; private torrents get their identity " +
                "only (their passkeys are never read), so they may find no peers."),
                style = MaterialTheme.typography.bodySmall)
            Button(onClick = {
                review = null
                submit(run, tr("remote_batch_local_copy_panel.the_batch_copy_stopped_unexpectedly_check_the",
                    "The batch copy stopped unexpectedly. Check the local device list; nothing is retried."))
            }, enabled = enabled && !running, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("remote_batch_local_copy_panel.confirm_copy_to_the_local_device", "Confirm copy to the local device"))
            }
        }
        if (move != null) {
            OutlinedButton(onClick = { review = LocalBatchHandoff.MOVE.takeUnless { it == review }; message = null },
                enabled = enabled && !running && selected.isNotEmpty() && selected.size <= BatchLocalCopy.MAX_ITEMS,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("remote_batch_local_copy_panel.move_transfer_to_the_local_device",
                    "Move Transfer to the local device ({selectedCount})…",
                    selected.size))
            }
            if (review == LocalBatchHandoff.MOVE) {
                Text(tr("remote_batch_local_copy_panel.moves_the_torrent_jobs_not_their_files",
                    "Moves the torrent jobs, not their files, in two steps. First each selected torrent is added to this device " +
                    "(metadata only) and confirmed there. Then you review and separately confirm removing the original remote jobs. " +
                    "Downloaded files stay on the remote client and keep using its storage; the local device may download everything " +
                    "again."),
                    style = MaterialTheme.typography.bodySmall)
                Button(onClick = {
                    review = null
                    submit(move, tr("remote_batch_local_copy_panel.the_batch_move_stopped_before_removal_check",
                        "The batch move stopped before removal. Check the local device list; nothing was removed."))
                }, enabled = enabled && !running, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("remote_batch_local_copy_panel.add_to_the_local_device_then_review",
                        "Add to the local device, then review removal"))
                }
            }
        }
        if (running && activity == null) Text(tr("remote_batch_local_copy_panel.adding_to_the_local_device_one_at",
            "Adding to the local device one at a time…"))
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Batch Move step 1: local Adds, then journal each confirmed local job at TARGET_VERIFIED. */
internal suspend fun runBatchLocalMove(
    context: Context, remote: RTorrentRemote, aliasScope: String, items: List<BatchLocalCopy.Item>,
    originalTransfers: List<RemoteTransfer>
): BatchCopyFeedback {
    var waiting = 0
    var journaled = 0
    var aliasCopied = 0
    var aliasFailed = 0
    val text = runBatchLocalCopy(context, remote, items) { report ->
        val store = TransferMoveStore(context)
        val aliases = TransferAliasStore(context)
        for ((item, result) in report.results) {
            if (result != BatchLocalCopy.Result.ADDED &&
                result != BatchLocalCopy.Result.ALREADY_ON_LOCAL) continue
            val original = originalTransfers.singleOrNull {
                it.hash.equals(item.infoHash, ignoreCase = true) &&
                    it.name == item.name && it.directory.startsWith("/")
            } ?: continue
            if (original.directory != item.sourceDirectory) continue
            // An "already" refusal reason or an Add result is not an
            // independent inventory observation. Never journal a Move as
            // target-verified, or carry presentation, until the local device proves
            // this exact job is currently registered.
            val record = TransferMove.start(TransferMove.Direction.SERVER_TO_LOCAL,
                item.infoHash, item.name, TransferMoveStore.scopeDigest(aliasScope),
                TransferMoveStore.hostLabel(aliasScope), sourceDirectory = original.directory)
            if (!TransferMove.sourceIdentityMatches(record, item.name, null, original.directory)) continue
            val seen = TransferMoveObservations.local(item.infoHash)
            if (!BatchLocalCopy.observedDestinationForMove(result, seen)) {
                if (seen == TransferMove.Observation.Unknown &&
                    LocalEngineHolder.current()?.let { pendingBatchDestination(it, record.infoHash) } == true &&
                    store.saveBatchTarget(record)) waiting++
                continue
            }
            if (!store.saveBatchTarget(record.copy(stage = TransferMove.Stage.TARGET_VERIFIED))) continue
            journaled++
            when (aliases.carryVerifiedMoveAlias(
                aliasScope, TransferCollectionStore.LOCAL_ENGINE_SCOPE, item.infoHash)) {
                TransferAliasStore.MoveAliasCarry.COPIED -> aliasCopied++
                TransferAliasStore.MoveAliasCarry.FAILED -> aliasFailed++
                else -> Unit
            }
        }
    }
    return BatchCopyFeedback(tr("remote_batch_local_copy_panel.ready_for_removal_review",
        "{textText}\n{journaled} ready for removal review.{detail}{detail2}{detail3}",
        text.text, journaled, (if (waiting > 0) tr("remote_batch_local_copy_panel.waiting_for_local_metadata_check_destinations_later",
            " {waiting} waiting for Local metadata. Check destinations later without adding again.",
            waiting) else ""), (if (aliasCopied > 0) tr("remote_batch_local_copy_panel.display_aliases_carried_to_this_device",
            " {aliasCopied} display aliases carried to this device.",
            aliasCopied) else ""), (if (aliasFailed > 0) tr("remote_batch_local_copy_panel.display_aliases_could_not_be_carried_edit",
            " {aliasFailed} display aliases could not be carried; edit them on the local device.",
            aliasFailed) else "")),
        items.isNotEmpty() && journaled == items.size && aliasFailed == 0)
}

/** The production runner: public-tracker magnets into the local device's verified default Place. */
internal suspend fun runBatchLocalCopy(
    context: Context, remote: RTorrentRemote, items: List<BatchLocalCopy.Item>,
    afterReport: suspend (BatchLocalCopy.Report) -> Unit = {}
): BatchCopyFeedback {
    BatchLocalCopy.validate(items)?.let { return BatchCopyFeedback(it, false) }
    val folder = withContext(Dispatchers.IO) {
        LocalDownloadPlaces.resolveSelected(context)?.let(LocalDownloadPlaces::materialize)
            ?.let { LocalOwnedAddFolder.prepare(it, "") }
    } ?: return BatchCopyFeedback(tr("remote_batch_local_copy_panel.the_local_has_no_verified_download_location",
        "The local has no verified download location yet. Open local transfers to set one up; nothing was added."), false)
    val report = BatchLocalCopy.run(items,
        magnetFor = { item ->
            TorrentIdentityHandoff.prepare(item.infoHash, item.name)?.let { identity ->
                val trackers = try {
                    (remote.readPublicTrackers(item.infoHash) as? RTorrentRemote.PublicTrackers.Urls)?.urls.orEmpty()
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { emptyList() }
                PublicTrackerHandoff.withTrackers(identity, trackers)
            }
        },
        addMetadataOnly = { magnet ->
            withContext(Dispatchers.IO) {
                LocalEngineHolder.get(context).addMagnet(magnet, folder, autoStartAfterMetadata = false)
            }
        })
    withContext(Dispatchers.IO) { afterReport(report) }
    return BatchCopyFeedback(report.summary() + report.results.filter { it.second != BatchLocalCopy.Result.ADDED }
        .take(10).joinToString("") { "\n• " + it.first.name.take(80) + ": " + it.second.label },
        report.results.all { it.second == BatchLocalCopy.Result.ADDED })
}


internal fun pendingBatchDestination(engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
                                     hash: String): Boolean = try {
    val row = engine.exactStatus(hash)
    row != null && !row.metadataKnown && engine.pendingRequest(hash, row.nativeReviewToken, row.savePath)?.let {
        it.v1 == hash && it.proposedV2 == null && it.indices == null
    } == true
} catch (_: Exception) { false }

@Composable
internal fun CheckLocalMoveTargets(context: Context, scopeKey: String, waiting: List<TransferMove.Record>,
                                   enabled: Boolean, onResult: (String) -> Unit) {
    if (waiting.isEmpty()) return
    val scope = rememberCoroutineScope()
    var checking by remember(scopeKey) { mutableStateOf(false) }
    Text(tr("remote_batch_local_copy_panel.check_whether_local_metadata_is_ready_this",
        "Check whether Local metadata is ready. This will not add jobs again or remove any source."))
    OutlinedButton(enabled = enabled && !checking, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        onClick = {
            checking = true
            scope.launch {
                try {
                    val confirmed = withContext(Dispatchers.IO) {
                        val store = TransferMoveStore(context)
                        val aliases = TransferAliasStore(context)
                        var count = 0
                        for (record in waiting) {
                            val seen = TransferMoveObservations.local(record.infoHash)
                            if (seen != TransferMove.Observation.Present) continue
                            if (!store.saveBatchTarget(record.copy(stage = TransferMove.Stage.TARGET_VERIFIED),
                                    requireWaiting = true)) continue
                            count++
                            aliases.carryVerifiedMoveAlias(scopeKey, TransferCollectionStore.LOCAL_ENGINE_SCOPE, record.infoHash)
                        }
                        count
                    }
                    onResult(tr("remote_batch_local_copy_panel.local_destinations_confirmed_no_source_jobs_removed",
                        "{confirmed} Local destinations confirmed. No source jobs removed.",
                        confirmed))
                } finally { checking = false }
            }
        }) { Text(if (checking) tr("remote_batch_local_copy_panel.checking_local_destinations", "Checking Local destinations…") else tr("remote_batch_local_copy_panel.check_local_destinations",
            "Check Local destinations ({waitingCount})",
            waiting.size)) }
}
