package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.FullJob
import io.github.gamesbyian.chunks.rpc.LocalJobRegistration
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** The screen's entry: the shared receipts and the Move journal of this install. */
internal suspend fun removeSelectedJobs(
    context: android.content.Context, reviewed: List<UnifiedTransferObservation>,
    targets: Map<EnvironmentId, TypedRemoveTarget>, current: () -> Boolean
): List<String> {
    ProtocolOperationReceipts.install(context)
    val moves = TransferMoveStore(context)
    return removeSelectedJobs(reviewed, targets, ProtocolOperationReceipts.owner,
        { clientId, hash -> moves.forgetAbsentSource(clientId, hash) }, current)
}

/** One saved client that jobs can be removed from. */
internal class TypedRemoveTarget(
    val label: String,
    /** Null when this client can no longer address that listed job. */
    val createOperations: suspend (hash: String) -> ClientOperations?,
    /** Held once for the whole batch by a client whose screen shares one change at a time. */
    val begin: () -> Boolean = { true },
    val settled: () -> Unit = {},
    val ownerCurrent: () -> Boolean
)

/** This device's running engine as a removal target. */
internal fun localRemoveTarget(context: android.content.Context): Map<EnvironmentId, TypedRemoveTarget> {
    val engine = LocalEngineHolder.current() ?: return emptyMap()
    val client = LocalTorrentClient.forApp(context)
    return mapOf(EnvironmentSnapshots.LOCAL to TypedRemoveTarget(tr("common.this_device", "this device"), { ClientOperations(client) }) {
        LocalEngineHolder.current() === engine })
}

/** The signed-in rTorrent server, under the same one-change-at-a-time lease as its own list. */
internal fun rtorrentRemoveTarget(
    source: () -> CombinedServerSource?, serverId: EnvironmentId?, label: String
): Map<EnvironmentId, TypedRemoveTarget> {
    val reviewed = source() ?: return emptyMap()
    val remote = verifiedCombinedLifecycleOwner(reviewed, serverId) ?: return emptyMap()
    val lifecycle = reviewed.lifecycle ?: return emptyMap()
    return mapOf(requireNotNull(serverId) to TypedRemoveTarget(label, { ClientOperations(RTorrentClientAdapter(remote)) },
        lifecycle.begin, lifecycle.settled) { verifiedCombinedLifecycleOwner(source(), serverId) === remote })
}

internal data class TypedRemoveLine(val text: String, val stop: Boolean,
                                    val phase: RemovalPhase = RemovalPhase.NOT_REMOVED)

/**
 * Removes the reviewed jobs from their saved clients, one at a time, keeping every
 * downloaded file. It is the same job-only removal as Details, with its own durable
 * receipt. The first unconfirmed result ends the batch and nothing is retried.
 */
internal suspend fun removeSelectedJobs(
    reviewed: List<UnifiedTransferObservation>, targets: Map<EnvironmentId, TypedRemoveTarget>,
    receipts: ProtocolOperationReceiptOwner, forgetMoves: (clientId: String, hash: String) -> Unit,
    current: () -> Boolean
): List<String> {
    val results = mutableListOf<String>()
    val held = mutableMapOf<TypedRemoveTarget, Boolean>()
    try {
        for ((index, row) in reviewed.withIndex()) {
            val target = targets[row.key.environment]
            val line = when {
                target == null -> TypedRemoveLine(tr("combined_typed_remove.not_removed_remove_it_in_details",
                    "Not removed. Remove it in Details."), false)
                !held.getOrPut(target) { current() && target.ownerCurrent() && target.begin() } ->
                    TypedRemoveLine(tr("combined_typed_remove.not_removed_is_busy_or_refreshing",
                        "Not removed. {targetLabel} is busy or refreshing.",
                        target.label), false)
                else -> removeOneJob(row, target, receipts, forgetMoves) { current() && target.ownerCurrent() }
                    .also { if (it.phase.jobGone) RemovedTransfers.confirm(row) }
            }
            results += row.displayName + ": " + line.text
            if (line.stop) {
                val left = reviewed.size - index - 1
                if (left > 0) results += tr("combined_typed_remove.more_was_not_attempted",
                    "{left} more {left, plural, one {was} other {were}} not attempted.",
                    left)
                break
            }
        }
    } finally { held.forEach { (target, leased) -> if (leased) target.settled() } }
    return results
}

