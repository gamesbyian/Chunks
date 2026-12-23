package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.LifecycleReply
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedBatchLifecycle
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.Aria2Admission
import io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient
import io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
import io.github.gamesbyian.chunks.rpc.ClientCapability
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
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext

/**
 * One selected row of a reviewed batch, on one saved client. It is the same Start/Stop
 * as Details: one durable receipt, one write, fresh readback. A Start that Details would first ask a queue question
 * about is not sent. A v2 or hybrid row is addressed only by the complete
 * registration it was listed with.
 */
internal fun typedLifecycleAdapter(
    clientId: String, rows: List<UnifiedTransferObservation>, receipts: ProtocolOperationReceiptOwner,
    createOperations: suspend (hash: String) -> ClientOperations?, ownerCurrent: () -> Boolean
) = UnifiedBatchLifecycle.Adapter { hash, start ->
    withContext(Dispatchers.IO) {
        val row = rows.singleOrNull { it.key.environment.value == clientId && it.key.infoHash == hash }
        if (row == null || !ownerCurrent()) return@withContext LifecycleReply.REFUSED
        val read = readClient { createOperations(hash) }
        val operations = read.value
            ?: return@withContext if (read.failed) LifecycleReply.REFUSED else LifecycleReply.HELD
        if (!ownerCurrent()) return@withContext LifecycleReply.REFUSED
        val full = row.key.identity.v2 != null
        val registration = row.qbittorrentRegistration
        val qbittorrent = operations.client as? QBittorrentClient
        if (full && (registration == null || registration.identity != row.key.identity || row.metadataPending != false ||
                qbittorrent == null || !qbittorrent.ownsProfile(clientId))) return@withContext LifecycleReply.HELD
        val bigly = operations.client as? BiglyBtLifecycleClient
        if (bigly != null && ClientCapability.START_STOP !in bigly.session().capabilities)
            return@withContext LifecycleReply.HELD
        val aria = (operations.client as? Aria2LifecycleClient)?.takeIf { start && it.needsQueueReview }
        // A free slot needs no choice. Queueing behind or pausing another job does.
        val slot = aria?.let {
            readOrNull { it.reviewQueue() }?.takeIf(Aria2Admission::startsNow) ?: return@withContext LifecycleReply.HELD
        }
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
            var sent = false
            val outcome = try {
                withContext(RemoteWriteOwnerFence(ownerCurrent) + ClientOperationWriteBoundary {
                    if (!ownerCurrent() || !receipts.possibleWrite(ticket))
                        throw ClientRefusedException("The selected connection changed; nothing was written")
                    sent = true
                }) {
                    if (full) requireNotNull(qbittorrent).setReportedStarted(requireNotNull(registration), start)
                    else if (slot != null) operations.queueAria2(hash, slot)
                    else operations.setStarted(hash, start)
                }
            } catch (_: TimeoutCancellationException) { noReply(key.hash, sent) }
              catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) {
                if (sent) ClientOperationOutcome.Uncertain(key.hash, "unexpected failure")
                else ClientOperationOutcome.Refused(key.hash, "The client could not be read; nothing was sent")
              }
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

/** Only a request that may have left this device is uncertain. Before that, a silent client changed nothing. */
internal fun noReply(hash: String, sent: Boolean): ClientOperationOutcome =
    if (sent) ClientOperationOutcome.Uncertain(hash, "no reply in time")
    else ClientOperationOutcome.Refused(hash, "The client did not answer in time; nothing was sent")

/** A read before any write: its answer, or that the client could not be read at all. */
internal class ClientRead<T : Any>(val value: T?, val failed: Boolean)

/** A client that does not answer in time is an unknown state, not a cancelled batch. */
internal suspend fun <T : Any> readClient(read: suspend () -> T?): ClientRead<T> = try { ClientRead(read(), false) }
    catch (_: TimeoutCancellationException) { ClientRead(null, true) }
    catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { ClientRead(null, true) }

internal suspend fun <T : Any> readOrNull(read: suspend () -> T?): T? = readClient(read).value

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

/** The registration read behind the rows currently listed for one aria2 or BiglyBT profile. */
internal val CombinedProtocolSources.registration: (CombinedReadOnlyProtocolProfile) -> CombinedReadOnlyProtocolListing?
    get() = { profile ->
        listings[profile.environment]?.takeIf { it.witness == profile.identityWitness && !it.failed &&
            (profile.backend == RemoteBackendKind.ARIA2 && it.ariaRegistration != null ||
                profile.backend == RemoteBackendKind.BIGLYBT && it.biglyReports != null) }
    }

/**
 * aria2 and BiglyBT bind each change to one complete read of their queue, which every
 * earlier change in a batch retires. Read again, and answer only for the listed registration.
 */
internal suspend fun CombinedReadOnlyProtocolProfile.freshRegistration(
    listed: CombinedReadOnlyProtocolListing, hash: String
): ClientOperations? {
    val fresh = inspect()
    listed.ariaRegistration?.let { before ->
        val now = fresh.ariaRegistration ?: return null
        return before.sameJobIn(now, hash)?.let { now.operations(hash) }
    }
    val before = listed.biglyReports ?: return null
    val now = fresh.biglyReports ?: return null
    return before.sameJobIn(now, hash)?.let { ClientOperations(BiglyBtLifecycleClient(now, it)) }
}

/**
 * Adapters for the selected saved clients whose everyday Start/Stop is offered in Details.
 * aria2 and BiglyBT read their registration and whole queue again for every job. A Start that
 * would need a queue choice, or that BiglyBT allows only while its other jobs are stopped, is held.
 */
internal fun combinedTypedLifecycle(
    profiles: List<CombinedReadOnlyProtocolProfile>,
    sources: List<io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot>,
    receipts: ProtocolOperationReceiptOwner, ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    registration: (CombinedReadOnlyProtocolProfile) -> CombinedReadOnlyProtocolListing? = { null }
): Map<io.github.gamesbyian.chunks.model.EnvironmentId, UnifiedBatchLifecycle.Adapter> {
    val rows = sources.flatMap { it.transfers }
    return profiles.mapNotNull { profile ->
        val listed = registration(profile)
        val create: suspend (String) -> ClientOperations? = when {
            listed != null -> { hash -> profile.freshRegistration(listed, hash) }
            profile.backend in typedLifecycleBackends && profile.operations != null -> { _ -> profile.operations.invoke() }
            else -> return@mapNotNull null
        }
        profile.environment to typedLifecycleAdapter(profile.id, rows, receipts, create) { ownerCurrent(profile) }
    }.toMap()
}

/** The connected, unlocked saved clients among [environments] that can be started and stopped from the list. */
internal fun typedLifecycleProfiles(
    profiles: List<CombinedReadOnlyProtocolProfile>,
    allowed: Set<io.github.gamesbyian.chunks.model.EnvironmentId>,
    environments: Set<io.github.gamesbyian.chunks.model.EnvironmentId>,
    registration: (CombinedReadOnlyProtocolProfile) -> CombinedReadOnlyProtocolListing? = { null }
) = profiles.filter {
    it.environment in allowed && it.environment in environments &&
        (it.operations != null && it.backend in typedLifecycleBackends || registration(it) != null)
}

private val typedLifecycleBackends = setOf(
    RemoteBackendKind.QBITTORRENT,
    RemoteBackendKind.TRANSMISSION,
    RemoteBackendKind.DELUGE
)
