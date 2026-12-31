package io.github.gamesbyian.chunks.model

import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Process-only source selected for a reviewed Add. A URL/document has already
 * passed the existing source-intake and metainfo verification before becoming
 * torrent bytes here. Never serialize this object, its origin, or a raw magnet:
 * private tracker tokens may be present in any of them.
 */
internal class UniversalAddSource private constructor(
    val kind: Kind,
    val expectedInfoHash: String,
    private val magnet: String?,
    private val metainfo: ByteArray?,
    private val originalReference: String?,
    val reviewedIdentity: TorrentIdentity? = null,
    /** Only a proposed pair until the Local engine proves both hashes with metadata. */
    val proposedHybrid: TorrentIdentity? = null,
    /** Explicit network consent for a native stop-on-metadata registration, never payload Start. */
    val stopOnMetadata: Boolean = false
) {
    enum class Kind { MAGNET, TORRENT_METAINFO }

    companion object {
        fun magnet(validatedMagnet: String, expectedInfoHash: String): UniversalAddSource {
            require(validatedMagnet.startsWith("magnet:?", ignoreCase = true))
            val identity = normalHash(expectedInfoHash)
            // The existing MagnetDraftCheck must normalize base32/encoded xt
            // first. Still bind this exact frozen source to the reviewed hash;
            // a mislabeled source could otherwise reconcile the wrong job.
            val btih = validatedMagnet.substringAfter("?").split('&')
                .mapNotNull { part ->
                    val parameter = part.split('=', limit = 2)
                    if (parameter.size == 2 && parameter[0].equals("xt", ignoreCase = true) &&
                        parameter[1].startsWith("urn:btih:", ignoreCase = true))
                        parameter[1].substring("urn:btih:".length).lowercase(Locale.ROOT)
                    else null
                }
            require(btih.size == 1 && btih.single() == identity) {
                tr("model.universal_add_coordinator.the_reviewed_magnet_and_its_expected_hash",
                    "The reviewed magnet and its expected hash disagree")
            }
            return UniversalAddSource(Kind.MAGNET, identity, validatedMagnet, null, null)
        }

        /** The reviewed topics identify the requested registration, never a verified payload definition. */
        fun protocolMagnet(uri: String, topics: TorrentIdentity, stopOnMetadata: Boolean = false): UniversalAddSource {
            val parsed = TorrentMagnetTopics.parse(uri)
            require(topics.v2 != null && parsed.btih == topics.v1 && parsed.btmh == topics.v2)
            return UniversalAddSource(Kind.MAGNET, requireNotNull(topics.v2), uri, null, null, topics, stopOnMetadata = stopOnMetadata)
        }

        fun protocolDefinition(bytes: ByteArray, identity: TorrentIdentity): UniversalAddSource {
            require(bytes.isNotEmpty())
            return UniversalAddSource(Kind.TORRENT_METAINFO, requireNotNull(identity.v2), null,
                bytes.copyOf(), null, identity)
        }

        fun localMagnet(validatedMagnet: String, expectedInfoHash: String): UniversalAddSource {
            val source = magnet(validatedMagnet, expectedInfoHash)
            val topics = TorrentMagnetTopics.parse(validatedMagnet)
            require(topics.btih == source.expectedInfoHash)
            val second = topics.btmh ?: return source
            return UniversalAddSource(Kind.MAGNET, source.expectedInfoHash, validatedMagnet, null, null,
                proposedHybrid = TorrentIdentity(source.expectedInfoHash, second))
        }

        fun metainfo(verifiedBytes: ByteArray, expectedInfoHash: String,
                     originalReference: String? = null, reviewedIdentity: TorrentIdentity? = null): UniversalAddSource {
            require(verifiedBytes.isNotEmpty())
            val expected = normalHash(expectedInfoHash)
            require(reviewedIdentity == null || reviewedIdentity.v2 != null &&
                (reviewedIdentity.v1 ?: reviewedIdentity.v2) == expected)
            return UniversalAddSource(Kind.TORRENT_METAINFO, expected,
                null, verifiedBytes.copyOf(), originalReference, reviewedIdentity)
        }

        private fun normalHash(hash: String): String {
            val canonical = hash.lowercase(Locale.ROOT)
            require(canonical.matches(Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})"))) {
                tr("model.universal_add_coordinator.expected_infohash_must_be_a_valid_v1",
                    "Expected infohash must be a valid v1/v2 hexadecimal identity")
            }
            return canonical
        }
    }

    fun acceptsIdentity(observed: TorrentIdentity?): Boolean =
        (reviewedIdentity ?: proposedHybrid)?.let { it == observed } ?: true

    /** Source bytes/text are exposed only for the already-selected engine adapter. */
    fun magnetForSubmission(): String? = magnet
    fun metainfoForSubmission(): ByteArray? = metainfo?.copyOf()
    fun originalReferenceForReview(): String? = originalReference
    override fun toString(): String = "UniversalAddSource(kind=$kind, private)"
}

