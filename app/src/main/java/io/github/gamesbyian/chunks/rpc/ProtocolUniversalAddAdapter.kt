package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator
import io.github.gamesbyian.chunks.model.UniversalAddIntent
import io.github.gamesbyian.chunks.model.UniversalAddPlace
import io.github.gamesbyian.chunks.model.UniversalAddSource
import io.github.gamesbyian.chunks.model.UniversalAddTarget
import io.github.gamesbyian.chunks.model.UniversalAddExecutor
import io.github.gamesbyian.chunks.model.UniversalAddLifecycle
import io.github.gamesbyian.chunks.model.UniversalAddObserver
import io.github.gamesbyian.chunks.model.UniversalAddRun
import io.github.gamesbyian.chunks.model.UniversalAddSettlement
import io.github.gamesbyian.chunks.model.UniversalAddWriteBoundary
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Bridges the shared Universal Add ticket to a Transmission/qBittorrent/Deluge
 * client through the one [ClientOperations] workflow, as
 * `LocalUniversalAddAdapter` and `RemoteUniversalAddAdapter` do for Local and
 * rTorrent. The coordinator owns authorization and evidence; this adapter only
 * builds the reviewed intent and records what the single write proved.
 */
internal object ProtocolUniversalAddAdapter {
    fun intent(
        clientId: String,
        request: ClientAddRequest,
        clientDefaultFolder: String?,
        allowArtwork: Boolean = true
    ): UniversalAddIntent = UniversalAddIntent(
        source = when (val source = request.source) {
            is ClientAddSource.TorrentFile -> UniversalAddSource.metainfo(source.bytes, source.infoHash)
            is ClientAddSource.Magnet -> UniversalAddSource.magnet(source.uri, source.infoHash)
        },
        target = UniversalAddTarget.ProtocolClient(EnvironmentId(clientId)),
        place = request.directory?.let { UniversalAddPlace.RemoteCustom(it) }
            ?: UniversalAddPlace.RemoteDefault(clientDefaultFolder.orEmpty()),
        startWhenAdded = request.startNow,
        allowArtwork = allowArtwork
    )

    /**
     * Execute exactly one Add for [ticket] through the shared lifecycle and
     * record the evidence on [coordinator]. Never retries; any failure after
     * the write boundary keeps the attempted-write fence.
     */
    suspend fun submit(
        coordinator: UniversalAddCoordinator,
        ticket: UniversalAddCoordinator.Ticket,
        operations: ClientOperations,
        request: ClientAddRequest,
        clock: () -> Long = System::currentTimeMillis
    ): ClientOperationOutcome {
        val executor = ProtocolAddExecutor(operations, request, clock)
        executor.requireTicket(ticket)
        return when (val run = UniversalAddLifecycle.run(coordinator, ticket, executor)) {
            is UniversalAddRun.Completed -> run.result
            is UniversalAddRun.Failed -> ClientOperationOutcome.Uncertain(request.source.infoHash, tr("common.unexpected_failure",
                "unexpected failure"))
        }
    }
}

/**
 * The Transmission/qBittorrent/Deluge executor for the
 * shared [UniversalAddLifecycle]. The one write is [ClientOperations.add]:
 * exact-absence precondition, ONE add, exact readback.
 */
