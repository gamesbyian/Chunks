package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
    val createOperations: (hash: String) -> ClientOperations?,
    /** An unconfirmed v2 or hybrid removal can only be checked again on a saved client. */
    val removesFullIdentity: Boolean = true,
    val ownerCurrent: () -> Boolean
)

/** This device's running engine as a removal target; its v2 and hybrid jobs stay in Details. */
internal fun localRemoveTarget(context: android.content.Context): Map<EnvironmentId, TypedRemoveTarget> {
    val engine = LocalEngineHolder.current() ?: return emptyMap()
    val client = LocalTorrentClient.forApp(context)
    return mapOf(EnvironmentSnapshots.LOCAL to TypedRemoveTarget("this device", { ClientOperations(client) },
        removesFullIdentity = false) { LocalEngineHolder.current() === engine })
}

internal data class TypedRemoveLine(val text: String, val stop: Boolean)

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
    for ((index, row) in reviewed.withIndex()) {
        val target = targets[row.key.environment]
        val line = if (target == null) TypedRemoveLine("Not removed. Remove it in Details.", false)
            else removeOneJob(row, target, receipts, forgetMoves) { current() && target.ownerCurrent() }
        results += row.displayName + ": " + line.text
        if (line.stop) {
            val left = reviewed.size - index - 1
            if (left > 0) results += "$left more were not attempted."
            break
        }
    }
    return results
}

private suspend fun removeOneJob(
    row: UnifiedTransferObservation, target: TypedRemoveTarget, receipts: ProtocolOperationReceiptOwner,
    forgetMoves: (String, String) -> Unit, owner: () -> Boolean
): TypedRemoveLine = withContext(Dispatchers.IO) {
    if (!owner()) return@withContext TypedRemoveLine("Not removed. The connection changed.", true)
    val clientId = row.key.environment.value
    if (row.key.identity.v2 != null && !target.removesFullIdentity)
        return@withContext TypedRemoveLine("Not removed. Remove it in Details.", false)
    // The device list must have been read again since its previous change.
    if (!awaitLocalList(clientId))
        return@withContext TypedRemoveLine("Not removed. Waiting for a fresh list of this device.", true)
    try {
        val operations = target.createOperations(row.key.infoHash)
            ?: return@withContext TypedRemoveLine("Not removed. It changed since it was listed.", false)
        val outcome = if (row.key.identity.v2 != null) {
            val port = operations.client as? FullIdentityJobPort
                ?: return@withContext TypedRemoveLine("Not removed. Remove it in Details.", false)
            val job = port.fullJob(row.key.identity)
            if (job == null || job.name != row.originalName)
                return@withContext TypedRemoveLine("Not removed. It changed since it was listed.", false)
            performFullJobRemove(receipts, clientId, port, job, owner)
        } else {
            val hash = row.key.infoHash
            if (operations.client.torrent(hash)?.name != row.originalName)
                return@withContext TypedRemoveLine("Not removed. It changed since it was listed.", false)
            removeV1Job(operations, receipts, ProtocolOperationReceiptOwner.Key(clientId, hash), owner)
        }
        val gone = outcome is ClientOperationOutcome.Verified ||
            outcome is ClientOperationOutcome.Pending && outcome.registrationAbsent
        if (gone) forgetMoves(clientId, row.key.storedIdentity())
        TypedRemoveLine(
            if (gone) "Removed from ${target.label}; files kept."
            else ProtocolOperationText.describe("Remove", outcome, target.label),
            !gone && outcome !is ClientOperationOutcome.Refused)
    } catch (cancel: CancellationException) { throw cancel }
      catch (_: Exception) { TypedRemoveLine("Not confirmed. Check this transfer in Details.", true) }
}

private suspend fun removeV1Job(
    operations: ClientOperations, receipts: ProtocolOperationReceiptOwner,
    key: ProtocolOperationReceiptOwner.Key, owner: () -> Boolean
): ClientOperationOutcome {
    val ticket = if (receipts.blocksWrite(key)) null
        else receipts.begin(key, RemoteCredentialLock.capture().toString(), ProtocolOperationKind.REMOVE)
    if (ticket == null) return ClientOperationOutcome.Refused(key.hash, "An earlier request needs checking first")
    return try {
        val outcome = withContext(RemoteWriteOwnerFence(owner) + ClientOperationWriteBoundary {
            if (!owner() || !receipts.possibleWrite(ticket))
                throw ClientRefusedException("The selected connection changed; nothing was written")
        }) { operations.remove(key.hash, deleteData = false) }
        receipts.complete(ticket, outcome)
        outcome
    } finally { receipts.cancel(ticket) }
}

/** The saved clients among [profiles] that jobs can be removed from, each bound to its own account. */
internal fun typedRemoveTargets(
    profiles: List<CombinedReadOnlyProtocolProfile>, labels: Map<EnvironmentId, String>,
    ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    ariaRead: (CombinedReadOnlyProtocolProfile) -> Aria2Rpc.RegistrationRead? = { null }
): Map<EnvironmentId, TypedRemoveTarget> = profiles.mapNotNull { profile ->
    val typed = profile.operations
    val aria = if (profile.backend == RemoteBackendKind.ARIA2) ariaRead(profile) else null
    val create: (String) -> ClientOperations? = when {
        aria != null -> { hash -> aria.takeIf { read -> read.snapshot.torrents.any { it.infoHash == hash } }?.operations(hash) }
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
    var reviewed by remember(selected) { mutableStateOf<List<UnifiedTransferObservation>?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    val shown = reviewed
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (shown == null) OutlinedButton(onClick = { reviewed = rows().filter { it.key in selected } }, enabled = !running, modifier = button) {
            Text("Remove jobs…")
        } else {
            Text(combinedRemovePreview(shown.map { it.displayName }), style = MaterialTheme.typography.bodyMedium)
            ResponsiveActionGroup { actionModifier ->
                Button(onClick = { reviewed = null; onRemove(shown) }, enabled = !running,
                    modifier = actionModifier) { Text("Remove selected (keep files)") }
                OutlinedButton(onClick = { reviewed = null }, modifier = actionModifier) { Text("Keep jobs") }
            }
        }
    }
}

internal fun combinedRemovePreview(names: List<String>): String =
    "Remove these ${names.size} jobs from their clients, one at a time. Downloaded files are kept and " +
        "keep using storage. Jobs on this device and saved qBittorrent, Transmission, Deluge and paused aria2 jobs are removed here. The " +
        "first uncertain result stops the batch.\n" + names.take(20).joinToString("\n") { "• $it" } +
        (if (names.size > 20) "\nand ${names.size - 20} more" else "")