/** Exact verified target. Saved/visible/last-browsed environments are not authority. */
internal sealed class UniversalAddTarget {
    abstract val environment: EnvironmentId

    object Local : UniversalAddTarget() {
        override val environment: EnvironmentId = EnvironmentSnapshots.LOCAL
        override fun toString(): String = "Local"
    }

    class AuthenticatedRemoteClient(val accountScope: String) : UniversalAddTarget() {
        override val environment: EnvironmentId =
            requireNotNull(EnvironmentSnapshots.serverIdOfAliasScope(accountScope)) {
                tr("model.universal_add_coordinator.remote_add_requires_the_exact_authenticated_endpoint",
                    "Remote Add requires the exact authenticated endpoint and principal")
            }

        override fun toString(): String = "AuthenticatedRemoteClient(private)"
    }

    /** One exact Transmission/qBittorrent/Deluge client profile (stable identity, never a label). */
    class ProtocolClient(override val environment: EnvironmentId) : UniversalAddTarget() {
        init { require(environment != EnvironmentSnapshots.LOCAL) { tr("model.universal_add_coordinator.a_protocol_client_is_never_the_local",
            "A protocol client is never the local device") } }
        override fun toString(): String = "ProtocolClient(private)"
    }
}

/**
 * Place is a reviewed selection, not a substitute for the engine's writable
 * destination/preflight check. Do not normalize an opaque local Place ID into
 * an rTorrent path or infer a default from a previous account.
 */
internal sealed class UniversalAddPlace {
    class Local(val verifiedPlaceId: String, val relativeSubfolder: String = "") : UniversalAddPlace() {
        init { require(verifiedPlaceId.isNotBlank()) }
        override fun toString(): String = "Local(private)"
    }

    /** Empty means the user selected the native default, whose path requires post-Add observation. */
    class RemoteDefault(val observedDefaultPath: String = "") : UniversalAddPlace() {
        override fun toString(): String = "RemoteDefault(private)"
    }

    class RemoteCustom(val absolutePath: String) : UniversalAddPlace() {
        init { require(absolutePath.startsWith("/") && absolutePath.isNotBlank()) }
        override fun toString(): String = "RemoteCustom(private)"
    }
}

/** One immutable user-reviewed intent, not an executor or persisted job record. */
internal class UniversalAddIntent(
    val source: UniversalAddSource,
    val target: UniversalAddTarget,
    val place: UniversalAddPlace,
    val startWhenAdded: Boolean,
    val allowArtwork: Boolean
) {
    override fun toString(): String =
        "UniversalAddIntent(source=${source.kind}, target=${target.javaClass.simpleName}, private)"
}