internal class ProtocolAddExecutor(
    private val operations: ClientOperations,
    private val request: ClientAddRequest,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Local privacy preference preflight. Failure is a proven no-write refusal. */
    private val prepareBeforeWrite: (suspend () -> Boolean)? = null,
    /** Set up on the verified stopped job before the requested Start. */
    private val beforeStart: (suspend (hash: String) -> Unit)? = null
) : UniversalAddExecutor<ClientOperationOutcome> {
    private var writeStartedAt = -1L

    fun requireTicket(ticket: UniversalAddCoordinator.Ticket) {
        require(ticket.intent.source.expectedInfoHash.equals(request.source.infoHash, ignoreCase = true)) {
            tr("rpc.protocol_universal_add_adapter.the_request_is_not_the_reviewed_tickets",
                "The request is not the reviewed ticket's source")
        }
        if (operations.client is Aria2Rpc.AddClient) {
            require(ticket.intent.target.environment.value == operations.client.profileId)
            require(ticket.intent.source.magnetForSubmission() == (request.source as? ClientAddSource.Magnet)?.uri) {
                tr("rpc.protocol_universal_add_adapter.the_aria2_magnet_changed_after_review", "The aria2 magnet changed after review")
            }
        }
        require(ticket.intent.target is UniversalAddTarget.ProtocolClient) { tr("rpc.protocol_universal_add_adapter.not_a_protocol_client_ticket",
            "Not a protocol client ticket") }
        val place = ticket.intent.place
        require(ticket.intent.startWhenAdded == request.startNow && when (place) {
            is UniversalAddPlace.RemoteCustom -> ClientHashes.sameDirectory(place.absolutePath, request.directory)
            is UniversalAddPlace.RemoteDefault -> request.directory == null
            else -> false
        }) { tr("rpc.protocol_universal_add_adapter.the_request_is_not_the_reviewed_tickets_2",
            "The request is not the reviewed ticket's Place and Start") }
    }

    override suspend fun execute(
        ticket: UniversalAddCoordinator.Ticket,
        boundary: UniversalAddWriteBoundary
    ): ClientOperationOutcome {
        requireTicket(ticket)
        val place = ticket.intent.place
        val reviewedDefault = (place as? UniversalAddPlace.RemoteDefault)?.reviewedProtocolFolder()
        if (place is UniversalAddPlace.RemoteDefault && reviewedDefault == null) {
            return ClientOperationOutcome.Refused(request.source.infoHash,
                tr("rpc.protocol_universal_add_adapter.the_default_folder_could_not_be_confirmed",
                    "The default folder could not be confirmed; choose an explicit folder"))
        }
        val result = operations.add(request, reviewedDefaultDirectory = reviewedDefault, beforeStart = beforeStart) {
            if (reviewedDefault != null) {
                val currentDefault = try {
                    operations.session(refresh = true).defaultDownloadDirectory
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) { null }
                if (!ClientHashes.sameDirectory(reviewedDefault, currentDefault)) {
                    return@add tr("rpc.protocol_universal_add_adapter.the_reviewed_default_folder_could_not_be",
                        "The reviewed default folder could not be confirmed; review Save to again")
                }
            }
            // Read-only absence/capability checks have already passed. A refusal
            // there cannot change the preference of an existing transfer.
            val prepared = try {
                ticket.intent.allowArtwork || prepareBeforeWrite?.invoke() == true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { false }
            if (!prepared) tr("rpc.protocol_universal_add_adapter.the_artwork_preference_could_not_be_saved",
                "The artwork preference could not be saved; nothing was sent")
            else {
                writeStartedAt = clock()
                boundary.enter()
                null
            }
        }
        if (result is ClientOperationOutcome.Verified &&
            !ClientHashes.sameDirectory(result.observed?.downloadDirectory, place.reviewedProtocolFolder())) {
            return ClientOperationOutcome.Pending(result.hash, result.observed,
                tr("rpc.protocol_universal_add_adapter.registered_but_the_reviewed_folder_could_not",
                    "Registered, but the reviewed folder could not be confirmed"))
        }
        return result
    }

    override suspend fun settle(
        ticket: UniversalAddCoordinator.Ticket,
        result: ClientOperationOutcome
    ): UniversalAddSettlement = when (result) {
        // Exact absence first, one write, exact readback: positive provenance.
        is ClientOperationOutcome.Verified -> UniversalAddSettlement.Observed(
            UniversalAddCoordinator.ExactSessionObservation(
                environment = ticket.intent.target.environment, infoHash = result.hash,
                observedAtEpochMillis = writeStartedAt, registered = true,
                reviewedPlaceVerified = true, started = request.startNow,
                newRegistrationVerified = true))
        // Nothing was written (precondition, capability or definite refusal).
        is ClientOperationOutcome.Refused -> UniversalAddSettlement.KnownNoWrite
        // Something may have landed: keep the attempted-write fence.
        is ClientOperationOutcome.Pending, is ClientOperationOutcome.Uncertain ->
            UniversalAddSettlement.ReadbackRequired
    }
}

/** Read-only exact-hash recheck of a retained protocol Add ticket. */
internal class ProtocolAddObserver(
    private val client: TorrentClient,
    private val clock: () -> Long = System::currentTimeMillis
) : UniversalAddObserver {
    /**
     * One exact-hash read (never a write). It can confirm the exact job, its
     * reviewed folder and requested Start, but never who registered it.
     */
    override suspend fun observe(
        ticket: UniversalAddCoordinator.Ticket
    ): UniversalAddCoordinator.ExactSessionObservation? {
        val hash = ticket.intent.source.expectedInfoHash
        if (client is BiglyBtRpc.AddClient && !client.ownsAttempt(hash)) return null
        if (client is Aria2Rpc.AddClient && (ticket.intent.target.environment.value != client.profileId ||
                !client.ownsAttempt(hash))) return null
        val observedAt = clock()
        val topics = ticket.intent.source.reviewedIdentity
        val torrent = try {
            if (topics == null) client.torrent(hash)
            else {
                if (client !is QBittorrentClient || !client.ownsProfile(ticket.intent.target.environment.value) ||
                    ticket.intent.target !is UniversalAddTarget.ProtocolClient ||
                    ticket.intent.source.kind == UniversalAddSource.Kind.MAGNET &&
                    ticket.intent.source.magnetForSubmission()?.let(QBittorrentMagnet::parse) != topics) return null
                if (ticket.intent.source.kind == UniversalAddSource.Kind.TORRENT_METAINFO)
                    client.reportedDocument(topics, ticket.intent.place.reviewedProtocolFolder() ?: return null)
                else client.reportedMagnet(topics, requireMetadata = ticket.intent.source.stopOnMetadata,
                    recoverHybrid = topics.v1 == null)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { return null }
        if (topics == null && torrent != null && !torrent.hash.equals(hash, ignoreCase = true)) return null
        val reviewedFolder = ticket.intent.place.reviewedProtocolFolder()
        val started = torrent?.runState?.started
        return UniversalAddCoordinator.ExactSessionObservation(
            environment = ticket.intent.target.environment,
            infoHash = hash,
            observedAtEpochMillis = observedAt,
            registered = torrent != null,
            reviewedPlaceVerified = torrent != null &&
                ClientHashes.sameDirectory(torrent.downloadDirectory, reviewedFolder),
            // A client that is still checking or queued has not proved either Start state.
            started = started,
            verifiedV2Identity = torrent?.reportedBep52?.identity,
            stoppedMetadataObserved = torrent != null && (ticket.intent.source.stopOnMetadata ||
                ticket.intent.source.kind == UniversalAddSource.Kind.MAGNET && topics?.v2 != null &&
                topics.v1 == null && torrent.reportedBep52?.identity?.v1 != null),
            newRegistrationVerified = false
        )
    }
}

private fun UniversalAddPlace.reviewedProtocolFolder(): String? = when (this) {
    is UniversalAddPlace.RemoteCustom -> absolutePath
    is UniversalAddPlace.RemoteDefault -> runCatching { ClientHashes.requireDirectory(observedDefaultPath) }.getOrNull()
    else -> null
}

/** Keep full topics out of the legacy v1-only ClientAddRequest path. */
internal class QBittorrentMagnetExecutor(
    private val client: QBittorrentClient,
    private val reviewed: UniversalAddIntent,
    private val ownerCurrent: () -> Boolean,
    private val prepareArtwork: suspend () -> Boolean
) : UniversalAddExecutor<ClientOperationOutcome> {
    private var sentAt = -1L

    override suspend fun execute(ticket: UniversalAddCoordinator.Ticket, boundary: UniversalAddWriteBoundary):
        ClientOperationOutcome {
        val hash = reviewed.source.expectedInfoHash
        fun refused() = ClientOperationOutcome.Refused(hash, tr("rpc.protocol_universal_add_adapter.review_the_stopped_add_and_its_folder",
            "Review the stopped Add and its folder again"))
        val uri = reviewed.source.magnetForSubmission()
        val topics = reviewed.source.reviewedIdentity ?: return refused()
        val folder = reviewed.place.reviewedProtocolFolder() ?: return refused()
        if (ticket.intent !== reviewed || reviewed.target !is UniversalAddTarget.ProtocolClient ||
            !client.ownsProfile(reviewed.target.environment.value) || reviewed.startWhenAdded || !ownerCurrent())
            return refused()
        return kotlinx.coroutines.withContext(RemoteWriteOwnerFence(ownerCurrent)) {
            client.registerStoppedDefinition(uri, reviewed.source.metainfoForSubmission(), topics, folder, stopOnMetadata = reviewed.source.stopOnMetadata, prepare = {
                ownerCurrent() && (reviewed.place !is UniversalAddPlace.RemoteDefault ||
                    client.matchesMagnetDefault(folder)) &&
                    ownerCurrent() && (reviewed.allowArtwork || prepareArtwork())
            }, beforeWrite = {
                check(ownerCurrent())
                sentAt = System.currentTimeMillis()
                boundary.enter()
            })
        }
    }

    override suspend fun settle(ticket: UniversalAddCoordinator.Ticket, result: ClientOperationOutcome) = when (result) {
        is ClientOperationOutcome.Verified -> UniversalAddSettlement.Observed(
            UniversalAddCoordinator.ExactSessionObservation(
                reviewed.target.environment, result.hash, sentAt, registered = true,
                reviewedPlaceVerified = ClientHashes.sameDirectory(result.observed?.downloadDirectory,
                    reviewed.place.reviewedProtocolFolder()),
                started = result.observed?.runState?.started, newRegistrationVerified = true,
                verifiedV2Identity = result.observed?.reportedBep52?.identity,
                stoppedMetadataObserved = reviewed.source.stopOnMetadata))
        is ClientOperationOutcome.Refused -> UniversalAddSettlement.KnownNoWrite
        else -> UniversalAddSettlement.ReadbackRequired
    }
}
