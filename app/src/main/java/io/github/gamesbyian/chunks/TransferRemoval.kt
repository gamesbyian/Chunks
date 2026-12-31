package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateMapOf
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataPreview
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReadback
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalVerifiedDeletion
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteDeleteDataOutcome
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/** What is known about one removal. The job and its downloaded files are separate facts. */
internal enum class RemovalPhase(val jobGone: Boolean = false) {
    RUNNING,
    /** The job is gone and its files were kept. */
    REMOVED(true),
    /** The job is gone and every one of its files was found absent. */
    REMOVED_WITH_FILES(true),
    /** The job is gone. Deleting its files was asked for, but nothing proved it. */
    REMOVED_FILES_UNCONFIRMED(true),
    /** Nothing was sent, or the client refused it. */
    NOT_REMOVED,
    /** The request may have been carried out. It is never repeated automatically. */
    UNCONFIRMED
}

internal data class RemovalResult(val phase: RemovalPhase, val text: String)

internal data class RemovalRun(
    val key: UnifiedTransferKey, val name: String, val deleteFiles: Boolean, val phase: RemovalPhase, val text: String
)

/**
 * One transfer's own client as a removal target. [client] is the same account-bound target that a batch
 * removal uses; [local] and [rtorrent] add the only two file deletions that a client port cannot express.
 */
internal class RemovalTarget(
    val client: TypedRemoveTarget,
    val local: (() -> LocalDetailsPort?)? = null,
    val rtorrent: RTorrentRemote? = null,
    /** The exact listed server row, for the name and folder that a file deletion is bound to. */
    val serverRow: () -> RemoteTransfer? = { null },
    /** Reads the owning list again. It must replace a read that is already under way. */
    val refresh: () -> Unit = {}
)

/**
 * Transfers whose removal was confirmed, hidden until their client's own list agrees. A list that was
 * read before the removal cannot bring one back, and one that is still listed well after it reappears.
 */
internal object RemovedTransfers {
    /** Longer than any single list read, so a response that began before the removal is covered. */
    const val SETTLE_MS = 45_000L

    private data class Mark(val at: Long, val registration: String?)
    private val marks = mutableStateMapOf<UnifiedTransferKey, Mark>()

    fun confirm(row: UnifiedTransferObservation, now: Long = System.currentTimeMillis()) {
        marks[row.key] = Mark(now, row.localRegistration)
    }

    private fun Mark.hides(row: UnifiedTransferObservation, observedAt: Long?): Boolean {
        // A later Add of the same torrent on this device is a different registration.
        if (registration != null && row.localRegistration != null && registration != row.localRegistration) return false
        return observedAt == null || observedAt <= at + SETTLE_MS
    }

    fun visible(sources: List<EnvironmentTransferSnapshot>): List<EnvironmentTransferSnapshot> =
        if (marks.isEmpty()) sources else sources.map { source ->
            val kept = source.transfers.filterNot { marks[it.key]?.hides(it, source.observedAtEpochMillis) == true }
            if (kept.size == source.transfers.size) source else source.copy(transfers = kept)
        }

    /** Forgets a mark once a complete newer list no longer has that transfer, so a new Add shows at once. */
    fun settle(sources: List<EnvironmentTransferSnapshot>) {
        if (marks.isEmpty()) return
        for (source in sources) {
            val observed = source.observedAtEpochMillis ?: continue
            if (!source.canClaimCompleteLiveInventory) continue
            val listed = source.transfers.associateBy { it.key }
            marks.entries.filter { (key, mark) ->
                key.environment == source.environment && observed > mark.at &&
                    listed[key].let { it == null || !mark.hides(it, observed) }
            }.map { it.key }.forEach(marks::remove)
        }
    }

    fun clear() = marks.clear()
}

/**
 * Every removal started from a transfer row or from Details. It outlives both, because a confirmed
 * removal takes its own row and Details away. One attempt for each explicit choice, never a retry.
 */
internal object TransferRemovals {
    /** How long a plain success stays readable before it is dropped. */
    const val SUCCESS_MS = 6_000L

    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val current = mutableStateMapOf<UnifiedTransferKey, RemovalRun>()