/**
 * Shared, single-attempt authorization/fencing model. The existing local and
 * rTorrent executors own actual writes, adapter-specific preflight and
 * proof of registration/Place/Start. Neither a capability probe nor a matching
 * inventory row grants write authorization or retries an ambiguous command.
 *
 * Keep the same instance above navigation while the Activity process lives.
 * Do not restore private sources or an attempted command from SavedState.
 */
internal class UniversalAddCoordinator {
    enum class Phase(val writeUnresolved: Boolean = false) {
        EMPTY, REVIEWED, AUTHORIZED, WRITE_ATTEMPTED(true), READBACK_REQUIRED(true),
        OBSERVED_UNCERTAIN(true), JOB_CONFIRMED_START_UNVERIFIED(true), SESSION_CONFIRMED, VERIFIED;

        /** A prior attempt is still open for explicit acknowledgement or exact readback. */
        val needsResolution: Boolean get() = writeUnresolved || this == SESSION_CONFIRMED
        val retainsAttempt: Boolean get() = needsResolution || this == VERIFIED
    }

    data class ReviewDecision(val accepted: Boolean, val reason: String)

    /**
     * Per-hash readback from an existing engine adapter, including jobs hidden
     * from rTorrent's main view. The adapter must actually verify each flag
     * against the selected session, never deduce it from a guessed catalog row.
     * "New registration" needs positive provenance from that submission;
     * a post-timeout lookup can verify a session without proving who added it.
     *
     * The timestamp must be tied to a trustworthy adapter sampling/generation
     * boundary (for RPC reads, capture before the read starts), not assigned
     * merely when a delayed response is translated into this value. A late
     * completion of an older read can otherwise acquire a deceptively newer
     * timestamp. The coordinator compares trusted timestamps, not RPC order.
     */
    data class ExactSessionObservation(
        val environment: EnvironmentId,
        val infoHash: String,
        val observedAtEpochMillis: Long,
        val registered: Boolean,
        val reviewedPlaceVerified: Boolean,
        val started: Boolean?,
        val newRegistrationVerified: Boolean,
        val verifiedV2Identity: TorrentIdentity? = null,
        val awaitingMetadata: Boolean = false,
        val stoppedMetadataObserved: Boolean = false
    )

    enum class Readback {
        WRONG_TICKET, WRONG_ENVIRONMENT, NEEDS_FRESH_INVENTORY,
        NOT_OBSERVED, OBSERVED_UNVERIFIED, EXACT_SESSION_CONFIRMED, VERIFIED
    }

    /** An opaque reference to one frozen, authorized write. Never log it with private input. */
    class Ticket internal constructor(
        val intent: UniversalAddIntent,
        val submittedAtEpochMillis: Long
    ) {
        // A reported pair is scoped to this registration receipt. It never authorizes file operations.
        internal var stoppedMetadataIdentity: TorrentIdentity? = null
        /** This Add in the command history until its result is confirmed. Never authority for anything. */
        internal var action: TransferActionLog.Pending? = null
        override fun toString(): String = "UniversalAddTicket(private)"
    }

    var phase: Phase = Phase.EMPTY
        private set
    private var reviewed: UniversalAddIntent? = null
    private var currentTicket: Ticket? = null
    // Compare adapter-provided *sampling-order* timestamps, not callback
    // completion order. Late results from older samples cannot rewrite newer
    // accepted evidence when the adapter stamps them before asynchronous reads
    // or uses an independently fenced native sampling generation. This alone
    // cannot detect an older RPC mislabeled with a later completion timestamp.
    // Share one per-ticket watermark across both readback APIs, without IO.
    private var latestAcceptedObservationAtEpochMillis: Long? = null

    private fun isStaleReadback(ticket: Ticket, observedAt: Long): Boolean =
        observedAt < 0 || observedAt < ticket.submittedAtEpochMillis ||
            (latestAcceptedObservationAtEpochMillis?.let { observedAt < it } == true)

    private fun acceptReadbackAt(observedAt: Long) {
        latestAcceptedObservationAtEpochMillis = maxOf(
            latestAcceptedObservationAtEpochMillis ?: observedAt, observedAt)
    }