/** Removes one exact job, keeping its files unless [deleteFiles] was the person's own choice for it. */
internal suspend fun removeOneJob(
    row: UnifiedTransferObservation, target: TypedRemoveTarget, receipts: ProtocolOperationReceiptOwner,
    forgetMoves: (String, String) -> Unit, deleteFiles: Boolean = false, owner: () -> Boolean
): TypedRemoveLine = withContext(Dispatchers.IO) {
    if (!owner()) return@withContext TypedRemoveLine(tr("combined_typed_remove.not_removed_the_connection_changed",
        "Not removed. The connection changed."), true)
    val clientId = row.key.environment.value
    // The device list must have been read again since its previous change.
    if (!LocalMutationFence.awaitInventory(clientId))
        return@withContext TypedRemoveLine(tr("combined_typed_remove.not_removed_waiting_for_a_fresh_list",
            "Not removed. Waiting for a fresh list of this device."), true)
    try {
        val read = readClient { target.createOperations(row.key.infoHash) }
        val operations = read.value ?: return@withContext if (read.failed)
            TypedRemoveLine(tr("combined_typed_remove.not_removed_could_not_be_read_so",
                "Not removed. {targetLabel} could not be read, so nothing was sent.",
                target.label), true)
            else TypedRemoveLine(tr("combined_typed_remove.not_removed_it_changed_since_it_was",
                "Not removed. It changed since it was listed."), false)
        val outcome = if (row.key.identity.v2 != null) {
            val port = operations.client as? FullIdentityJobPort
                ?: return@withContext TypedRemoveLine(tr("combined_typed_remove.not_removed_remove_it_in_details",
                    "Not removed. Remove it in Details."), false)
            val job = port.fullJob(row.key.identity)
            if (job == null || job.name != row.originalName || !sameLocalRegistration(row, job))
                return@withContext TypedRemoveLine(tr("combined_typed_remove.not_removed_it_changed_since_it_was",
                    "Not removed. It changed since it was listed."), false)
            if (deleteFiles && !(port.deletesFullJobFiles && job.directory != null)) return@withContext TypedRemoveLine(
                tr("combined_typed_remove.not_removed_this_client_cant_delete_this",
                    "Not removed. This client can't delete this transfer's files from here."), false)
            performFullJobRemove(receipts, clientId, port, job, deleteFiles, owner)
        } else {
            val hash = row.key.infoHash
            if (operations.client is BiglyBtLifecycleClient &&
                ClientCapability.REMOVE !in operations.session().capabilities) return@withContext TypedRemoveLine(
                tr("combined_typed_remove.not_removed_stop_this_biglybt_job_first", "Not removed. Stop this BiglyBT job first."), false)
            val folder = row.reportedSaveFolder.takeIf { deleteFiles }
            if (deleteFiles && folder == null) return@withContext TypedRemoveLine(
                tr("combined_typed_remove.not_removed_this_client_doesnt_report_where",
                    "Not removed. This client doesn't report where the files are."), false)
            removeV1Job(operations, receipts, ProtocolOperationReceiptOwner.Key(clientId, hash), row, folder, owner)
        }
        val gone = outcome is ClientOperationOutcome.Verified ||
            outcome is ClientOperationOutcome.Pending && outcome.registrationAbsent
        if (gone) forgetMoves(clientId, row.key.storedIdentity())
        TypedRemoveLine(
            if (gone && !deleteFiles) tr("combined_typed_remove.removed_from_files_kept",
                "Removed from {targetLabel}; files kept.",
                target.label)
            else if (outcome is ClientOperationOutcome.Verified) tr("combined_typed_remove.removed_from_with_its_files",
                "Removed from {targetLabel} with its files.",
                target.label)
            else if (gone) tr("combined_typed_remove.removed_from_file_deletion_was_requested_but",
                "Removed from {targetLabel}. File deletion was requested but isn't confirmed.",
                target.label)
            else if (outcome is ClientOperationOutcome.Refused && row.key.identity.v2 == null)
                tr("combined_typed_remove.not_removed", "Not removed. {reason}.", outcome.reason)
            else ProtocolOperationText.describe(tr("common.remove", "Remove"), outcome, target.label),
            !gone && outcome !is ClientOperationOutcome.Refused,
            when {
                gone && !deleteFiles -> RemovalPhase.REMOVED
                outcome is ClientOperationOutcome.Verified -> RemovalPhase.REMOVED_WITH_FILES
                gone -> RemovalPhase.REMOVED_FILES_UNCONFIRMED
                outcome is ClientOperationOutcome.Refused -> RemovalPhase.NOT_REMOVED
                else -> RemovalPhase.UNCONFIRMED
            })
    } catch (_: TimeoutCancellationException) { notConfirmed() }
      catch (cancel: CancellationException) { throw cancel }
      catch (_: Exception) { notConfirmed() }
}

