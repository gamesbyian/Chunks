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
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.FullJob
import io.github.gamesbyian.chunks.rpc.LocalJobRegistration
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext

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
    return mapOf(EnvironmentSnapshots.LOCAL to TypedRemoveTarget("this device", { ClientOperations(client) }) {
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
                target == null -> TypedRemoveLine("Not removed. Remove it in Details.", false)
                !held.getOrPut(target) { current() && target.ownerCurrent() && target.begin() } ->
                    TypedRemoveLine("Not removed. ${target.label} is busy or refreshing.", false)
                else -> removeOneJob(row, target, receipts, forgetMoves) { current() && target.ownerCurrent() }
                    .also { if (it.phase.jobGone) RemovedTransfers.confirm(row) }
            }
            results += row.displayName + ": " + line.text
            if (line.stop) {
                val left = reviewed.size - index - 1
                if (left > 0) results += "$left more ${if (left == 1) "was" else "were"} not attempted."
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
    if (!owner()) return@withContext TypedRemoveLine("Not removed. The connection changed.", true)
    val clientId = row.key.environment.value
    // The device list must have been read again since its previous change.
    if (!awaitLocalList(clientId))
        return@withContext TypedRemoveLine("Not removed. Waiting for a fresh list of this device.", true)
    try {
        val read = readClient { target.createOperations(row.key.infoHash) }
        val operations = read.value ?: return@withContext if (read.failed)
            TypedRemoveLine("Not removed. ${target.label} could not be read, so nothing was sent.", true)
            else TypedRemoveLine("Not removed. It changed since it was listed.", false)
        val outcome = if (row.key.identity.v2 != null) {
            val port = operations.client as? FullIdentityJobPort
                ?: return@withContext TypedRemoveLine("Not removed. Remove it in Details.", false)
            val job = port.fullJob(row.key.identity)
            if (job == null || job.name != row.originalName || !sameLocalRegistration(row, job))
                return@withContext TypedRemoveLine("Not removed. It changed since it was listed.", false)
            if (deleteFiles && !(port.deletesFullJobFiles && job.directory != null)) return@withContext TypedRemoveLine(
                "Not removed. This client can't delete this transfer's files from here.", false)
            performFullJobRemove(receipts, clientId, port, job, deleteFiles, owner)
        } else {
            val hash = row.key.infoHash
            if (operations.client.torrent(hash)?.name != row.originalName)
                return@withContext TypedRemoveLine("Not removed. It changed since it was listed.", false)
            if (row.localRegistration != null &&
                operations.client.torrent(hash)?.localRegistration?.token != row.localRegistration)
                return@withContext TypedRemoveLine("Not removed. It changed since it was listed.", false)
            if (operations.client is BiglyBtLifecycleClient &&
                ClientCapability.REMOVE !in operations.session().capabilities) return@withContext TypedRemoveLine(
                "Not removed. Stop this BiglyBT job first.", false)
            val folder = row.reportedSaveFolder.takeIf { deleteFiles }
            if (deleteFiles && folder == null) return@withContext TypedRemoveLine(
                "Not removed. This client doesn't report where the files are.", false)
            removeV1Job(operations, receipts, ProtocolOperationReceiptOwner.Key(clientId, hash), folder, owner)
        }
        val gone = outcome is ClientOperationOutcome.Verified ||
            outcome is ClientOperationOutcome.Pending && outcome.registrationAbsent
        if (gone) forgetMoves(clientId, row.key.storedIdentity())
        TypedRemoveLine(
            if (gone && !deleteFiles) "Removed from ${target.label}; files kept."
            else if (outcome is ClientOperationOutcome.Verified) "Removed from ${target.label} with its files."
            else if (gone) "Removed from ${target.label}. File deletion was requested but isn't confirmed."
            else ProtocolOperationText.describe("Remove", outcome, target.label),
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
    TypedRemoveLine("Not confirmed. Check this transfer in Details.", true, RemovalPhase.UNCONFIRMED)

/** A listed device job is this exact native registration, not a later Add of the same torrent. */
private fun sameLocalRegistration(row: UnifiedTransferObservation, job: FullJob): Boolean =
    row.localRegistration == null || (job.registration as? LocalJobRegistration)?.token == row.localRegistration

private suspend fun removeV1Job(
    operations: ClientOperations, receipts: ProtocolOperationReceiptOwner,
    key: ProtocolOperationReceiptOwner.Key,
    /** The listed folder whose files go too, or null to keep them. */
    folder: String?, owner: () -> Boolean
): ClientOperationOutcome {
    val ticket = if (receipts.blocksWrite(key)) null
        else receipts.begin(key, RemoteCredentialLock.capture().toString(),
            if (folder != null) ProtocolOperationKind.REMOVE_DATA else ProtocolOperationKind.REMOVE)
    if (ticket == null) return ClientOperationOutcome.Refused(key.hash, "An earlier request needs checking first")
    return try {
        val outcome = withContext(RemoteWriteOwnerFence(owner) + ClientOperationWriteBoundary {
            if (!owner() || !receipts.possibleWrite(ticket))
                throw ClientRefusedException("The selected connection changed; nothing was written")
        }) {
            if (folder != null) operations.removeReviewedPayload(key.hash, folder)
            else operations.remove(key.hash, deleteData = false)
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
): Map<EnvironmentId, TypedRemoveTarget> = profiles.mapNotNull { profile ->
    val typed = profile.operations
    val listed = registration(profile)
    val create: suspend (String) -> ClientOperations? = when {
        listed != null -> { hash -> profile.freshRegistration(listed, hash) }
        typed != null -> { _ -> typed() }
        else -> return@mapNotNull null
    }
    profile.environment to TypedRemoveTarget(labels[profile.environment]?.removePrefix("Remote · ") ?: profile.label,
        create) { ownerCurrent(profile) }
}.toMap()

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
            Text("Remove jobs…")
        } else {
            Text(combinedRemovePreview(shown.map { it.displayName }), style = MaterialTheme.typography.bodyMedium)
            ResponsiveActionGroup { actionModifier ->
                Button(onClick = {
                    val run = { reviewed = null; onRemove(shown) }
                    if (shown.size > 1) confirmSensitive("Remove ${shown.size} transfers", run) else run()
                }, enabled = !running,
                    modifier = actionModifier) { Text("Remove selected (keep files)") }
                OutlinedButton(onClick = { reviewed = null }, modifier = actionModifier) { Text("Keep jobs") }
            }
        }
    }
}

internal fun combinedRemovePreview(names: List<String>): String =
    "Remove these ${names.size} jobs from their clients, one at a time. Downloaded files are kept and " +
        "keep using storage. Stop a running aria2 or BiglyBT job first. The " +
        "first uncertain result stops the batch.\n" + names.take(20).joinToString("\n") { "• $it" } +
        (if (names.size > 20) "\nand ${names.size - 20} more" else "")