    /** Read-only process-memory continuity across Add/Transfers/Connections navigation. */
    val retainedReview: UniversalAddIntent? get() = reviewed
    /** A protocol receipt tracks requested topics. A Local proposed pair needs engine confirmation. */
    val receiptIdentity: TorrentIdentity?
        get() = currentTicket?.intent?.source?.let { source ->
            currentTicket?.stoppedMetadataIdentity ?: source.reviewedIdentity ?: source.proposedHybrid?.takeIf {
                phase == Phase.VERIFIED || phase == Phase.SESSION_CONFIRMED
            }
        }

    /** An attempted ticket is retained for read-only recovery, never replayed. */
    val retainedTicket: Ticket? get() = currentTicket

    fun review(
        intent: UniversalAddIntent,
        capabilities: EnvironmentCapabilitySnapshot,
        availability: EnvironmentAvailability
    ): ReviewDecision {
        if (phase.retainsAttempt)
            return ReviewDecision(false, tr("model.universal_add_coordinator.resolve_or_finish_the_previous_exact_add",
                "Resolve or finish the previous exact Add first"))
        if (capabilities.environment != intent.target.environment)
            return ReviewDecision(false, tr("model.universal_add_coordinator.capabilities_belong_to_another_client",
                "Capabilities belong to another client"))
        if ((intent.target is UniversalAddTarget.Local) != (intent.place is UniversalAddPlace.Local))
            return ReviewDecision(false, tr("model.universal_add_coordinator.place_belongs_to_a_different_engine",
                "Place belongs to a different engine"))
        val operation = if (intent.source.kind == UniversalAddSource.Kind.MAGNET)
            EnvironmentOperation.ADD_MAGNET else EnvironmentOperation.ADD_TORRENT_FILE
        val add = capabilities.decide(operation, availability)
        if (!add.allowed) return ReviewDecision(false, add.explanation)
        if (intent.place is UniversalAddPlace.RemoteDefault) {
            val default = capabilities.decide(EnvironmentOperation.SERVER_DEFAULT_ADD_FOLDER, availability)
            if (!default.allowed) return ReviewDecision(false, default.explanation)
        }
        reviewed = intent
        currentTicket = null
        latestAcceptedObservationAtEpochMillis = null
        phase = Phase.REVIEWED // Any revised source/Place/Start invalidates previous approval.
        return ReviewDecision(true, add.explanation)
    }

    /** Call only from the user's explicit confirmation, not during composition or recovery. */
    fun authorizeByUser(): Boolean {
        if (phase != Phase.REVIEWED) return false
        phase = Phase.AUTHORIZED
        return true
    }

    /**
     * Must be called synchronously before entering the engine's suspend/write
     * boundary. One confirmation yields at most one ticket.
     */
    fun beginSubmission(nowEpochMillis: Long): Ticket? {
        if (phase != Phase.AUTHORIZED || nowEpochMillis < 0) return null
        val ticket = Ticket(requireNotNull(reviewed), nowEpochMillis)
        currentTicket = ticket
        latestAcceptedObservationAtEpochMillis = null
        phase = Phase.WRITE_ATTEMPTED
        return ticket
    }

    /** Only a positively established no-write preflight refusal may disarm the latch. */
    fun refusedBeforeAnyWrite(ticket: Ticket): Boolean {
        if (currentTicket !== ticket || phase != Phase.WRITE_ATTEMPTED) return false
        currentTicket = null
        latestAcceptedObservationAtEpochMillis = null
        phase = Phase.REVIEWED
        return true
    }

    /** Timeouts, exceptions and lost ACKs always retain the attempted-write fence. */
    fun requireReadback(ticket: Ticket): Boolean {
        if (currentTicket !== ticket || !phase.writeUnresolved)
            return false
        // A later ambiguous request cannot erase an already positively
        // observed exact hash and Place, or the user's acknowledgment option.
        if (phase != Phase.JOB_CONFIRMED_START_UNVERIFIED) phase = Phase.READBACK_REQUIRED
        return true
    }

