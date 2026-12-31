package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Journals one verified Copy so its Move can be finished later. Null when it could not be saved. */
internal suspend fun journalVerifiedCopy(
    store: TransferMoveStore, transfer: ClientJobTransfer, receipt: ClientJobTransfer.CopyResult.Copied,
    sourceClientId: String, targetClientId: String
): TransferMove.Record? {
    val job = transfer.sourceOf(receipt) ?: return null
    // A reported BEP 52 job never grants a v1 operation.
    if (job.reportedBep52 != null) return null
    val record = try {
        TransferMove.Record(TransferMove.Direction.CLIENT_TO_CLIENT, receipt.hash, job.name.take(2048),
            TransferMoveStore.scopeDigest(sourceClientId), "", TransferMove.Stage.TARGET_VERIFIED,
            sourceDirectory = job.downloadDirectory, targetScopeDigest = TransferMoveStore.scopeDigest(targetClientId))
    } catch (_: IllegalArgumentException) { return null }
    return withContext(Dispatchers.IO) { record.takeIf(store::saveVerifiedCopy) }
}

/** The original job exactly as its client reports it now, for a new review. Null when absent or not exact. */
internal suspend fun reviewRecordedSource(record: TransferMove.Record, source: ClientOperations): ClientTorrent? =
    source.client.torrent(record.infoHash)?.takeIf {
        it.hash.equals(record.infoHash, ignoreCase = true) && it.reportedBep52 == null
    }

/**
 * Runs one consented retirement of a journaled Move. REMOVAL_REQUESTED is durable before
 * the one job-only removal. A definite refusal leaves the Move ready; confirmed absence
 * ends it; anything else stays uncertain until a read-only check.
 */
internal suspend fun retireJournaledClientJob(
    store: TransferMoveStore, record: TransferMove.Record, sourceClientId: String, targetClientId: String,
    retire: suspend (journal: () -> Boolean) -> ClientOperationOutcome
): ClientOperationOutcome {
    val scoped = record.serverScopeDigest == TransferMoveStore.scopeDigest(sourceClientId) &&
        record.targetScopeDigest == TransferMoveStore.scopeDigest(targetClientId) &&
        record.stage == TransferMove.Stage.TARGET_VERIFIED
    if (!scoped || withContext(Dispatchers.IO) { record !in store.fromClient(sourceClientId, record.infoHash) })
        return ClientOperationOutcome.Refused(record.infoHash, tr("common.this_move_changed_source_kept", "This move changed; source kept"))
    var requested = false
    val outcome = retire {
        store.save(record.copy(stage = TransferMove.Stage.SOURCE_REMOVAL_REQUESTED)).also { requested = it }
    }
    withContext(Dispatchers.IO) {
        when {
            outcome is ClientOperationOutcome.Verified -> store.forgetAbsentSource(sourceClientId, record.infoHash)
            !requested -> Unit
            outcome is ClientOperationOutcome.Refused -> store.save(record)
            // A restart would read REQUESTED as uncertain; say so in this process too.
            else -> store.save(record.copy(stage = TransferMove.Stage.SOURCE_REMOVAL_UNCERTAIN))
        }
    }
    return outcome
}

/**
 * Removes only the [reviewed] original of a journaled v1 Move, once, under the caller's [ticket]. Shared by a batch the
 * person confirmed and by a saved permission that names this removal.
 */
