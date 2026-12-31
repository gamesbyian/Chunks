package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.UniversalAddCoordinator
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator.ExactSessionObservation
import io.github.gamesbyian.chunks.model.UniversalAddPlace
import io.github.gamesbyian.chunks.model.UniversalAddSource
import io.github.gamesbyian.chunks.model.UniversalAddTarget
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A known refusal before RTorrentRemote could issue any non-idempotent load.
 * Unlike a lost write acknowledgement, this can release the shared ticket.
 * Never expose raw transport/authentication errors or private paths in UI.
 */
internal class RemotePreWriteRefusal(val artworkPreferenceFailed: Boolean = false, val needsTracker: Boolean = false,
                                     val tooLarge: String? = null) : IllegalStateException(
    tr("rpc.remote_universal_add_adapter.rtorrent_preflight_failed_before_any_add_command",
        "rTorrent preflight failed before any Add command")
)

/** rTorrent with DHT disabled discards a job that names no tracker. Thrown before any load command. */
internal class RTorrentNeedsTrackerException : ClientRefusedException(
    tr("rpc.remote_universal_add_adapter.rtorrent_has_dht_turned_off_so_it",
        "rTorrent has DHT turned off, so it cannot keep a job without trackers. Nothing was added"))

/** rTorrent answers a request over its own limit with a fault, so a larger .torrent file is refused before it is sent. */
internal class RTorrentRequestTooLargeException private constructor(message: String) : ClientRefusedException(message) {
    constructor(accepted: Long, needed: Long) : this(
        tr("rpc.remote_universal_add_adapter.this_torrent_file_needs_a_request_of",
            "This .torrent file needs a request of {needed}, and this rTorrent accepts up to {accepted}. Raise \"{largestREQUEST}\" " +
            "in its advanced settings, or use the magnet link. Nothing was added",
            Units.bytes(needed), Units.bytes(accepted), AdvancedSetting.LARGEST_REQUEST))
    companion object {
        /** HTTP 413: the web server refused the request by its size and passed nothing on. */
        fun byWebServer() = RTorrentRequestTooLargeException(tr("rpc.remote_universal_add_adapter.this_torrent_file_is_larger_than_the",
            "This .torrent file is larger than the web server in front of rTorrent accepts. Raise the request size limit of that web " +
            "server, or use the magnet link. Nothing was added"))
    }
}

/** Result of the existing rTorrent Add operations, with optional file-priority feedback. */
internal class RemoteAddExecution(val result: RemoteAddAndStart, val orderNote: String?)

/**
 * rTorrent port for the shared, process-only Universal Add submission ticket.
 * This class holds no draft, mutable attempt flag, client credentials or queued
 * executor. The owning coordinator must authorize once, mint a ticket before
 * suspending, and retain its write-attempt latch through uncertain outcomes.
 *
 * All writes and readbacks remain in the existing RTorrentRemote adapter.
 * Reconciliation here is exclusively read-only, including a lost Start reply
 * after stopped-first file-priority setup.
 */