    /**
     * Read-only exact-environment/hash reconciliation. Presence alone cannot
     * prove a NEW Add; the existing adapter must separately confirm a new
     * registration, the reviewed Place and (when requested) actual Start.
     * A no-match read never permits a blind second write.
     *
     * Snapshot observedAtEpochMillis must represent the adapter-accepted
     * sample/generation, not an unfenced asynchronous callback completion.
     */
    fun reconcile(
        ticket: Ticket,
        snapshot: EnvironmentTransferSnapshot,
        adapterConfirmedNewAdd: Boolean = false,
        adapterVerifiedPlace: Boolean = false,
        adapterVerifiedStart: Boolean = false
    ): Readback {
        if (currentTicket !== ticket || !phase.retainsAttempt)
            return Readback.WRONG_TICKET
        val intent = ticket.intent
        if (snapshot.environment != intent.target.environment)
            return Readback.WRONG_ENVIRONMENT
        if (phase == Phase.VERIFIED) return Readback.VERIFIED
        // The general remote list can omit exact-session jobs. Local's complete
        // hybrid inventory, however, can contradict a previously observed pair.
        val confirmed = phase == Phase.SESSION_CONFIRMED
        if (confirmed && (intent.target !== UniversalAddTarget.Local || (intent.source.reviewedIdentity == null && intent.source.proposedHybrid == null)))
            return Readback.EXACT_SESSION_CONFIRMED
        if (intent.source.stopOnMetadata || ticket.stoppedMetadataIdentity != null) return Readback.NEEDS_FRESH_INVENTORY
        val observedAt = snapshot.observedAtEpochMillis
        if (!snapshot.canClaimCompleteLiveInventory || observedAt == null ||
            isStaleReadback(ticket, observedAt))
            return Readback.NEEDS_FRESH_INVENTORY
        // A complete inventory is evidence even when the hash is absent.
        // A late older inventory must never overwrite newer exact-session proof.
        acceptReadbackAt(observedAt)
        val match = snapshot.transfers.singleOrNull {
            it.key.infoHash == intent.source.expectedInfoHash &&
                it.key.environment == intent.target.environment
        } ?: run {
            // A complete *newer* exact-environment catalog disproves the
            // previously observed job. Do not leave its old acknowledgment
            // CTA enabled. Incomplete/stale catalogs are filtered above.
            phase = Phase.READBACK_REQUIRED
            return Readback.NOT_OBSERVED
        }
        if (!intent.source.acceptsIdentity(match.key.identity)) {
            phase = Phase.OBSERVED_UNCERTAIN
            return Readback.OBSERVED_UNVERIFIED
        }
        if (confirmed) return Readback.EXACT_SESSION_CONFIRMED
        val startAgrees = if (intent.startWhenAdded)
            adapterVerifiedStart && match.started == true else match.started == false
        if (!adapterConfirmedNewAdd || !adapterVerifiedPlace || !startAgrees) {
            if (adapterVerifiedPlace && !startAgrees) {
                // A fresh full-inventory hash plus independently verified Place
                // proves that a job exists, but does not prove requested Start.
                // Only an explicit user acknowledgment may retire this ticket.
                phase = Phase.JOB_CONFIRMED_START_UNVERIFIED
            } else {
                // A newer read that disproves reviewed Place (or no longer
                // proves the original incomplete Start premise) revokes the
                // earlier positive job/Place acknowledgment eligibility.
                phase = Phase.OBSERVED_UNCERTAIN
            }
            return Readback.OBSERVED_UNVERIFIED
        }
        phase = Phase.VERIFIED
        return Readback.VERIFIED
    }