private fun notConfirmed() =
    TypedRemoveLine(tr("combined_typed_remove.not_confirmed_check_this_transfer_in_details",
        "Not confirmed. Check this transfer in Details."), true, RemovalPhase.UNCONFIRMED)

/** A listed device job is this exact native registration, not a later Add of the same torrent. */
private fun sameLocalRegistration(row: UnifiedTransferObservation, job: FullJob): Boolean =
    row.localRegistration == null || (job.registration as? LocalJobRegistration)?.token == row.localRegistration

private suspend fun removeV1Job(
    operations: ClientOperations, receipts: ProtocolOperationReceiptOwner,
    key: ProtocolOperationReceiptOwner.Key,
    row: UnifiedTransferObservation,
    /** The listed folder whose files go too, or null to keep them. */
    folder: String?, owner: () -> Boolean
): ClientOperationOutcome {
    val ticket = if (receipts.blocksWrite(key)) null
        else receipts.begin(key, RemoteCredentialLock.capture().toString(),
            if (folder != null) ProtocolOperationKind.REMOVE_DATA else ProtocolOperationKind.REMOVE)
    if (ticket == null) return ClientOperationOutcome.Refused(key.hash, tr("common.an_earlier_request_needs_checking_first",
        "An earlier request needs checking first"))
    return try {
        val outcome = withContext(receipts.writeContext(ticket, owner)) {
            operations.removeListedJob(key.hash, row.originalName, row.localRegistration, folder)
        }
        receipts.complete(ticket, outcome)
        outcome
    } finally { receipts.cancel(ticket) }
}

/** The saved clients among [profiles] that jobs can be removed from, each bound to its own account. */
internal fun typedRemoveTargets(
    profiles: List<CombinedReadOnlyProtocolProfile>, labels: Map<EnvironmentId, String>,
    ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    registration: (CombinedReadOnlyProtocolProfile) -> CombinedReadOnlyProtocolListing? = { null }
): Map<EnvironmentId, TypedRemoveTarget> = buildMap {
    for ((environment, profile) in profiles.uniqueRowsBy { it.environment }) {
        if (profile == null) continue
        val create = profile.lifecycleOperations(registration(profile)) ?: continue
        val label = labels[environment]?.withoutRemotePrefix() ?: profile.label
        put(environment, TypedRemoveTarget(label, create) { ownerCurrent(profile) })
    }
}

/** A separate consent for removing the selected jobs; nothing is sent until it is confirmed. */
@Composable
internal fun CombinedBatchRemove(
    selected: Set<UnifiedTransferKey>, rows: () -> List<UnifiedTransferObservation>, running: Boolean,
    onRemove: (List<UnifiedTransferObservation>) -> Unit
) {
    var reviewed by remember(selected,
        io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision) {
        mutableStateOf<List<UnifiedTransferObservation>?>(null) }
    val confirmSensitive = rememberSensitiveActionGate()
    val button = Modifier.heightIn(min = 48.dp)
    val shown = reviewed
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (shown == null) OutlinedButton(onClick = { reviewed = rows().filter { it.key in selected } }, enabled = !running, modifier = button) {
            Text(tr("combined_typed_remove.remove_jobs", "Remove jobs…"))
        } else {
            Text(combinedRemovePreview(shown.map { it.displayName }), style = MaterialTheme.typography.bodyMedium)
            ResponsiveActionGroup { actionModifier ->
                Button(onClick = {
                    val run = { reviewed = null; onRemove(shown) }
                    if (shown.size > 1) confirmSensitive(tr("combined_typed_remove.remove_transfers",
                        "Remove {shownCount} transfers",
                        shown.size), run) else run()
                }, enabled = !running,
                    modifier = actionModifier) { Text(tr("combined_typed_remove.remove_selected_keep_files", "Remove selected (keep files)")) }
                OutlinedButton(onClick = { reviewed = null }, modifier = actionModifier) { Text(tr("combined_typed_remove.keep_jobs",
                    "Keep jobs")) }
            }
        }
    }
}

internal fun combinedRemovePreview(names: List<String>): String =
    tr("combined_typed_remove.remove_these_jobs_from_their_clients_one",
        "Remove these {namesCount} jobs from their clients, one at a time. Downloaded files are kept and keep using storage. Stop a " +
        "running aria2 or BiglyBT job first. The first uncertain result stops the batch.\n{names}{detail}",
        names.size, names.take(20).joinToString("\n") { "• $it" }, (if (names.size > 20) tr("combined_typed_remove.and_more", "\nand {namesCount} more", names.size - 20) else ""))