    val runs: Collection<RemovalRun> get() = current.values
    fun run(key: UnifiedTransferKey): RemovalRun? = current[key]
    fun dismiss(key: UnifiedTransferKey) { if (current[key]?.phase != RemovalPhase.RUNNING) current.remove(key) }
    fun clear() = current.clear()

    fun start(context: android.content.Context, row: UnifiedTransferObservation, target: RemovalTarget, deleteFiles: Boolean): Boolean {
        val app = context.applicationContext
        ProtocolOperationReceipts.install(app)
        return start(row, target, deleteFiles, ProtocolOperationReceipts.owner) { clientId, hash ->
            TransferMoveStore(app).forgetAbsentSource(clientId, hash)
        }
    }

    /** False when this transfer already has a removal under way. */
    fun start(row: UnifiedTransferObservation, target: RemovalTarget, deleteFiles: Boolean,
              receipts: ProtocolOperationReceiptOwner, forgetMoves: (clientId: String, hash: String) -> Unit): Boolean {
        if (current[row.key]?.phase == RemovalPhase.RUNNING) return false
        current[row.key] = RemovalRun(row.key, row.displayName, deleteFiles, RemovalPhase.RUNNING, tr("common.removing", "Removing…"))
        scope.launch {
            val result = try { removeTransfer(row, target, deleteFiles, receipts, forgetMoves) }
                catch (cancel: CancellationException) {
                    // Leaving the screen retires the connection's write permission, which also arrives as a
                    // cancellation. Only this work's own end may leave the result unsaid.
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    unconfirmed()
                } catch (_: Exception) { unconfirmed() }
            if (result.phase.jobGone) RemovedTransfers.confirm(row)
            val settled = RemovalRun(row.key, row.displayName, deleteFiles, result.phase, result.text)
            current[row.key] = settled
            target.refresh()
            if (result.phase == RemovalPhase.REMOVED || result.phase == RemovalPhase.REMOVED_WITH_FILES) {
                delay(SUCCESS_MS)
                if (current[row.key] === settled) current.remove(row.key)
            }
        }
        return true
    }
}

private fun unconfirmed() = RemovalResult(RemovalPhase.UNCONFIRMED,
    tr("transfer_removal.not_confirmed_it_may_already_be_removed", "Not confirmed. It may already be removed. Refresh before trying again."))
private fun notRemoved(reason: String) = RemovalResult(RemovalPhase.NOT_REMOVED, tr("transfer_removal.not_removed",
    "Not removed. {reason}",
    reason))
private val CHANGED: String get() = tr("transfer_removal.it_changed_since_it_was_listed_refresh",
    "It changed since it was listed. Refresh and try again.")

/** Asks the transfer's own client once, through the owner it already has. */
internal suspend fun removeTransfer(
    row: UnifiedTransferObservation, target: RemovalTarget, deleteFiles: Boolean,
    receipts: ProtocolOperationReceiptOwner, forgetMoves: (clientId: String, hash: String) -> Unit
): RemovalResult {
    val client = target.client
    target.local?.let { port ->
        val result = removeFromDevice(row, port, deleteFiles) { client.ownerCurrent() }
        if (result.phase.jobGone) try {
            withContext(Dispatchers.IO) { forgetMoves(row.key.environment.value, row.key.storedIdentity()) }
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) { /* The transfer is gone either way; an old move record is only a leftover. */ }
        return result
    }
    // A list that is refreshing holds the shared lease for a moment. Wait for it instead of refusing the tap.
    if (!client.lease()) return notRemoved(tr("transfer_removal.is_busy_or_disconnected_try_again",
        "{clientLabel} is busy or disconnected. Try again.",
        client.label))
    try {
        if (deleteFiles && target.rtorrent != null) {
            val result = removeThroughRuTorrent(row, target.rtorrent, target.serverRow(), receipts, client)
            if (result.phase.jobGone) withContext(Dispatchers.IO) {
                forgetMoves(row.key.environment.value, row.key.storedIdentity())
            }
            return result
        }
        val line = removeOneJob(row, client, receipts, forgetMoves, deleteFiles) { client.ownerCurrent() }
        return RemovalResult(line.phase, line.text)
    } finally { client.settled() }
}

private suspend fun TypedRemoveTarget.lease(): Boolean = withTimeoutOrNull(20_000L) {
    while (!begin()) {
        if (!ownerCurrent()) return@withTimeoutOrNull false
        delay(200)
    }
    true
} == true