    /**
     * The same read-only fence for an exact RPC/session getter, where the job
     * can exist outside rTorrent's main list. This never issues a command.
     * A session first observed after a lost ACK is **not** evidence that this
     * Add registered it. It can be acknowledged separately for safe navigation
     * without manufacturing a successful NEW Add attribution.
     *
     * A trustworthy per-read sampling timestamp is required, not an arbitrary
     * wall-clock instant assigned after a stale asynchronous RPC returns.
     */
    fun reconcileExactSession(ticket: Ticket, observation: ExactSessionObservation): Readback {
        if (currentTicket !== ticket || !phase.retainsAttempt)
            return Readback.WRONG_TICKET
        if (observation.environment != ticket.intent.target.environment)
            return Readback.WRONG_ENVIRONMENT
        if (phase == Phase.VERIFIED) return Readback.VERIFIED
        fun matchesRegistration(): Boolean {
            val source = ticket.intent.source
            val seen = observation.verifiedV2Identity
            // A stopped Add may resolve from qBittorrent's metadata cache. Only an explicit
            // session check can bind that second topic, without attributing the registration.
            if (!source.stopOnMetadata) {
                if (ticket.stoppedMetadataIdentity == null && source.acceptsIdentity(seen)) return true
                if (ticket.intent.target !is UniversalAddTarget.ProtocolClient || source.kind != UniversalAddSource.Kind.MAGNET ||
                    source.reviewedIdentity?.v1 != null || seen?.v1 == null || observation.newRegistrationVerified ||
                    ticket.intent.startWhenAdded) return false
            }
            if (!observation.stoppedMetadataObserved || seen == null || observation.started != false) return false
            val requested = source.reviewedIdentity ?: return false
            val pinned = ticket.stoppedMetadataIdentity
            return if (pinned != null) seen == pinned
                else requested.v2 == seen.v2 && (requested.v1 == null || requested.v1 == seen.v1)
        }
        fun pinMetadata() {
            if (ticket.intent.source.stopOnMetadata || !ticket.intent.source.acceptsIdentity(observation.verifiedV2Identity))
                ticket.stoppedMetadataIdentity = observation.verifiedV2Identity
        }
        if (phase == Phase.SESSION_CONFIRMED) {
            // Exact-session confirmation is eligible for explicit user
            // acknowledgment, but a newer *exact* observation may contradict
            // it before that acknowledgment. Unlike a general rTorrent main
            // catalog, this getter can authoritatively observe hidden jobs.
            // Wrong principal (above), hash and stale reads cannot revoke it.
            if (isStaleReadback(ticket, observation.observedAtEpochMillis))
                return Readback.NEEDS_FRESH_INVENTORY
            if (!observation.infoHash.equals(ticket.intent.source.expectedInfoHash, ignoreCase = true))
                return Readback.NOT_OBSERVED
            acceptReadbackAt(observation.observedAtEpochMillis)
            if (!observation.registered) {
                phase = Phase.READBACK_REQUIRED
                return Readback.NOT_OBSERVED
            }
            if (!matchesRegistration() ||
                !observation.reviewedPlaceVerified) {
                phase = Phase.OBSERVED_UNCERTAIN
                return Readback.OBSERVED_UNVERIFIED
            }
            // A new concrete Start mismatch revokes the *full-intent*
            // confirmation. An unknown Start bit does not contradict the
            // previous positive exact-job/Place/Start observation.
            if (observation.started != null &&
                observation.started != ticket.intent.startWhenAdded) {
                phase = Phase.JOB_CONFIRMED_START_UNVERIFIED
                return Readback.OBSERVED_UNVERIFIED
            }
            pinMetadata()
            return Readback.EXACT_SESSION_CONFIRMED
        }
        if (isStaleReadback(ticket, observation.observedAtEpochMillis))
            return Readback.NEEDS_FRESH_INVENTORY
        val expected = ticket.intent.source.expectedInfoHash
        if (!observation.infoHash.equals(expected, ignoreCase = true))
            return Readback.NOT_OBSERVED
        // A valid exact-hash observation includes an authoritative negative
        // when the job is not registered. Do not accept unrelated hash probes.
        acceptReadbackAt(observation.observedAtEpochMillis)
        if (!observation.registered) {
            // The exact hash was queried in the intended account, after
            // the last accepted sample. A genuine negative supersedes a
            // previously seen registration; only fresh positive proof may
            // restore its acknowledgement CTA.
            phase = Phase.READBACK_REQUIRED
            return Readback.NOT_OBSERVED
        }
        if (ticket.intent.target === UniversalAddTarget.Local && ticket.intent.source.proposedHybrid != null &&
            observation.awaitingMetadata && observation.verifiedV2Identity == null &&
            observation.newRegistrationVerified && observation.reviewedPlaceVerified) {
            // The user can acknowledge the returned registration, never the proposed
            // pair or payload Start. A lost reply has no such generation receipt.
            phase = Phase.JOB_CONFIRMED_START_UNVERIFIED
            return Readback.OBSERVED_UNVERIFIED
        }
        if (!matchesRegistration()) {
            phase = Phase.OBSERVED_UNCERTAIN
            return Readback.OBSERVED_UNVERIFIED
        }
        val startMatches = if (ticket.intent.startWhenAdded)
            observation.started == true else observation.started == false
        if (!observation.reviewedPlaceVerified || !startMatches) {
            if (observation.reviewedPlaceVerified && !startMatches) {
                // This includes a local magnet registered in metadata-only
                // mode while its deferred payload Start cannot yet be proved.
                // The existing job may be acknowledged, never auto-started.
                phase = Phase.JOB_CONFIRMED_START_UNVERIFIED
            } else {
                // A newer registered hash with a disproved Place is not a
                // currently confirmed job at the reviewed destination.
                phase = Phase.OBSERVED_UNCERTAIN
            }
            return Readback.OBSERVED_UNVERIFIED
        }
        pinMetadata()
        if (!observation.newRegistrationVerified) {
            phase = Phase.SESSION_CONFIRMED
            return Readback.EXACT_SESSION_CONFIRMED
        }
        phase = Phase.VERIFIED
        return Readback.VERIFIED
    }