internal suspend fun finishJobMove(
    store: TransferMoveStore, receipts: ProtocolOperationReceiptOwner, ticket: ProtocolOperationReceiptOwner.Ticket,
    record: TransferMove.Record, reviewed: ClientTorrent, sourceClientId: String, targetClientId: String,
    clients: () -> Pair<ClientOperations, ClientOperations>, ownerCurrent: () -> Boolean
): ClientOperationOutcome {
    val hash = record.infoHash
    val outcome = withContext(receipts.writeContext(ticket, ownerCurrent, tr("client_move_recovery.the_selected_connection_changed_source_kept",
        "The selected connection changed; source kept"))) {
        val opened = try { clients() }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        if (opened == null) ClientOperationOutcome.Refused(hash, tr("client_move_recovery.could_not_open_both_clients_source_kept",
            "Could not open both clients; source kept"))
        else retireJournaledClientJob(store, record, sourceClientId, targetClientId) { journal ->
            val (source, target) = opened
            ClientJobTransfer(source, target, sourceClientId, targetClientId)
                .retireReviewed(hash, reviewed, journal) {
                    ownerCurrent() && !receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(targetClientId, hash))
                }
        }
    }
    receipts.complete(ticket, outcome)
    return outcome
}

/** Read-only settlement of a removal whose result is unknown. Returns what to tell the person. */
internal suspend fun checkRecordedClientSource(
    store: TransferMoveStore, record: TransferMove.Record, sourceClientId: String,
    source: ClientOperations, stillAuthorized: () -> Boolean
): String {
    val seen = try {
        val row = source.client.torrent(record.infoHash)
        when {
            row == null -> TransferMove.Observation.Absent
            row.hash.equals(record.infoHash, ignoreCase = true) -> TransferMove.Observation.Present
            else -> TransferMove.Observation.Unknown
        }
    } catch (cancel: CancellationException) { throw cancel }
      catch (_: Exception) { TransferMove.Observation.Unknown }
    if (!stillAuthorized()) return tr("common.the_connection_changed_nothing_was_checked", "The connection changed. Nothing was checked.")
    val saveFailed = tr("common.could_not_save_the_result_on_this", "Could not save the result on this device. Check again.")
    return withContext(Dispatchers.IO) {
        when (val next = TransferMove.onSourceObserved(record, seen)) {
            is TransferMove.Next.Save -> if (store.save(next.record)) next.message else saveFailed
            is TransferMove.Next.Done ->
                if (store.forgetAbsentSource(sourceClientId, record.infoHash)) next.message else saveFailed
            is TransferMove.Next.Keep -> next.message
        }
    }
}

/** A receipt check that confirmed the job is gone also ends any unfinished Move from it. */
internal suspend fun forgetMovesFromAbsentJob(context: android.content.Context, owner: ProtocolOperationReceiptOwner,
                                              key: ProtocolOperationReceiptOwner.Key) {
    if (owner.receipt(key)?.phase != ProtocolOperationReceiptOwner.Phase.RECONCILED_ABSENT) return
    withContext(Dispatchers.IO) { TransferMoveStore(context).forgetAbsentSource(key.profileId, key.hash) }
}

/**
 * Moves from this exact job that an earlier Copy confirmed but nobody finished.
 * They outlive the screen, the connection and the process.
 */
