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
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
        return ClientOperationOutcome.Refused(record.infoHash, "This move changed; source kept")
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
    val outcome = withContext(RemoteWriteOwnerFence(ownerCurrent) + ClientOperationWriteBoundary {
        if (!ownerCurrent() || !receipts.possibleWrite(ticket))
            throw ClientRefusedException("The selected connection changed; source kept")
    }) {
        val opened = try { clients() }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        if (opened == null) ClientOperationOutcome.Refused(hash, "Could not open both clients; source kept")
        else retireJournaledClientJob(store, record, sourceClientId, targetClientId) { journal ->
            val (source, target) = opened
            ClientJobTransfer(source, source.client, target, target.client, sourceClientId, targetClientId)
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
    if (!stillAuthorized()) return "The connection changed. Nothing was checked."
    val saveFailed = "Could not save the result on this device. Check again."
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
        Text("Unfinished move to ${target?.label ?: "another client"}", style = MaterialTheme.typography.titleSmall)
        if (record.stage == TransferMove.Stage.TARGET_VERIFIED) {
            Text("The job was copied there. The original job was kept on $clientLabel.",
                style = MaterialTheme.typography.bodySmall)
            FinishClientMove(record, clientLabel, target, ready, targetClear, review = { show ->
                work {
                    val job = try { review() } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { null }
                    show(job)
                    if (job == null) "Could not read the original job on $clientLabel. Nothing was changed." else null
                }
            }) { destination, job ->
                onNotice(null)
                onFinish(record, destination, job)
            }
            OutlinedButton(onClick = {
                work { if (forget()) "Both jobs kept." else "Could not save this choice. Both jobs were left in place." }
            }, enabled = ready, modifier = button) { Text("Keep both jobs") }
        } else {
            Text("Removing the original job from $clientLabel was requested, but the result is unknown. Nothing is repeated automatically.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { work(check) }, enabled = ready,
                modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE_RESUME_CHECK)) {
                Text("Check original job without changing it")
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
        Text("Connect or unlock the destination client to finish this move.", style = MaterialTheme.typography.bodySmall)
    } else if (!targetClear(target)) {
        Text("Check the earlier request on ${target.label} first.", style = MaterialTheme.typography.bodySmall)
    } else if (job == null) {
        OutlinedButton(onClick = { review { reviewed.value = it } }, enabled = ready,
            modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE_RESUME)) { Text("Review finishing the move…") }
    } else {
        Text("On $clientLabel now: ${job.name}" + (job.downloadDirectory?.let { "\n$it" } ?: ""),
            style = MaterialTheme.typography.bodySmall)
        if (!TransferMove.sourceIdentityMatches(record, job.name, null, job.downloadDirectory))
            Text("Its name or folder changed since it was copied. Make sure this is the job you want to remove.",
                style = MaterialTheme.typography.bodySmall)
        Text("Removes only the job from $clientLabel. Its downloaded files stay there and keep using storage. " +
            "${target.label} downloads its own copy. Both clients are checked again first.",
            style = MaterialTheme.typography.bodySmall)
        Button(onClick = { reviewed.value = null; onFinish(target, job) }, enabled = ready,
            modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE_RESUME_CONFIRM)) {
            Text("Remove job from $clientLabel (keep files)")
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
        store.all(TransferMove.Direction.CLIENT_TO_CLIENT).any { it.serverScopeDigest == scope && !it.listedIn(rows) }
    } == true
    if (missingLocal) {
        val complete = localInventory()
        if (complete == null) listed -= local.value
        else listed.getValue(local.value) += complete.map { it.lowercase(java.util.Locale.ROOT) }
    }
    store.forgetAbsentSources(listed)
}