    /**
     * Release an exact observed job with an unverified requested Start only
     * after the person explicitly acknowledges the incomplete result.
     *
     * A registered magnet may wait indefinitely for metadata/peers before its
     * deferred payload Start can be checked. Do not block all future Adds,
     * silently claim Start, or repeat the non-idempotent native/RPC load.
     * Wrong hash/account or stale/incomplete reads cannot grant this phase.
     * A newer authoritative negative hash/registration or contradicted Place
     * revokes earlier eligibility; a later positive exact read may restore it.
     * Fresh Start proof may instead upgrade to VERIFIED or SESSION_CONFIRMED.
     */
    fun acknowledgeObservedJob(): Boolean {
        if (phase != Phase.JOB_CONFIRMED_START_UNVERIFIED) return false
        reviewed = null
        currentTicket = null
        latestAcceptedObservationAtEpochMillis = null
        phase = Phase.EMPTY
        return true
    }

    /**
     * The person can deliberately end recovery after exact-session proof.
     * This does not say the previous Add succeeded, and cannot replay it.
     * The existing adapter's duplicate check still applies to a future Add.
     */
    fun acknowledgeExactSession(): Boolean {
        if (phase != Phase.SESSION_CONFIRMED) return false
        reviewed = null
        currentTicket = null
        latestAcceptedObservationAtEpochMillis = null
        phase = Phase.EMPTY
        return true
    }

    /** A positively verified result needs an explicit next-draft action. */
    fun finishVerified(): Boolean {
        if (phase != Phase.VERIFIED) return false
        reviewed = null
        currentTicket = null
        latestAcceptedObservationAtEpochMillis = null
        phase = Phase.EMPTY
        return true
    }
}