/** Whether this transfer's files can be deleted with it. Null means yes; otherwise a short reason. Changes nothing. */
internal suspend fun fileDeletionProblem(row: UnifiedTransferObservation, target: RemovalTarget): String? = try {
    withTimeout(20_000L) {
        val rtorrent = target.rtorrent
        when {
            target.local != null -> withContext(Dispatchers.IO) { deviceDeletionProblem(row, target.local) }
            rtorrent != null -> {
                // Up to five requests, one after another. A positive answer for this exact account is good for its own short
                // life here, because this only decides whether to offer the choice: the removal asks the client again.
                val capability = rtorrent.discoverDeleteDataCapability().takeIf { it.actionable }
                    ?: rtorrent.discoverDeleteDataCapability(force = true)
                if (capability.isFresh(rtorrent.addAccountScope()) && capability.actionable) null
                else tr("transfer_removal.this_client_cant_delete_files_from_here", "This client can't delete files from here.")
            }
            else -> withContext(Dispatchers.IO) { clientDeletionProblem(row, target.client) }
        }
    }
} catch (_: TimeoutCancellationException) { tr("transfer_removal.could_not_check_whether_its_files_can",
    "Could not check whether its files can be deleted.") }
  catch (cancel: CancellationException) { throw cancel }
  catch (_: Exception) { tr("transfer_removal.could_not_check_whether_its_files_can", "Could not check whether its files can be deleted.") }

private suspend fun clientDeletionProblem(row: UnifiedTransferObservation, target: TypedRemoveTarget): String? {
    val operations = target.createOperations(row.key.infoHash) ?: return CHANGED
    if (row.key.identity.v2 != null) {
        val port = operations.client as? FullIdentityJobPort
        return if (port?.deletesFullJobFiles == true && port.fullJob(row.key.identity)?.directory != null) null
            else tr("transfer_removal.this_client_cant_delete_this_transfers_files",
                "This client can't delete this transfer's files from here.")
    }
    if (ClientCapability.REMOVE_WITH_DATA !in operations.session().capabilities) return tr("transfer_removal.this_client_cant_delete_files_from_here",
        "This client can't delete files from here.")
    return if (row.reportedSaveFolder == null) tr("transfer_removal.this_client_doesnt_report_where_the_files",
        "This client doesn't report where the files are.") else null
}

private suspend fun removeThroughRuTorrent(
    row: UnifiedTransferObservation, remote: RTorrentRemote, listed: RemoteTransfer?,
    receipts: ProtocolOperationReceiptOwner, target: TypedRemoveTarget
): RemovalResult {
    if (listed == null || listed.name != row.originalName) return notRemoved(CHANGED)
    val key = ProtocolOperationReceiptOwner.Key(row.key.environment.value, row.key.infoHash.lowercase(Locale.ROOT))
    val ticket = receipts.begin(key, RemoteCredentialLock.capture().toString(), ProtocolOperationKind.REMOVE_DATA)
        ?: return notRemoved(tr("transfer_removal.an_earlier_request_needs_checking_first", "An earlier request needs checking first."))
    return try {
        if (!target.ownerCurrent() || !receipts.possibleWrite(ticket)) return notRemoved(tr("transfer_removal.the_connection_changed",
            "The connection changed."))
        val outcome = try {
            withTimeout(45_000L) {
                withContext(RemoteWriteOwnerFence(target.ownerCurrent)) {
                    remote.removeWithDataViaRuTorrent(listed.hash, listed.name, listed.directory)
                }
            }
        } catch (_: TimeoutCancellationException) { RemoteDeleteDataOutcome.Uncertain(listed.hash) }
        val (receipt, result) = ruTorrentRemoval(key.hash, outcome)
        receipts.complete(ticket, receipt)
        result
    } finally { receipts.cancel(ticket) }
}