internal class RemoteUniversalAddAdapter(private val remote: RTorrentRemote) {
    /**
     * Reconstruct the engine-validated plan from the ticket's frozen source.
     * Verifying the actual metainfo hash here closes the shared model's
     * deliberately protocol-neutral (caller-validated) metainfo boundary.
     * Never use a filename, navigation draft or different connected account.
     */
    fun planFor(ticket: UniversalAddCoordinator.Ticket): StoppedRemoteAddPlan {
        val intent = ticket.intent
        val account = intent.target as? UniversalAddTarget.AuthenticatedRemoteClient
            ?: throw IllegalArgumentException(tr("rpc.remote_universal_add_adapter.remote_add_requires_an_authenticated_remote_client",
                "Remote Add requires an authenticated remote client"))
        check(account.accountScope == remote.addAccountScope()) {
            tr("rpc.remote_universal_add_adapter.the_rtorrent_account_or_exact_numbered_route",
                "The rTorrent account or exact numbered route changed; reconnect before Add or readback")
        }
        val (destination, serverDefault) = when (val place = intent.place) {
            is UniversalAddPlace.RemoteCustom -> place.absolutePath to false
            is UniversalAddPlace.RemoteDefault -> place.observedDefaultPath to true
            else -> throw IllegalArgumentException(tr("rpc.remote_universal_add_adapter.remote_add_requires_a_place_on_that",
                "Remote Add requires a Place on that client"))
        }
        val source = intent.source
        val link = when (source.kind) {
            UniversalAddSource.Kind.MAGNET -> requireNotNull(source.magnetForSubmission()) {
                tr("rpc.remote_universal_add_adapter.expected_reviewed_magnet_source", "Expected reviewed magnet source")
            }
            UniversalAddSource.Kind.TORRENT_METAINFO -> {
                val bytes = requireNotNull(source.metainfoForSubmission()) {
                    tr("rpc.remote_universal_add_adapter.expected_reviewed_torrent_bytes", "Expected reviewed torrent bytes")
                }
                val actualHash = TorrentMetainfoReader.preview(bytes).infoHashV1
                require(actualHash.equals(source.expectedInfoHash, ignoreCase = true)) {
                    tr("rpc.remote_universal_add_adapter.reviewed_metainfo_changed_identity", "Reviewed metainfo changed identity")
                }
                "magnet:?xt=urn:btih:$actualHash"
            }
        }
        val plan = if (serverDefault)
            StoppedRemoteAddPlan.fromMagnetAtRemoteDefault(link, destination)
        else StoppedRemoteAddPlan.fromMagnet(link, destination)
        require(plan.expectedInfoHash.equals(source.expectedInfoHash, ignoreCase = true)) {
            tr("rpc.remote_universal_add_adapter.reviewed_source_and_target_identity_disagree",
                "Reviewed source and target identity disagree")
        }
        return plan
    }