@Composable
internal fun UnfinishedClientMoves(
    sourceClientId: String, hash: String, clientLabel: String, targets: List<ProtocolMoveTarget>,
    /** The Copy finished on this screen has its own action. */
    shownTargetId: String?,
    enabled: Boolean, targetClear: (ProtocolMoveTarget) -> Boolean,
    source: ClientOperations, stillAuthorized: () -> Boolean,
    onFinish: (TransferMove.Record, ProtocolMoveTarget, ClientTorrent) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { TransferMoveStore(context) }
    val revision by TransferMoveStore.clientRevision.collectAsState()
    val records by produceState(emptyList<TransferMove.Record>(), store, sourceClientId, hash, revision) {
        value = withContext(Dispatchers.IO) { store.fromClient(sourceClientId, hash) }
    }
    var notice by remember(sourceClientId, hash) { mutableStateOf<String?>(null) }
    val shown = shownTargetId?.let(TransferMoveStore::scopeDigest)
    for (record in records.filter { it.targetScopeDigest != shown }) {
        key(record.targetScopeDigest) {
            UnfinishedClientMove(record, clientLabel,
                targets.singleOrNull { TransferMoveStore.scopeDigest(it.id) == record.targetScopeDigest },
                enabled, targetClear, onFinish,
                review = { reviewRecordedSource(record, source).takeIf { stillAuthorized() } },
                check = { checkRecordedClientSource(store, record, sourceClientId, source, stillAuthorized) },
                forget = { withContext(Dispatchers.IO) { store.remove(record) } }) { notice = it }
        }
    }
    notice?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun UnfinishedClientMove(
    record: TransferMove.Record, clientLabel: String, target: ProtocolMoveTarget?, enabled: Boolean,
    targetClear: (ProtocolMoveTarget) -> Boolean, onFinish: (TransferMove.Record, ProtocolMoveTarget, ClientTorrent) -> Unit,
    review: suspend () -> ClientTorrent?, check: suspend () -> String, forget: suspend () -> Boolean, onNotice: (String?) -> Unit
) {
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    val ready = enabled && !working
    fun work(block: suspend () -> String?) {
        if (working) return
        working = true
        scope.launch { try { onNotice(block()) } finally { working = false } }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // A client that is not connected may be hidden by a privacy lock, so it is never named.
        Text(tr("client_move_recovery.unfinished_move_to",
            "Unfinished move to {targetLabel}",
            target?.label ?: tr("common.another_client", "another client")), style = MaterialTheme.typography.titleSmall)
        if (record.stage == TransferMove.Stage.TARGET_VERIFIED) {
            Text(tr("client_move_recovery.the_job_was_copied_there_the_original",
                "The job was copied there. The original job was kept on {clientLabel}.",
                clientLabel),
                style = MaterialTheme.typography.bodySmall)
            FinishClientMove(record, clientLabel, target, ready, targetClear, review = { show ->
                work {
                    val job = try { review() } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { null }
                    show(job)
                    if (job == null) tr("client_move_recovery.could_not_read_the_original_job_on",
                        "Could not read the original job on {clientLabel}. Nothing was changed.",
                        clientLabel) else null
                }
            }) { destination, job ->
                onNotice(null)
                onFinish(record, destination, job)
            }
            OutlinedButton(onClick = {
                work { if (forget()) tr("common.both_jobs_kept", "Both jobs kept.") else tr("common.could_not_save_this_choice_both_jobs",
                    "Could not save this choice. Both jobs were left in place.") }
            }, enabled = ready, modifier = button) { Text(tr("common.keep_both_jobs", "Keep both jobs")) }
        } else {
            Text(tr("client_move_recovery.removing_the_original_job_from_was_requested",
                "Removing the original job from {clientLabel} was requested, but the result is unknown. Nothing is repeated " +
                "automatically.",
                clientLabel),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { work(check) }, enabled = ready,
                modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE_RESUME_CHECK)) {
                Text(tr("common.check_original_job_without_changing_it", "Check original job without changing it"))
            }
        }
    }
}