/** ruTorrent only queues its cleanup, so the files are never reported as deleted. */
internal fun ruTorrentRemoval(hash: String, outcome: RemoteDeleteDataOutcome): Pair<ClientOperationOutcome, RemovalResult> =
    when (outcome) {
        is RemoteDeleteDataOutcome.QueuedForCleanup ->
            ClientOperationOutcome.Pending(hash, null, tr("transfer_removal.file_cleanup_was_queued", "File cleanup was queued"), registrationAbsent = outcome.sessionRemoved) to
                if (outcome.sessionRemoved) RemovalResult(RemovalPhase.REMOVED_FILES_UNCONFIRMED,
                    tr("transfer_removal.removed_file_deletion_was_requested_but_isnt",
                        "Removed. File deletion was requested but isn't confirmed."))
                else RemovalResult(RemovalPhase.UNCONFIRMED,
                    tr("transfer_removal.requested_but_it_is_still_listed_refresh",
                        "Requested, but it is still listed. Refresh before trying again."))
        is RemoteDeleteDataOutcome.Partial ->
            ClientOperationOutcome.Pending(hash, null, tr("transfer_removal.file_cleanup_was_not_acknowledged",
                "File cleanup was not acknowledged"), registrationAbsent = true) to
                RemovalResult(RemovalPhase.REMOVED_FILES_UNCONFIRMED, tr("transfer_removal.removed_but_its_files_may_still_be",
                    "Removed, but its files may still be there."))
        RemoteDeleteDataOutcome.Unsupported -> tr("transfer_removal.this_client_cant_delete_files_from_here",
            "This client can't delete files from here.").let {
            ClientOperationOutcome.Refused(hash, it) to notRemoved(it) }
        is RemoteDeleteDataOutcome.Refused ->
            ClientOperationOutcome.Refused(hash, outcome.reason.explanation) to notRemoved(outcome.reason.explanation)
        is RemoteDeleteDataOutcome.Uncertain ->
            ClientOperationOutcome.Uncertain(hash, tr("common.the_reply_was_lost", "The reply was lost")) to unconfirmed()
    }

/** This device's engine, under the same lock and exact-registration calls as its other Details changes. */
private suspend fun removeFromDevice(
    row: UnifiedTransferObservation, engine: () -> LocalDetailsPort?, deleteFiles: Boolean, owner: () -> Boolean
): RemovalResult {
    if (!LocalMutationFence.awaitInventory(row.key.environment.value)) return notRemoved(tr("transfer_removal.this_device_is_still_finishing_another_change",
        "This device is still finishing another change."))
    val done = CompletableDeferred<RemovalResult>()
    val started = LocalDetailsRuns.run(row.key.infoHash, row.key.storedIdentity()) {
        try {
            val port = engine()
            done.complete(when {
                port == null -> notRemoved(tr("transfer_removal.this_devices_transfers_are_not_running",
                    "This device's transfers are not running."))
                !owner() -> notRemoved(tr("transfer_removal.the_connection_changed", "The connection changed."))
                else -> removeOnDevice(row, port, deleteFiles)
            })
        } finally { done.complete(unconfirmed()) }
        null
    }
    return if (started) done.await() else notRemoved(tr("transfer_removal.this_device_is_still_finishing_another_change",
        "This device is still finishing another change."))
}

private suspend fun removeOnDevice(row: UnifiedTransferObservation, port: LocalDetailsPort, deleteFiles: Boolean): RemovalResult {
    val hash = row.key.infoHash
    val full = row.key.identity.v2 != null
    val shown = try { port.reviewedStatus(hash, row) } catch (_: Exception) { null } ?: return notRemoved(CHANGED)
    fun stillListed(): Boolean? = runCatching {
        if (full) port.exactV2Status(row.key.identity) != null else port.status(shown.infoHash) != null
    }.getOrNull()
    if (!deleteFiles) {
        val acknowledged = runCatching {
            if (full) port.removeVerifiedKeepingData(shown)
            else port.removeKeepingDataIfMatching(shown.infoHash, shown.name, shown.savePath, shown.nativeReviewToken)
        }.getOrNull()
        val problem = localRemoveReadbackFeedback(acknowledged, stillListed())
        return if (problem == null) RemovalResult(RemovalPhase.REMOVED, tr("transfer_removal.removed_its_files_were_kept",
            "Removed. Its files were kept."))
            else RemovalResult(RemovalPhase.UNCONFIRMED, problem)
    }
    val receipt = if (comparedByteForByte(row, shown, port)) {
        val approval = runCatching { port.reviewVerifiedDeletion(shown) }.getOrNull()
            ?: return notRemoved(tr("transfer_removal.its_files_could_not_be_verified_so",
                "Its files could not be verified, so nothing was deleted."))
        runCatching { port.removeVerifiedPayload(shown, approval) }
    } else {
        deviceDeletionProblem(shown, port)?.let { return notRemoved(it) }
        runCatching {
            if (full) port.removeFullIdentityWithData(shown)
            else port.removeWithDataIfMatching(shown.infoHash, shown.name, shown.savePath, shown.nativeReviewToken)
        }
    }.getOrElse { LocalDeleteDataReceipt(LocalDeleteDataDispatch.UNCERTAIN) }
    return deviceDeletionResult(receipt, receipt.awaitReadback(), stillListed())
}