    /**
     * Exactly one Add dispatch under the caller's already-attempted ticket.
     * For ordinary Start the rTorrent-native load.start/load.raw_start avoids
     * a second mutation; priority-before-Start necessarily uses stopped load
     * followed by existing priority and Start code, never for an existing hash.
     */
    suspend fun submit(
        ticket: UniversalAddCoordinator.Ticket,
        prioritiesBeforeStart: Boolean = false,
        beforeLoad: suspend () -> Unit = {},
        onVerifiedStoppedBeforeStart: (suspend (String) -> RemotePreStartSetup)? = null
    ): RemoteAddExecution {
        // This entire block is pure local validation. The ticket has been
        // acquired, but no network request or non-idempotent load can have
        // happened yet. Refuse specifically as known-before-wire, so the
        // coordinator may release *only this* attempted ticket. In contrast,
        // all exceptions after load was possibly sent retain its write fence.
        val plan = try {
            planFor(ticket)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw RemotePreWriteRefusal()
        }
        val intent = ticket.intent
        // File priorities need the reviewed metainfo's file layout: a magnet
        // has none before metadata. With or without Start, the job is loaded
        // stopped first and the hook runs only after that is verified.
        if (prioritiesBeforeStart && !(
                intent.source.kind == UniversalAddSource.Kind.TORRENT_METAINFO &&
                onVerifiedStoppedBeforeStart != null))
            throw RemotePreWriteRefusal()
        val bytes = intent.source.metainfoForSubmission()
        // Only exceptions before the final pre-load callback are known safe.
        // RTorrentRemote reports transport failures after dispatch as uncertain.
        var loadEntered = false
        val enterLoad: suspend () -> Unit = {
            beforeLoad()
            loadEntered = true
        }
        suspend fun loadStoppedPreflighted(): RemoteAddOutcome = try {
            if (bytes == null) remote.loadStopped(plan, enterLoad)
            else remote.loadStoppedTorrentBytes(bytes, plan.destination, plan.useRemoteDefault, enterLoad)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (refusal: RemotePreWriteRefusal) {
            throw refusal
        } catch (failure: Exception) {
            if (loadEntered && failure !is RTorrentRequestTooLargeException) throw failure
            throw RemotePreWriteRefusal(needsTracker = failure is RTorrentNeedsTrackerException,
                tooLarge = (failure as? RTorrentRequestTooLargeException)?.message)
        }
        if (intent.startWhenAdded && !prioritiesBeforeStart) {
            val outcome = try {
                if (bytes == null) remote.loadStarted(plan, enterLoad)
                else remote.loadStartedTorrentBytes(bytes, plan.destination, plan.useRemoteDefault, enterLoad)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (refusal: RemotePreWriteRefusal) {
                throw refusal
            } catch (failure: Exception) {
                if (loadEntered && failure !is RTorrentRequestTooLargeException) throw failure
                throw RemotePreWriteRefusal(needsTracker = failure is RTorrentNeedsTrackerException,
                tooLarge = (failure as? RTorrentRequestTooLargeException)?.message)
            }
            return RemoteAddExecution(outcome, null)
        }
        var note: String? = null
        var startAllowed = true
        val result = RemoteAddStarter.run(
            startAfterVerifiedAdd = intent.startWhenAdded,
            add = {
                val added = loadStoppedPreflighted()
                if (prioritiesBeforeStart && added is RemoteAddOutcome.VerifiedStopped) {
                    val setup = requireNotNull(onVerifiedStoppedBeforeStart).invoke(added.hash)
                    note = setup.note
                    startAllowed = setup.startAllowed
                }
                added
            },
            start = { hash -> remote.setStarted(hash, true) },
            startAllowed = { startAllowed }
        )
        return RemoteAddExecution(result, note)
    }

    /**
     * Always reconcile the original frozen Start intent, never the UI's
     * current checkbox or the provisional stopped phase of priority setup.
     * This issues only d.* getters / main inventory, never load.*, d.start or
     * priority mutations. An observed result cannot prove which client wrote
     * an uncertain Add, so the shared coordinator retains its own proof gate.
     */
    suspend fun reconcile(ticket: UniversalAddCoordinator.Ticket): RemoteAddAndStart {
        val plan = planFor(ticket)
        return if (ticket.intent.startWhenAdded) remote.reconcileStartedAdd(plan)
        else RemoteAddAndStart.AddedStopped(remote.reconcileStoppedAdd(plan))
    }

    /**
     * Translate a genuinely verified engine result into Agent 1's existing
     * exact-session observation model. This adds no read or mutation.
     * A successful submitted load is attributable to this reviewed command;
     * a later read-only recovery after timeout proves state but never origin.
     * In particular, do not convert AlreadyPresent, Pending or uncertain
     * outcomes into new-registration evidence.
     */
    suspend fun exactObservation(
        ticket: UniversalAddCoordinator.Ticket,
        verified: RemoteAddAndStart,
        newRegistrationVerified: Boolean,
        observedAtEpochMillis: Long = System.currentTimeMillis()
    ): ExactSessionObservation? {
        val plan = planFor(ticket)
        val started = when (verified) {
            is RemoteAddAndStart.Started -> {
                if (!ticket.intent.startWhenAdded ||
                    !verified.hash.equals(plan.expectedInfoHash, ignoreCase = true)) return null
                true
            }
            is RemoteAddAndStart.AddedStopped -> {
                val stopped = verified.result as? RemoteAddOutcome.VerifiedStopped ?: return null
                if (ticket.intent.startWhenAdded ||
                    !stopped.hash.equals(plan.expectedInfoHash, ignoreCase = true)) return null
                if (plan.useRemoteDefault && plan.destination.isEmpty()) {
                    val fresh = remote.reconcileStoppedAdd(plan)
                        as? RemoteAddOutcome.VerifiedStopped ?: return null
                    if (fresh != stopped) return null
                } else if (stopped.destination != plan.destination) {
                    // A multi-file torrent is stored under the reviewed
                    // parent PLUS the exact torrent-name root. The engine
                    // already verifies this shape before returning
                    // VerifiedStopped; a fresh read-only verification prevents
                    // a fabricated or stale child root from settling Add.
                    val prefix = plan.destination.trimEnd('/') + "/"
                    val child = stopped.destination.takeIf { it.startsWith(prefix) }
                        ?.removePrefix(prefix) ?: return null
                    if (child.isBlank() || child == "." || child == ".." ||
                        child.length > 2048 || child.any { it == '/' || it == '\\' ||
                            it.code < 32 || it.code == 127 }) return null
                    val fresh = remote.reconcileStoppedAdd(plan)
                        as? RemoteAddOutcome.VerifiedStopped ?: return null
                    if (!fresh.hash.equals(plan.expectedInfoHash, ignoreCase = true) ||
                        fresh.destination != stopped.destination) return null
                }
                false
            }
            is RemoteAddAndStart.StartNotVerified -> return null
        }
        return ExactSessionObservation(
            environment = ticket.intent.target.environment,
            infoHash = plan.expectedInfoHash,
            observedAtEpochMillis = observedAtEpochMillis,
            registered = true,
            reviewedPlaceVerified = true,
            started = started,
            newRegistrationVerified = newRegistrationVerified
        )
    }

    /**
     * A weaker, independently guarded exact-job witness when requested Start
     * cannot be verified after a lost acknowledgement. Registration + Place
     * are proved by stable d.hash and strict d.directory/d.is_multi_file;
     * the Start bit remains unknown, and the write's author remains unknown.
     * Only the user's explicit shared-model acknowledgement can release this
     * ticket. Never construct this witness from progress.registered alone.
     */
    suspend fun registeredJobWithUnverifiedStart(
        ticket: UniversalAddCoordinator.Ticket,
        observedAtEpochMillis: Long = System.currentTimeMillis()
    ): ExactSessionObservation? {
        if (!ticket.intent.startWhenAdded) return null
        val plan = planFor(ticket)
        if (!remote.readRegisteredAddAtReviewedPlace(plan)) return null
        return ExactSessionObservation(
            environment = ticket.intent.target.environment,
            infoHash = plan.expectedInfoHash,
            observedAtEpochMillis = observedAtEpochMillis,
            registered = true,
            reviewedPlaceVerified = true,
            started = null,
            newRegistrationVerified = false
        )
    }

    /**
     * An optional exact-job contradiction for the existing Recheck action.
     * Only an authenticated, frozen account/route/hash gets a witness, and
     * a caller-supplied read-start timestamp preserves read acquisition order.
     * Null means no proof, never an invitation to retry a lost load command.
     *
     * Deliberately does not update the coordinator: navigation/shared-model
     * owners decide whether a newer observation may revoke an acknowledgment.
     */
    suspend fun contradictoryExactSession(
        ticket: UniversalAddCoordinator.Ticket,
        observedAtEpochMillis: Long = System.currentTimeMillis()
    ): ExactSessionObservation? {
        val plan = planFor(ticket)
        val contradiction = remote.readExactAddContradiction(plan) ?: return null
        return ExactSessionObservation(
            environment = ticket.intent.target.environment,
            infoHash = plan.expectedInfoHash,
            observedAtEpochMillis = observedAtEpochMillis,
            registered = contradiction == RemoteAddContradiction.WRONG_PLACE,
            reviewedPlaceVerified = false,
            started = null,
            newRegistrationVerified = false
        )
    }

    suspend fun progress(ticket: UniversalAddCoordinator.Ticket): RemoteAddProgress =
        remote.readAddProgress(planFor(ticket))
}

/**
 * The rTorrent executor for the shared [io.github.gamesbyian.chunks.model.UniversalAddLifecycle].
 * It composes the existing [RemoteUniversalAddAdapter] steps exactly as the
 * Add screen did: optional pre-write artwork exclusion, ONE load (stopped
 * first when file choices or Finish in Order must precede Start), and a
 * read-only Place pass after a priority-first Start. It never retries.
 */
internal class RTorrentAddExecutor(
    private val remote: RTorrentRemote,
    private val prioritiesFirst: Boolean,
    private val onVerifiedStoppedBeforeStart: (suspend (String) -> RemotePreStartSetup)?,
    /** Local-only preparation before any RPC; false refuses the Add without a write. */
    private val prepareBeforeWrite: (suspend () -> Boolean)? = null,
    private val clock: () -> Long = System::currentTimeMillis
) : io.github.gamesbyian.chunks.model.UniversalAddExecutor<RTorrentAddExecutor.Result> {
    sealed interface Result {
        /** The local preparation failed; no RPC was sent. */
        data object PreparationRefused : Result
        /** RTorrentRemote proved no load command was sent. */
        data object PreWriteRefused : Result
        /** As [PreWriteRefused], because this rTorrent has no DHT and the source names no tracker. */
        data object NeedsTracker : Result
        /** As [PreWriteRefused], because the .torrent file is larger than this rTorrent accepts. [reason] says both sizes. */
        data class TooLarge(val reason: String) : Result
        data class Executed(
            val result: RemoteAddAndStart,
            val orderNote: String?,
            /** Sampled before the evidence read started, never at completion. */
            val evidenceReadStartedAt: Long
        ) : Result {
            val existingWithoutWrite: Boolean get() =
                result is RemoteAddAndStart.AddedStopped && result.result is RemoteAddOutcome.AlreadyPresent
        }
    }

    private val adapter = RemoteUniversalAddAdapter(remote)

    override suspend fun execute(
        ticket: UniversalAddCoordinator.Ticket,
        boundary: io.github.gamesbyian.chunks.model.UniversalAddWriteBoundary
    ): Result {
        // Record the evidence's acquisition order before any suspend/RPC.
        val submissionReadStartedAt = clock()
        val execution = try {
            adapter.submit(ticket, prioritiesBeforeStart = prioritiesFirst,
                beforeLoad = {
                    // Exact-session duplicate and default-folder checks have passed.
                    // A refused Add cannot change another job's artwork during preflight.
                    if (!ticket.intent.allowArtwork) {
                        val saved = try {
                            prepareBeforeWrite?.invoke() == true
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) { false }
                        if (!saved) throw RemotePreWriteRefusal(artworkPreferenceFailed = true)
                    }
                    boundary.enter()
                },
                onVerifiedStoppedBeforeStart = onVerifiedStoppedBeforeStart)
        } catch (refusal: RemotePreWriteRefusal) {
            return when {
                refusal.artworkPreferenceFailed -> Result.PreparationRefused
                refusal.needsTracker -> Result.NeedsTracker
                refusal.tooLarge != null -> Result.TooLarge(refusal.tooLarge)
                else -> Result.PreWriteRefused
            }
        }
        // A second Start in priority mode verifies active state, but only this
        // read-only pass verifies Place after that second mutation as well.
        return if (prioritiesFirst && execution.result is RemoteAddAndStart.Started) {
            val at = clock()
            Result.Executed(adapter.reconcile(ticket), execution.orderNote, at)
        } else Result.Executed(execution.result, execution.orderNote, submissionReadStartedAt)
    }

    override suspend fun settle(
        ticket: UniversalAddCoordinator.Ticket,
        result: Result
    ): io.github.gamesbyian.chunks.model.UniversalAddSettlement = when (result) {
        Result.PreparationRefused, Result.PreWriteRefused, Result.NeedsTracker, is Result.TooLarge ->
            io.github.gamesbyian.chunks.model.UniversalAddSettlement.KnownNoWrite
        is Result.Executed -> if (result.existingWithoutWrite)
            io.github.gamesbyian.chunks.model.UniversalAddSettlement.KnownNoWrite
        else adapter.exactObservation(ticket, result.result, newRegistrationVerified = true,
            observedAtEpochMillis = result.evidenceReadStartedAt)
            ?.let { io.github.gamesbyian.chunks.model.UniversalAddSettlement.Observed(it) }
            ?: io.github.gamesbyian.chunks.model.UniversalAddSettlement.ReadbackRequired
    }
}

/**
 * rTorrent's read-only [io.github.gamesbyian.chunks.model.UniversalAddObserver],
 * composed of the same exact-hash reads as the Add screen's Recheck, in the
 * same order: full exact-session proof (hash, reviewed Place, requested
 * Start); else, for a requested Start, the guarded registered-at-Place
 * witness; else, only once a job was positively confirmed, the exact
 * contradiction read. Each read is stamped before it starts. It never
 * attributes origin (a lost ACK stays "origin unknown") and never writes.
 */
internal class RTorrentAddObserver(
    private val remote: RTorrentRemote,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The coordinator's current phase, deciding whether a contradiction read applies. */
    private val phase: () -> UniversalAddCoordinator.Phase
) : io.github.gamesbyian.chunks.model.UniversalAddObserver {
    override suspend fun observe(ticket: UniversalAddCoordinator.Ticket): ExactSessionObservation? {
        val adapter = RemoteUniversalAddAdapter(remote)
        return try {
            val readStartedAt = clock()
            val checked = adapter.reconcile(ticket)
            adapter.exactObservation(ticket, checked, newRegistrationVerified = false,
                observedAtEpochMillis = readStartedAt)
                ?: (if (checked is RemoteAddAndStart.StartNotVerified)
                    adapter.registeredJobWithUnverifiedStart(ticket, observedAtEpochMillis = readStartedAt)
                else null)
                ?: if (io.github.gamesbyian.chunks.shouldProbeContradictoryRecheck(phase()))
                    adapter.contradictoryExactSession(ticket, observedAtEpochMillis = clock())
                else null
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
    }
}
