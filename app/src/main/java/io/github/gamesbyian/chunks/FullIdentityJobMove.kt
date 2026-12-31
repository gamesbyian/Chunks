package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.FullIdentityJobTransfer
import io.github.gamesbyian.chunks.rpc.FullJob
import io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** What one full-identity Copy did, and the durable Move journal of a verified one. */
internal class FullCopyAttempt(val result: FullIdentityJobTransfer.CopyResult, val record: TransferMove.Record?)

/**
 * One v2 or hybrid job Copy. The destination receipt is journaled before the Add,
 * under the complete identity, and the verified Copy is journaled so that its
 * Move can be finished later. [keepLookupChoice] runs before the one write.
 * [approve] is set only for an automatic Copy: it must be recorded in [history] first,
 * and it returns the exact definition to register or null to stop.
 */
internal suspend fun performFullJobCopy(
    store: TransferMoveStore, receipts: ProtocolOperationReceiptOwner, ticket: ProtocolOperationReceiptOwner.Ticket,
    transfer: FullIdentityJobTransfer, identity: TorrentIdentity, sourceClientId: String, targetClientId: String,
    keepLookupChoice: () -> Boolean, history: RoutingHistory? = null, approvedFolder: String? = null,
    approve: (suspend (RoutingHistory.Entry, FullJob, ByteArray) -> ByteArray?)? = null, ownerCurrent: () -> Boolean
): FullCopyAttempt {
    val key = identity.storedIdentity()
    val begun = withContext(Dispatchers.IO) { if (ownerCurrent()) history?.begin(
        if (approve == null) RoutingHistory.Match.MANUAL else RoutingHistory.Match.AUTOMATIC) else null }
    val result = try {
        if (approve != null && begun == null)
            FullIdentityJobTransfer.CopyResult.Refused(tr("full_identity_job_move.the_automatic_copy_could_not_be_recorded",
                "The automatic copy could not be recorded, or it was sent before"))
        else withContext(RemoteWriteOwnerFence(ownerCurrent)) {
            transfer.copy(identity, beforeWrite = {
                if (!ownerCurrent() || !keepLookupChoice() || !receipts.possibleWrite(ticket))
                    throw io.github.gamesbyian.chunks.rpc.ClientRefusedException(tr("full_identity_job_move.the_copy_could_not_be_recorded",
                        "The copy could not be recorded"))
            }, stillAuthorized = ownerCurrent, approvedFolder = approvedFolder, approve = { job, exported ->
                if (approve == null || begun == null) exported else approve(begun, job, exported)
            })
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        FullIdentityJobTransfer.CopyResult.NotCopied(
            ClientOperationOutcome.Uncertain(key, tr("common.the_destination_result_could_not_be_confirmed",
                "The destination result could not be confirmed")))
    }
    receipts.complete(ticket, when (result) {
        is FullIdentityJobTransfer.CopyResult.Copied -> ClientOperationOutcome.Verified(key, null)
        is FullIdentityJobTransfer.CopyResult.NotCopied -> result.outcome
        is FullIdentityJobTransfer.CopyResult.Refused -> ClientOperationOutcome.Refused(key, result.reason)
    })
    // History is presentation only; an interrupted Copy stays recorded as requested.
    if (history != null && begun != null) withContext(Dispatchers.IO) {
        history.settle(begun, when (result) {
            is FullIdentityJobTransfer.CopyResult.Copied -> RoutingHistory.Copy.VERIFIED
            is FullIdentityJobTransfer.CopyResult.Refused -> RoutingHistory.Copy.REFUSED
            is FullIdentityJobTransfer.CopyResult.NotCopied -> RoutingHistory.Copy.UNCONFIRMED
        }, null)
    }
    val record = if (result !is FullIdentityJobTransfer.CopyResult.Copied) null else try {
        TransferMove.Record(TransferMove.Direction.CLIENT_TO_CLIENT, key, result.source.name.take(2048),
            TransferMoveStore.scopeDigest(sourceClientId), "", TransferMove.Stage.TARGET_VERIFIED,
            sourceDirectory = result.source.directory?.takeIf { it.startsWith("/") && it.length <= 4096 &&
                it.none(Char::isISOControl) },
            targetScopeDigest = TransferMoveStore.scopeDigest(targetClientId))
    } catch (_: IllegalArgumentException) { null }
    val saved = record?.let { withContext(Dispatchers.IO) { it.takeIf(store::saveVerifiedCopy) } }
    return FullCopyAttempt(result, saved)
}

/** History needs both account scopes; without them a Copy still runs and nothing is recorded. */
internal fun fullJobHistory(context: Context, sourceScope: String?, targetScope: String?, stored: String): RoutingHistory? =
    if (sourceScope == null || targetScope == null) null
    else RoutingHistory(context.noBackupFilesDir, sourceScope, targetScope, stored)

/** The last Copy each way between this account and [target] for one complete identity. */
@Composable
private fun FullJobRoutingHistory(
    context: Context, sourceAliasScope: String?, target: ProtocolMoveTarget, identity: TorrentIdentity,
    createSource: () -> FullIdentityJobPort?, enabled: Boolean, current: () -> Boolean
) {
    val from = sourceAliasScope ?: return
    val to = target.aliasScope ?: return
    val stored = identity.storedIdentity()
    for (reverse in listOf(false, true)) key(from, to, stored, reverse, target.connectionWitness) {
        val history = remember {
            if (reverse) RoutingHistory(context.noBackupFilesDir, to, from, stored)
            else RoutingHistory(context.noBackupFilesDir, from, to, stored)
        }
        RoutingHistoryPanel(history, target.label, reverse, enabled, current) {
            val here = createSource()
            val there = target.fullPort()
            if (here == null || there == null) null else RoutingHistory.inspectFull(current,
                { (if (reverse) there else here).fullJob(identity) },
                { (if (reverse) here else there).fullJob(identity) })
        }
    }
}

/** Removes only the reviewed original of a journaled full-identity Move, once. */
internal suspend fun finishFullJobMove(
    store: TransferMoveStore, receipts: ProtocolOperationReceiptOwner, record: TransferMove.Record, reviewed: FullJob,
    transfer: FullIdentityJobTransfer, sourceClientId: String, targetClientId: String,
    rule: io.github.gamesbyian.chunks.model.TransferActionOrigin? = null, ownerCurrent: () -> Boolean
): ClientOperationOutcome {
    val key = ProtocolOperationReceiptOwner.Key(sourceClientId, record.infoHash)
    val ticket = receipts.begin(key, RemoteCredentialLock.capture().toString(),
        ProtocolOperationKind.FULL_RETIRE_SOURCE)
        ?: return ClientOperationOutcome.Refused(record.infoHash, tr("common.check_the_previous_operation_first",
            "Check the previous operation first"))
    ticket.rule = rule
    return try {
        val outcome = if (record.fullIdentity != reviewed.identity)
            ClientOperationOutcome.Refused(record.infoHash, tr("common.this_move_changed_source_kept", "This move changed; source kept"))
        else withContext(RemoteWriteOwnerFence(ownerCurrent)) {
            retireJournaledClientJob(store, record, sourceClientId, targetClientId) { journal ->
                transfer.retireSource(reviewed, { receipts.possibleWrite(ticket) && journal() }, ownerCurrent)
            }
        }
        receipts.complete(ticket, outcome)
        outcome
    } finally { receipts.cancel(ticket) }
}

/** Read-only settlement of a removal whose result is unknown. Returns what to tell the person. */
internal suspend fun checkFullJobSource(
    store: TransferMoveStore, record: TransferMove.Record, sourceClientId: String, source: FullIdentityJobPort,
    stillAuthorized: () -> Boolean
): String {
    val identity = record.fullIdentity ?: return tr("full_identity_job_move.this_move_changed_nothing_was_checked",
        "This move changed. Nothing was checked.")
    val seen = try {
        if (source.fullJob(identity) == null) TransferMove.Observation.Absent else TransferMove.Observation.Present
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

/** Carries the Chunks name and artwork of a verified Copy. False when they may not have been kept. */
internal suspend fun carryFullJobNames(
    context: Context, stored: String, sourceClientId: String, sourceAliasScope: String?, target: ProtocolMoveTarget,
    ownerCurrent: () -> Boolean
): Boolean = try {
    carryJobPresentation(context, stored, sourceClientId, sourceAliasScope, target, ownerCurrent)
        ?.first != TransferAliasStore.MoveAliasCarry.FAILED
} catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { false }

/** Removes only the reviewed job, once, under the complete identity. Its files are kept unless [deleteFiles]. */
internal suspend fun performFullJobRemove(
    receipts: ProtocolOperationReceiptOwner, clientId: String, port: FullIdentityJobPort, reviewed: FullJob,
    deleteFiles: Boolean = false, ownerCurrent: () -> Boolean
): ClientOperationOutcome {
    val stored = reviewed.identity.storedIdentity()
    val ticket = receipts.begin(ProtocolOperationReceiptOwner.Key(clientId, stored),
        RemoteCredentialLock.capture().toString(),
        if (deleteFiles) ProtocolOperationKind.FULL_REMOVE_DATA else ProtocolOperationKind.FULL_REMOVE_JOB)
        ?: return ClientOperationOutcome.Refused(stored, tr("common.check_the_previous_operation_first",
            "Check the previous operation first"))
    return try {
        val outcome = withContext(RemoteWriteOwnerFence(ownerCurrent)) {
            val beforeWrite = {
                if (!ownerCurrent() || !receipts.possibleWrite(ticket))
                    throw io.github.gamesbyian.chunks.rpc.ClientRefusedException(tr("full_identity_job_move.the_connection_changed_job_kept",
                        "The connection changed; job kept"))
            }
            if (deleteFiles) port.removeFullJobAndFiles(reviewed, beforeWrite) else port.removeFullJob(reviewed, beforeWrite)
        }
        receipts.complete(ticket, outcome)
        outcome
    } finally { receipts.cancel(ticket) }
}

/** Removal of one v2 or hybrid job from a remote client. Its files stay unless the person asks for their deletion. */
@Composable
internal fun FullIdentityJobRemove(
    clientId: String, clientLabel: String, identity: TorrentIdentity, createPort: () -> FullIdentityJobPort?,
    current: Boolean, onChanged: () -> Unit,
    /** The screen shows its own Remove for this exact job. Only an earlier result and its check stay here. */
    removeHosted: Boolean = false, ownerCurrent: () -> Boolean
) {
    val context = LocalContext.current.applicationContext
    val receipts = remember(context) {
        ProtocolOperationReceipts.install(context)
        ProtocolOperationReceipts.owner
    }
    val stored = identity.storedIdentity()
    val latest by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    var reviewed by remember(clientId, stored) { mutableStateOf<FullJob?>(null) }
    var deletable by remember(clientId, stored) { mutableStateOf<FullIdentityJobPort?>(null) }
    var deleteFiles by remember(reviewed) { mutableStateOf(false) }
    val confirmSensitive = rememberSensitiveActionGate()
    var busy by remember(clientId, stored) { mutableStateOf(false) }
    var notice by remember(clientId, stored) { mutableStateOf("") }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun work(block: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { notice = block() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { notice = tr("full_identity_job_move.that_could_not_be_confirmed_nothing_will",
                "That could not be confirmed. Nothing will be retried automatically.") }
            finally { busy = false }
        }
    }
    val receipt = receipts.receipt(ProtocolOperationReceiptOwner.Key(clientId, stored))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val job = reviewed
        if (removeHosted) Unit
        else if (job == null) OutlinedButton(onClick = { work {
            val port = createPort()
            deletable = port?.takeIf { it.deletesFullJobFiles }
            reviewed = port?.fullJob(identity)?.takeIf { latest() }
            if (reviewed == null) tr("full_identity_job_move.could_not_read_this_job_on_nothing",
                "Could not read this job on {clientLabel}. Nothing was changed.",
                clientLabel) else ""
        } }, enabled = current && !busy && receipt?.blocksWrites != true,
            modifier = button.testTag(ChunksSemantics.FULL_JOB_REMOVE)) { Text(tr("full_identity_job_move.remove_job", "Remove job…")) }
        else {
            if (!deleteFiles) Text(tr("full_identity_job_move.removes_from_nothing_is_deleted_from_storage",
                "Removes {jobName} from {clientLabel}.{directory} Nothing is deleted from storage.",
                job.name, clientLabel, (job.directory?.let { tr("full_identity_job_move.its_files_stay_in", " Its files stay in {value}.", it) } ?: "")), style = MaterialTheme.typography.bodySmall)
            val counted = deletable as? io.github.gamesbyian.chunks.rpc.QBittorrentClient
            val registration = job.registration as? io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
            if (counted != null && registration != null && job.directory != null) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = deleteFiles, enabled = !busy,
                    role = Role.Checkbox, onValueChange = { deleteFiles = it }).testTag(FULL_JOB_DELETE_FILES),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("FullIdentityJobMove.1", checked = deleteFiles, onCheckedChange = null)
                    Text(tr("full_identity_job_move.also_delete_its_downloaded_files_on",
                        "Also delete its downloaded files on {clientLabel}",
                        clientLabel), Modifier.padding(start = 8.dp))
                }
                if (deleteFiles) {
                    Text(tr("full_identity_job_move.permanently_deletes_the_files_of_in_this",
                        "Permanently deletes the files of {jobName} in {directory}. This cannot be undone.",
                        job.name, job.directory),
                        style = MaterialTheme.typography.bodySmall)
                    RemoteDeleteSpace(registration.locator, clientLabel,
                        remember(counted, registration) { QBittorrentRegisteredView(counted, registration) })
                }
            }
            Button(onClick = {
                val withFiles = deleteFiles
                val remove = {
                    reviewed = null
                    work {
                        val port = createPort() ?: return@work tr("full_identity_job_move.is_not_available",
                            "{clientLabel} is not available.",
                            clientLabel)
                        val outcome = performFullJobRemove(receipts, clientId, port, job, withFiles) { latest() }
                        onChanged()
                        ProtocolOperationText.describe(if (withFiles) tr("common.remove_and_delete_files", "Remove and delete files") else tr("common.remove_job", "Remove job"),
                            outcome, clientLabel)
                    }
                }
                if (withFiles) confirmSensitive(tr("common.delete_this_transfers_files", "Delete this transfer's files"), remove) else remove()
            }, enabled = current && !busy, modifier = button.testTag(ChunksSemantics.FULL_JOB_REMOVE_CONFIRM)) {
                Text(if (deleteFiles) tr("common.remove_and_delete_files", "Remove and delete files") else tr("full_identity_job_move.remove_from_keep_files",
                    "Remove from {clientLabel} (keep files)",
                    clientLabel))
            }
            OutlinedButton(onClick = { reviewed = null }, enabled = !busy, modifier = button) { Text(tr("full_identity_job_move.keep_job",
                "Keep job")) }
        }
        if (receipt != null && (receipt.ticket.kind == ProtocolOperationKind.FULL_REMOVE_JOB ||
                receipt.ticket.kind == ProtocolOperationKind.FULL_REMOVE_DATA)) {
            Text(receipt.description(), style = MaterialTheme.typography.bodySmall)
            if (receipt.canReconcile) OutlinedButton(onClick = { work {
                val port = createPort() as? io.github.gamesbyian.chunks.rpc.QBittorrentClient
                    ?: return@work tr("full_identity_job_move.is_not_available", "{clientLabel} is not available.", clientLabel)
                when (checkRetainedProtocolReceipt(receipts, receipt,
                        io.github.gamesbyian.chunks.rpc.ClientOperations(port)) { latest() }) {
                    ProtocolReceiptCheck.RELEASED -> { onChanged(); "" }
                    ProtocolReceiptCheck.SAVE_FAILED -> RECEIPT_SAVE_FAILURE
                    else -> tr("full_identity_job_move.could_not_confirm_this_job_no_request",
                        "Could not confirm this job. No request was retried.")
                }
            } }, enabled = current && !busy, modifier = button) { Text(tr("full_identity_job_move.check_job_without_changing_it",
                "Check job without changing it")) }
        }
        if (notice.isNotEmpty()) Text(notice, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

internal const val FULL_JOB_DELETE_FILES = "chunks.full-job.delete-files"

private class FullDestination(val target: ProtocolMoveTarget, val port: FullIdentityJobPort)

/** Constructing a client reads and starts nothing. */
internal fun ProtocolMoveTarget.fullPort(): FullIdentityJobPort? =
    runCatching { createOperations().client as? FullIdentityJobPort }.getOrNull()

/** Job-only Copy and Move of one v2 or hybrid transfer to another client that can hold its complete identity. */
@Composable
internal fun FullIdentityJobMove(
    sourceClientId: String, sourceLabel: String, sourceAliasScope: String?, identity: TorrentIdentity,
    createSource: () -> FullIdentityJobPort?, targets: List<ProtocolMoveTarget>,
    current: Boolean, onChanged: () -> Unit, ownerCurrent: () -> Boolean
) {
    if (identity.v2 == null) return
    val context = LocalContext.current.applicationContext
    val store = remember(context) { TransferMoveStore(context) }
    val receipts = remember(context) {
        ProtocolOperationReceipts.install(context)
        ProtocolOperationReceipts.owner
    }
    val stored = identity.storedIdentity()
    val latest by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    var open by remember(sourceClientId, stored) { mutableStateOf(false) }
    var busy by remember(sourceClientId, stored) { mutableStateOf(false) }
    var notice by remember(sourceClientId, stored) { mutableStateOf("") }
    val revision by TransferMoveStore.clientRevision.collectAsState()
    val records by produceState(emptyList<TransferMove.Record>(), sourceClientId, stored, revision) {
        value = withContext(Dispatchers.IO) { store.fromClient(sourceClientId, stored) }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun work(block: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { notice = block() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { notice = tr("full_identity_job_move.that_could_not_be_confirmed_nothing_will",
                "That could not be confirmed. Nothing will be retried automatically.") }
            finally { busy = false }
        }
    }
    val available = remember(targets.map { it.id to it.connectionWitness }) {
        targets.filter { it.id != sourceClientId }.mapNotNull { target ->
            target.fullPort()?.let { FullDestination(target, it) }
        }
    }
    if (available.isEmpty() && records.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (record in records) key(record.targetScopeDigest) {
            val destination = available.singleOrNull {
                TransferMoveStore.scopeDigest(it.target.id) == record.targetScopeDigest
            }
            val label = destination?.target?.label ?: tr("common.another_client", "another client")
            val reviewed = remember(record, destination?.target?.connectionWitness) { mutableStateOf<FullJob?>(null) }
            val job = reviewed.value
            Text(tr("full_identity_job_move.unfinished_move_to", "Unfinished move to {label}", label), style = MaterialTheme.typography.titleSmall)
            if (record.stage != TransferMove.Stage.TARGET_VERIFIED) {
                Text(tr("full_identity_job_move.removing_the_original_job_from_was_requested",
                    "Removing the original job from {sourceLabel} was requested, but the result is unknown. Nothing is repeated " +
                    "automatically.",
                    sourceLabel), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { work {
                    val source = createSource() ?: return@work tr("full_identity_job_move.is_not_available_2",
                        "{sourceLabel} is not available.",
                        sourceLabel)
                    checkFullJobSource(store, record, sourceClientId, source) { latest() }.also { onChanged() }
                } }, enabled = !busy && current, modifier = button) { Text(tr("common.check_original_job_without_changing_it",
                    "Check original job without changing it")) }
            } else if (destination == null) {
                Text(tr("common.connect_or_unlock_the_destination_client_to",
                    "Connect or unlock the destination client to finish this move."),
                    style = MaterialTheme.typography.bodySmall)
            } else if (job == null) {
                OutlinedButton(onClick = { work {
                    reviewed.value = createSource()?.fullJob(identity)?.takeIf { latest() }
                    if (reviewed.value == null) tr("full_identity_job_move.could_not_read_the_original_job_on",
                        "Could not read the original job on {sourceLabel}. Nothing was changed.",
                        sourceLabel)
                    else ""
                } }, enabled = !busy && current, modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE_RESUME)) {
                    Text(tr("common.review_finishing_the_move", "Review finishing the move…"))
                }
            } else {
                Text(tr("full_identity_job_move.on_now",
                    "On {sourceLabel} now: {jobName}{directory}",
                    sourceLabel, job.name, (job.directory?.let { "\n$it" } ?: "")),
                    style = MaterialTheme.typography.bodySmall)
                Text(tr("full_identity_job_move.removes_only_the_job_from_its_downloaded",
                    "Removes only the job from {sourceLabel}. Its downloaded files stay there and keep using storage. Both clients " +
                    "are checked again first.",
                    sourceLabel), style = MaterialTheme.typography.bodySmall)
                Button(onClick = {
                    reviewed.value = null
                    work {
                        val source = createSource() ?: return@work tr("full_identity_job_move.is_not_available_2",
                            "{sourceLabel} is not available.",
                            sourceLabel)
                        val outcome = finishFullJobMove(store, receipts, record, job,
                            FullIdentityJobTransfer(source, destination.port), sourceClientId, destination.target.id) {
                            latest() && destination.target.ownerCurrent()
                        }
                        onChanged()
                        ProtocolOperationText.describe(tr("common.finish_move", "Finish move"), outcome, sourceLabel)
                    }
                }, enabled = !busy && current, modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE_RESUME_CONFIRM)) {
                    Text(tr("full_identity_job_move.remove_job_from_keep_files", "Remove job from {sourceLabel} (keep files)", sourceLabel))
                }
            }
            if (record.stage == TransferMove.Stage.TARGET_VERIFIED) OutlinedButton(onClick = { work {
                if (withContext(Dispatchers.IO) { store.remove(record) }) tr("common.both_jobs_kept", "Both jobs kept.")
                else tr("common.could_not_save_this_choice_both_jobs", "Could not save this choice. Both jobs were left in place.")
            } }, enabled = !busy, modifier = button) { Text(tr("common.keep_both_jobs", "Keep both jobs")) }
        }
        if (available.isNotEmpty()) OutlinedButton(onClick = { open = !open }, enabled = current && !busy,
            modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE)) {
            Text(if (open) tr("common.hide_copy_or_move", "Hide copy or move") else tr("common.copy_or_move_job_to_another_client", "Copy or move job to another client…"))
        }
        if (open) {
            Text(tr("full_identity_job_move.copies_the_torrent_job_not_its_files",
                "Copies the torrent job, not its files. It is added stopped in the destination's default folder after its full v2 " +
                "identity is checked there. Removing the original job is a separate choice."),
                style = MaterialTheme.typography.bodySmall)
            CarryRulesChoice(current && !busy) { createSource()?.let { source ->
                (source as? io.github.gamesbyian.chunks.rpc.TorrentClient)?.let { CarryJobRules.read(context, it, sourceClientId, sourceLabel, identity) } } }
            for (destination in available) {
                val target = destination.target
                val targetKey = ProtocolOperationReceiptOwner.Key(target.id, stored)
                val receipt = receipts.receipt(targetKey)
                OutlinedButton(onClick = { work {
                    val source = createSource() ?: return@work tr("full_identity_job_move.is_not_available_2",
                        "{sourceLabel} is not available.",
                        sourceLabel)
                    val owner = { latest() && target.ownerCurrent() }
                    val ticket = receipts.begin(targetKey, RemoteCredentialLock.capture().toString(),
                        ProtocolOperationKind.FULL_COPY_TARGET) ?: return@work tr("full_identity_job_move.check_the_earlier_request_first",
                            "Check the earlier request first.")
                    try {
                        val media = io.github.gamesbyian.chunks.media.ChunksMedia.get(context).controller
                        val attempt = performFullJobCopy(store, receipts, ticket,
                            FullIdentityJobTransfer(source, destination.port), identity, sourceClientId, target.id,
                            { media.prepareJobCopy(identity, sourceClientId, target.id) },
                            fullJobHistory(context, sourceAliasScope, target.aliasScope, stored), ownerCurrent = owner)
                        // Presentation only; it never changes what the Copy reports.
                        val namesKept = attempt.result !is FullIdentityJobTransfer.CopyResult.Copied ||
                            carryFullJobNames(context, stored, sourceClientId, sourceAliasScope, target, owner)
                        val rules = if (attempt.result is FullIdentityJobTransfer.CopyResult.Copied && CarryJobRules.chosen(context) &&
                            source is io.github.gamesbyian.chunks.rpc.TorrentClient)
                            CarryJobRules.carry(context, source, sourceClientId, sourceLabel, target, identity, owner) else emptyList()
                        onChanged()
                        when (val result = attempt.result) {
                            is FullIdentityJobTransfer.CopyResult.Copied ->
                                tr("full_identity_job_move.job_copied_to_confirmed_stopped_the_move",
                                    "Job copied to {targetLabel} (confirmed, stopped).{record, select, yes { The move could not be " +
                                    "saved; both jobs are kept.} other {}}{namesKept, select, yes {} other { Its names in Chunks may " +
                                    "not have been kept.}}{rules}",
                                    target.label, attempt.record == null, namesKept, rules.joinToString("") { " ${it.text}." })
                            is FullIdentityJobTransfer.CopyResult.Refused -> result.reason
                            is FullIdentityJobTransfer.CopyResult.NotCopied ->
                                ProtocolOperationText.describe(tr("common.copy_to", "Copy to {targetLabel}", target.label), result.outcome, target.label)
                        }
                    } finally { receipts.cancel(ticket) }
                } }, enabled = current && !busy && receipt?.blocksWrites != true,
                    modifier = button.testTag(ChunksSemantics.PROTOCOL_MOVE + "." + target.id)) {
                    Text(tr("common.copy_job_to", "Copy job to {targetLabel}", target.label))
                }
                FullJobRoutingHistory(context, sourceAliasScope, target, identity, createSource, current && !busy) {
                    latest() && target.ownerCurrent()
                }
                if (receipt != null) {
                    Text(receipt.description(), style = MaterialTheme.typography.bodySmall)
                    if (receipt.canReconcile) OutlinedButton(onClick = { work {
                        when (checkRetainedProtocolReceipt(receipts, receipt, target.createOperations()) {
                            latest() && target.ownerCurrent()
                        }) {
                            ProtocolReceiptCheck.RELEASED -> { onChanged(); "" }
                            ProtocolReceiptCheck.SAVE_FAILED -> RECEIPT_SAVE_FAILURE
                            else -> tr("full_identity_job_move.could_not_confirm_this_job_no_request",
                                "Could not confirm this job. No request was retried.")
                        }
                    } }, enabled = current && !busy, modifier = button) { Text(tr("common.check_job_on",
                        "Check job on {targetLabel}",
                        target.label)) }
                }
            }
        }
        if (notice.isNotEmpty()) Text(notice, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