internal fun deviceDeletionResult(
    receipt: LocalDeleteDataReceipt, readback: LocalDeleteDataReadback, stillListed: Boolean?
): RemovalResult = when {
    receipt.dispatch == LocalDeleteDataDispatch.REFUSED ->
        notRemoved(receipt.reason?.trimEnd('.')?.plus(".") ?: tr("transfer_removal.it_needs_a_fresh_look_first_refresh",
            "It needs a fresh look first. Refresh and try again."))
    receipt.dispatch == LocalDeleteDataDispatch.NOT_FOUND -> notRemoved(tr("transfer_removal.it_is_no_longer_on_this_device",
        "It is no longer on this device."))
    stillListed != false -> RemovalResult(RemovalPhase.UNCONFIRMED,
        if (readback == LocalDeleteDataReadback.ABSENT) tr("transfer_removal.its_files_are_gone_but_it_is",
            "Its files are gone, but it is still listed. Refresh before trying again.")
        else localDeleteDataFeedback(receipt, readback))
    readback == LocalDeleteDataReadback.ABSENT ->
        RemovalResult(RemovalPhase.REMOVED_WITH_FILES, tr("transfer_removal.removed_its_files_were_deleted",
            "Removed. Its files were deleted."))
    readback == LocalDeleteDataReadback.UNAVAILABLE -> RemovalResult(RemovalPhase.REMOVED_FILES_UNCONFIRMED,
        tr("transfer_removal.removed_file_deletion_was_requested_but_isnt", "Removed. File deletion was requested but isn't confirmed."))
    else -> RemovalResult(RemovalPhase.REMOVED_FILES_UNCONFIRMED, tr("transfer_removal.removed_but_some_of_its_files_are",
        "Removed, but some of its files are still there."))
}

/** A small, stopped, complete v2 transfer is compared with its own hashes before its files go. */
private fun comparedByteForByte(row: UnifiedTransferObservation, shown: LocalTransferStatus, port: LocalDetailsPort): Boolean =
    row.key.identity.v2 != null && row.key.identity.v1 == null && shown.stopped && shown.progressPpm == 1_000_000 &&
        shown.wantedBytes in 1..LocalVerifiedDeletion.MAX_BYTES &&
        (runCatching { port.previewDeleteWithData(shown) }.getOrNull() as? LocalDeleteDataPreview.Reviewed)
            ?.fileCount?.let { it <= LocalVerifiedDeletion.MAX_FILES } != false

private fun deviceDeletionProblem(row: UnifiedTransferObservation, engine: () -> LocalDetailsPort?): String? {
    val port = engine() ?: return tr("transfer_removal.this_devices_transfers_are_not_running", "This device's transfers are not running.")
    val shown = port.reviewedStatus(row.key.infoHash, row) ?: return CHANGED
    return if (comparedByteForByte(row, shown, port)) null else deviceDeletionProblem(shown, port)
}

private fun deviceDeletionProblem(shown: LocalTransferStatus, port: LocalDetailsPort): String? {
    if (!shown.metadataKnown) return tr("transfer_removal.its_file_list_isnt_known_yet", "Its file list isn't known yet.")
    val preview = runCatching { port.previewDeleteWithData(shown) }.getOrNull()
    return if (preview is LocalDeleteDataPreview.Reviewed) null
        else (preview as? LocalDeleteDataPreview.Blocked)?.reason?.trimEnd('.')?.plus(".") ?: tr("transfer_removal.its_files_could_not_be_checked",
            "Its files could not be checked.")
}
