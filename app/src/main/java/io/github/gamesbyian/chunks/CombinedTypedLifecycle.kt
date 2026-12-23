package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.LifecycleReply
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedBatchLifecycle
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.delugeAdmissionVersions
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.ReviewedAdmissionClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One selected row of a reviewed batch, on one saved qBittorrent, Transmission or
 * Deluge client. It is the same Start/Stop as Details: one durable receipt, one
 * write, fresh readback. A Start that Details would first ask a queue question
 * about is not sent. A v2 or hybrid row is addressed only by the complete
 * registration it was listed with.
 */
internal fun typedLifecycleAdapter(
    clientId: String, rows: List<UnifiedTransferObservation>, receipts: ProtocolOperationReceiptOwner,
    createOperations: () -> ClientOperations, ownerCurrent: () -> Boolean
) = UnifiedBatchLifecycle.Adapter { hash, start ->
    withContext(Dispatchers.IO) {
        val row = rows.singleOrNull { it.key.environment.value == clientId && it.key.infoHash == hash }
        if (row == null || !ownerCurrent()) return@withContext LifecycleReply.REFUSED
        val operations = createOperations()
        val full = row.key.identity.v2 != null
        val registration = row.qbittorrentRegistration
        val qbittorrent = operations.client as? QBittorrentClient
        if (full && (registration == null || registration.identity != row.key.identity || row.metadataPending != false ||
                qbittorrent == null || !qbittorrent.ownsProfile(clientId))) return@withContext LifecycleReply.HELD
        if (!full && start && needsQueueChoice(operations, hash)) return@withContext LifecycleReply.HELD
        val kind = when {
            !full -> if (start) ProtocolOperationKind.START else ProtocolOperationKind.STOP
            start -> ProtocolOperationKind.QBITTORRENT_START
            else -> ProtocolOperationKind.QBITTORRENT_STOP
        }
        val key = ProtocolOperationReceiptOwner.Key(clientId, if (full) requireNotNull(registration).receiptHash else hash)
        val ticket = if (receipts.blocksWrite(key)) null
            else receipts.begin(key, RemoteCredentialLock.capture().toString(), kind)
        if (ticket == null) return@withContext LifecycleReply.HELD
        try {
            val outcome = try {
                withContext(RemoteWriteOwnerFence(ownerCurrent) + ClientOperationWriteBoundary {
                    if (!ownerCurrent() || !receipts.possibleWrite(ticket))
                        throw ClientRefusedException("The selected connection changed; nothing was written")
                }) {
                    if (full) requireNotNull(qbittorrent).setReportedStarted(requireNotNull(registration), start)
                    else operations.setStarted(hash, start)
                }
            } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { ClientOperationOutcome.Uncertain(key.hash, "unexpected failure") }
            receipts.complete(ticket, outcome)
            when (outcome) {
                is ClientOperationOutcome.Verified -> LifecycleReply.VERIFIED
                is ClientOperationOutcome.Pending -> LifecycleReply.ACKNOWLEDGED
                is ClientOperationOutcome.Refused -> LifecycleReply.REFUSED
                is ClientOperationOutcome.Uncertain -> LifecycleReply.UNCERTAIN
            }
        } finally { receipts.cancel(ticket) }
    }
}

/** True when Details would review the client's queue before this Start, or cannot tell. */
private suspend fun needsQueueChoice(operations: ClientOperations, hash: String): Boolean = try {
    val client = operations.client as? ReviewedAdmissionClient
    val version = operations.session().version
    val reviewed = when (operations.client) {
        is DelugeClient -> version in delugeAdmissionVersions
        is TransmissionClient -> version in TransmissionClient.admissionVersions
        is QBittorrentClient -> version in QBittorrentClient.admissionVersions
        else -> false
    }
    client != null && reviewed && client.reviewAdmission(hash) != null
} catch (cancel: CancellationException) { throw cancel }
  catch (_: Exception) { true }

/** The aria2 registration read behind the rows currently listed for one profile. */
internal val CombinedProtocolSources.ariaRead: (CombinedReadOnlyProtocolProfile) -> Aria2Rpc.RegistrationRead?
    get() = { profile ->
        listings[profile.environment]?.takeIf { it.witness == profile.identityWitness && !it.failed }?.ariaRegistration
    }

/**
 * Adapters for the selected saved clients whose everyday Start/Stop is offered in Details.
 * aria2 uses the registration read behind its listed rows; it re-reads its whole queue before
 * a write and refuses a Start while anything is active.
 */
internal fun combinedTypedLifecycle(
    profiles: List<CombinedReadOnlyProtocolProfile>,
    sources: List<io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot>,
    receipts: ProtocolOperationReceiptOwner, ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    ariaRead: (CombinedReadOnlyProtocolProfile) -> Aria2Rpc.RegistrationRead? = { null }
): Map<io.github.gamesbyian.chunks.model.EnvironmentId, UnifiedBatchLifecycle.Adapter> {
    val rows = sources.flatMap { it.transfers }
    fun adapter(profile: CombinedReadOnlyProtocolProfile, create: () -> ClientOperations) =
        typedLifecycleAdapter(profile.id, rows, receipts, create) { ownerCurrent(profile) }
    return profiles.filter { it.backend in typedLifecycleBackends }.mapNotNull { profile ->
        val create = profile.operations ?: return@mapNotNull null
        profile.environment to adapter(profile, create)
    }.toMap() + profiles.filter { it.backend == RemoteBackendKind.ARIA2 }.mapNotNull { profile ->
        val read = ariaRead(profile) ?: return@mapNotNull null
        profile.environment to UnifiedBatchLifecycle.Adapter { hash, start ->
            if (read.snapshot.torrents.none { it.infoHash == hash }) LifecycleReply.HELD
            else adapter(profile) { read.operations(hash) }.setStarted(hash, start)
        }
    }
}

/** The connected, unlocked saved clients among [environments] that can be started and stopped from the list. */
internal fun typedLifecycleProfiles(
    profiles: List<CombinedReadOnlyProtocolProfile>,
    allowed: Set<io.github.gamesbyian.chunks.model.EnvironmentId>,
    environments: Set<io.github.gamesbyian.chunks.model.EnvironmentId>,
    ariaRead: (CombinedReadOnlyProtocolProfile) -> Aria2Rpc.RegistrationRead? = { null }
) = profiles.filter {
    it.environment in allowed && it.environment in environments &&
        (it.operations != null && it.backend in typedLifecycleBackends ||
            it.backend == RemoteBackendKind.ARIA2 && ariaRead(it) != null)
}

private val typedLifecycleBackends = setOf(
    RemoteBackendKind.QBITTORRENT,
    RemoteBackendKind.TRANSMISSION,
    RemoteBackendKind.DELUGE
)