@Composable
private fun FinishClientMove(
    record: TransferMove.Record, clientLabel: String, target: ProtocolMoveTarget?, ready: Boolean,
    targetClear: (ProtocolMoveTarget) -> Boolean, review: ((ClientTorrent?) -> Unit) -> Unit,
    onFinish: (ProtocolMoveTarget, ClientTorrent) -> Unit
) {
    // Consent belongs to the job just read and to this exact destination connection.
    val reviewed = remember(record, target?.connectionWitness) { mutableStateOf<ClientTorrent?>(null) }
    val job = reviewed.value
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    if (target == null) {
        Text(tr("common.connect_or_unlock_the_destination_client_to", "Connect or unlock the destination client to finish this move."), style = MaterialTheme.typography.bodySmall)
    } else if (!targetClear(target)) {
        Text(tr("client_move_recovery.check_the_earlier_request_on_first",
            "Check the earlier request on {targetLabel} first.",
            target.label), style = MaterialTheme.typography.bodySmall)
    } else if (job == null) {
        OutlinedButton(onClick = { review { reviewed.value = it } }, enabled = ready,
            modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE_RESUME)) { Text(tr("common.review_finishing_the_move",
                "Review finishing the move…")) }
    } else {
        Text(tr("client_move_recovery.on_now",
            "On {clientLabel} now: {jobName}{downloadDirectory}",
            clientLabel, job.name, (job.downloadDirectory?.let { "\n$it" } ?: "")),
            style = MaterialTheme.typography.bodySmall)
        if (!TransferMove.sourceIdentityMatches(record, job.name, null, job.downloadDirectory))
            Text(tr("client_move_recovery.its_name_or_folder_changed_since_it",
                "Its name or folder changed since it was copied. Make sure this is the job you want to remove."),
                style = MaterialTheme.typography.bodySmall)
        Text(tr("client_move_recovery.removes_only_the_job_from_its_downloaded",
            "Removes only the job from {clientLabel}. Its downloaded files stay there and keep using storage. {targetLabel} downloads " +
            "its own copy. Both clients are checked again first.",
            clientLabel, target.label),
            style = MaterialTheme.typography.bodySmall)
        Button(onClick = { reviewed.value = null; onFinish(target, job) }, enabled = ready,
            modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE_RESUME_CONFIRM)) {
            Text(tr("client_move_recovery.remove_job_from_keep_files", "Remove job from {clientLabel} (keep files)", clientLabel))
        }
    }
}

/** Whether Details must keep its Copy/Move surface for a Move even without a connected destination. */
@Composable
internal fun rememberUnfinishedClientMove(sourceClientId: String, hash: String): Boolean {
    val context = LocalContext.current.applicationContext
    val revision by TransferMoveStore.clientRevision.collectAsState()
    val found by produceState(false, context, sourceClientId, hash, revision) {
        value = withContext(Dispatchers.IO) { TransferMoveStore(context).fromClient(sourceClientId, hash).isNotEmpty() }
    }
    return found
}

/** Ends Moves whose original job a complete current list no longer shows, however it was removed. */
@Composable
internal fun SettleAbsentClientMoves(sources: List<EnvironmentTransferSnapshot>) {
    val context = LocalContext.current.applicationContext
    val needed by TransferMoveStore.mayHaveClientMoves.collectAsState()
    if (needed) LaunchedEffect(context, sources) {
        withContext(Dispatchers.IO) {
            settleAbsentClientMoves(TransferMoveStore(context), sources) {
                LocalEngineHolder.current()?.takeIf { it.restoreProblems.isEmpty() }?.completeIdentityInventory()
            }
        }
    }
}

/**
 * This device's displayed list leaves out jobs it could not restore or read, so a missing
 * row there proves nothing. Only the engine's own complete inventory can; null means unknown.
 */
internal fun settleAbsentClientMoves(store: TransferMoveStore, sources: List<EnvironmentTransferSnapshot>,
                                     localInventory: () -> List<String>?) {
    val local = EnvironmentSnapshots.LOCAL
    val listed = sources.filter { it.canClaimCompleteLiveInventory }.associate { source ->
        source.environment.value to source.transfers.flatMapTo(mutableSetOf()) {
            listOf(it.key.infoHash.lowercase(java.util.Locale.ROOT), it.key.storedIdentity())
        }
    }.toMutableMap()
    val missingLocal = listed[local.value]?.let { rows ->
        val scope = TransferMoveStore.scopeDigest(local.value)
        store.all(TransferMove.Direction.CLIENT_TO_CLIENT, scope).any { !it.listedIn(rows) }
    } == true
    if (missingLocal) {
        val complete = localInventory()
        if (complete == null) listed -= local.value
        else listed.getValue(local.value) += complete.map { it.lowercase(java.util.Locale.ROOT) }
    }
    store.forgetAbsentSources(listed)
}
