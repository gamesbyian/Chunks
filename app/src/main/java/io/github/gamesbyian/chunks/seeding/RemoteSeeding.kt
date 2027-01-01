package io.github.gamesbyian.chunks.seeding

import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.BackgroundFaults
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionRule
import android.content.Context
import io.github.gamesbyian.chunks.ProtocolOperationKind
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.ProtocolOperationReceipts
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One authenticated rTorrent account as a [SeedingController.EnginePort], so
 * remote Smart Seeding shares Local's rules, snapshots and at-most-once Stop
 * journal instead of a second engine (SMART-SEEDING-RULES).
 *
 * Capability boundaries, from the live primary-account getter matrix (run
 * 44481003865) and rTorrent semantics:
 * - ratio comes from `d.up.total` / `d.down.total`; a zero denominator cannot
 *   be judged;
 * - there is no accumulated seeding-time counter (`d.timestamp.finished` is
 *   the completion instant), so time conditions are never judged here;
 * - there is no per-transfer upload cap (only shared throttle groups), so a
 *   rule's cap is reported as not applied, never emulated;
 * - a private transfer's tracker URLs are never read (they carry passkeys):
 *   it can only take the server default, never a tracker-domain rule;
 * - Stop is the existing exact-hash `setStarted(false)` with verified readback.
 *
 * Only transfers in the client's main view are considered.
 */
internal class RTorrentSeedingPort(
    private val remote: RTorrentRemote,
    /** True on the activation tick: every current transfer predates it and stays unmanaged. */
    private val activationBaseline: Boolean,
    private val ownerCurrent: () -> Boolean = { true },
    private val nowMs: () -> Long = System::currentTimeMillis
) : StopTrackingPort {
    override fun mayMutate() = ownerCurrent()
    override suspend fun supportsPerTransferUploadCap(): Boolean = false

    override suspend fun transfers(): List<SeedingController.Facts> {
        val at = if (activationBaseline) 0L else nowMs()
        return remote.listTransfers().map { SeedingController.Facts(it.hash.lowercase(), at, null, null) }
    }

    override suspend fun details(facts: SeedingController.Facts): SeedingController.Facts {
        // A magnet's meta download reports public with only its hint trackers: not judged yet.
        if (remote.readMetadataPending(facts.infoHash) == true) return facts
        return when (val trackers = remote.readPublicTrackers(facts.infoHash)) {
            RTorrentRemote.PublicTrackers.Private -> facts.copy(isPrivate = true, trackerUrls =
                remote.readPrivateTrackerHosts(facts.infoHash)?.let(::hostOnlyTrackers) ?: emptyList())
            is RTorrentRemote.PublicTrackers.Urls -> facts.copy(trackerUrls = trackers.urls, isPrivate = false)
        }
    }

    override suspend fun observe(infoHash: String): SeedingObservation? {
        if (remote.readMetadataPending(infoHash) == true) return null
        val e = remote.readSeedingEvidence(infoHash)
        val up = e.uploadedBytes ?: return null
        val down = e.downloadedBytes ?: return null
        val complete = e.complete ?: return null
        val active = e.active ?: return null
        return SeedingObservation(up, down, seedingSeconds = null, seeding = complete && active)
    }

    override suspend fun uploadLimit(infoHash: String): Int? = null
    override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?): Boolean = false

    /** Whether this tick sent (or may have sent) a Stop: the caller must then refresh before other writes. */
    override var stopAttempted = false
        private set

    override suspend fun pause(infoHash: String): Boolean {
        stopAttempted = true
        return withContext(RemoteWriteOwnerFence(ownerCurrent) + TransferActionRule(TransferActionOrigin.SEEDING)) {
            if (!ownerCurrent()) return@withContext false
            remote.setStarted(infoHash, desiredStarted = false) == LifecycleOutcome.Verified(false)
        }
    }
}

/** A port that records whether a tick sent (or may have sent) a Stop. */
internal interface StopTrackingPort : SeedingController.EnginePort {
    val stopAttempted: Boolean
}

/**
 * One Transmission / qBittorrent / Deluge profile as a [SeedingController.EnginePort],
 * from the client's own counters ([io.github.gamesbyian.chunks.rpc.TorrentClient.seedingFacts]).
 * Unlike rTorrent these clients report accumulated seeding time, so time limits
 * are judged. A rule's upload cap uses the client's own per-transfer limit
 * (never a shared throttle), written once and confirmed by an independent
 * read; a cap the client cannot store exactly is not applied. Stop is the shared verified
 * [io.github.gamesbyian.chunks.rpc.ClientOperations.setStarted].
 */
internal class ProtocolSeedingPort(
    private val operations: io.github.gamesbyian.chunks.rpc.ClientOperations,
    private val activationBaseline: Boolean,
    private val inventory: List<ClientTorrent>? = null,
    private val ownerCurrent: () -> Boolean = { true },
    private val reservePolicy: ((String) -> AutoCloseable?)? = null,
    private val environment: String? = null,
    private val nowMs: () -> Long = System::currentTimeMillis
) : StopTrackingPort {
    override fun mayMutate() = ownerCurrent()

    override suspend fun withPolicyAccess(infoHash: String, work: suspend () -> Unit) {
        val reserve = reservePolicy
        if (reserve == null) work() else reserve(infoHash)?.use { work() }
    }

    // The client's own per-transfer cap step, read once per tick; null = no per-transfer cap.
    private var capStepChecked = false
    private var capStep: Long? = null
    private suspend fun capStep(): Long? {
        if (!capStepChecked) {
            capStep = readCapOrNull { operations.client.uploadCapStepBytes() }
            capStepChecked = true
        }
        return capStep
    }
    override suspend fun supportsPerTransferUploadCap(): Boolean = capStep() != null
    override suspend fun uploadCapRepresentable(bytesPerSecond: Long): Boolean =
        capStep()?.let { bytesPerSecond > 0 && bytesPerSecond % it == 0L } == true
    override var stopAttempted = false
        private set

    override suspend fun transfers(): List<SeedingController.Facts> {
        val at = if (activationBaseline) 0L else nowMs()
        if (!ownerCurrent()) return emptyList()
        val jobs = inventory ?: operations.client.torrents()
        full.clear()
        // The activation baseline lists v1 jobs; v2 and hybrid jobs have their own, below.
        if (!activationBaseline && !fullHeld) fullJobs(jobs).forEach { full[it.receiptHash] = it }
        return jobs.filter { it.reportedBep52 == null }.map { SeedingController.Facts(it.hash.lowercase(), at, null, null) } +
            full.keys.map { SeedingController.Facts(it, at, null, null) }
    }

    /** v2 and hybrid jobs by complete identity; only the qBittorrent builds whose Stop and limit are qualified. */
    private val full = LinkedHashMap<String, QBittorrentReportedIdentity>()
    private var fullHeld = false

    private suspend fun fullJobs(jobs: List<ClientTorrent>): List<QBittorrentReportedIdentity> {
        if (operations.client !is QBittorrentClient) return emptyList()
        if (jobs.none { it.reportedBep52 != null }) return emptyList()
        return if (operations.session().version in QBittorrentClient.fullIdentityVersions) jobs.mapNotNull { it.reportedBep52 }
        else emptyList()
    }

    /** The current complete identities, or null when this client cannot list them for management. */
    suspend fun fullRoster(): List<String>? {
        if (operations.client !is QBittorrentClient || !ownerCurrent()) return null
        return fullJobs(inventory ?: operations.client.torrents()).map { it.receiptHash }
    }

    fun holdFull() { fullHeld = true }

    /**
     * A v2 magnet's rule was chosen before its metadata could show the v1 topic of a hybrid. The same v2 topic
     * then carries that explicit choice to the complete identity; no other record moves.
     */
    fun assignments(store: SeedingController.AssignmentStore) = object : SeedingController.AssignmentStore by store {
        override fun get(infoHash: String): SeedingController.Assignment? {
            val saved = store.get(infoHash)
            if (saved != null && saved != SeedingController.Assignment(null, null, null)) return saved
            val topic = full[infoHash]?.identity?.takeIf { it.v1 != null }?.v2 ?: return saved
            val chosen = store.get(topic)?.takeIf {
                it.source == SeedingResolution.Source.OVERRIDE && it.stopAttemptedReason == null &&
                    it.stoppedByRule == null && !it.capPending
            } ?: return saved
            return if (store.replace(infoHash, saved, chosen)) chosen else saved
        }
        override fun replace(infoHash: String, expected: SeedingController.Assignment?, next: SeedingController.Assignment) =
            store.replace(infoHash, expected, next)
    }

    private val qbittorrent get() = operations.client as QBittorrentClient

    private suspend fun facts(infoHash: String) = full[infoHash]?.let { qbittorrent.reportedSeedingFacts(it) }
        ?: if (full.containsKey(infoHash)) null else operations.client.seedingFacts(infoHash)

    override suspend fun details(facts: SeedingController.Facts): SeedingController.Facts {
        val seen = facts(facts.infoHash) ?: return facts
        // No metadata yet: the private flag and trackers are not the torrent's own. Left unknown, so
        // nothing is frozen until real metadata arrives.
        if (seen.hash != facts.infoHash || seen.metadataPending != false) return facts
        // Public: the client's tracker URLs. Private: host names only (D-REMOTE-PRIVATE-TRACKER-HOSTS-
        // 20261203), so domain rules can match as on This device. Unknown: no tracker, the default.
        val urls = when (seen.isPrivate) {
            false -> seen.publicTrackerUrls
            true -> seen.privateTrackerHosts?.let(::hostOnlyTrackers)
            null -> null
        } ?: emptyList()
        return facts.copy(trackerUrls = urls, isPrivate = seen.isPrivate ?: true)
    }

    // Recheck only when a different cap would be written. A new magnet for a previously
    // managed hash must not inherit a write while it is still resolving its metadata.
    override suspend fun readyForCapWrite(infoHash: String): Boolean {
        if (!ownerCurrent()) return false
        val seen = facts(infoHash) ?: return false
        return seen.hash == infoHash && seen.metadataPending == false && ownerCurrent()
    }

    override suspend fun observe(infoHash: String): SeedingObservation? {
        val seen = facts(infoHash) ?: return null
        if (seen.hash != infoHash || seen.metadataPending != false) return null
        return SeedingObservation(seen.uploadedBytes ?: return null,
            seen.downloadedBytes ?: return null,
            seedingSeconds = seen.seedingSeconds, seeding = seen.seeding ?: return null)
    }

    /** Independent readback of the exact transfer's own cap; null when unreadable or out of range. */
    override suspend fun uploadLimit(infoHash: String): Int? =
        readCapOrNull { readCap(infoHash) }?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()

    /**
     * ONE write of this transfer's own cap, confirmed only by a separate read
     * returning exactly [bytesPerSecond]. Clearing a cap is never managed.
     * A sent write (even unconfirmed) needs a refresh before other changes.
     */
    override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?): Boolean {
        val bytes = bytesPerSecond ?: return false
        if (!uploadCapRepresentable(bytes)) return false
        stopAttempted = true
        return withContext(RemoteWriteOwnerFence(ownerCurrent) + TransferActionRule(TransferActionOrigin.SEEDING)) {
            if (!ownerCurrent()) return@withContext false
            TransferActionLog.remote(environment, infoHash, TransferActionKind.LIMIT,
                { if (it) TransferActionResult.VERIFIED else TransferActionResult.UNCERTAIN }) { beforeWrite ->
                try {
                    val job = full[infoHash]
                    if (job == null) {
                        beforeWrite()
                        operations.client.setUploadCapBytesPerSecond(infoHash, bytes)
                    } else withContext(io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary {
                        if (!ownerCurrent()) throw io.github.gamesbyian.chunks.rpc.ClientRefusedException(tr("common.session_changed",
                            "Session changed"))
                        beforeWrite()
                    }) { qbittorrent.reviewReportedCap(job)?.apply(bytes) }
                    readCapOrNull { readCap(infoHash) } == bytes
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { false }
            }
        }
    }

    private suspend fun readCap(infoHash: String): Long? = full[infoHash]?.let { qbittorrent.reportedUploadCap(it) }
        ?: if (full.containsKey(infoHash)) null else operations.client.uploadCapBytesPerSecond(infoHash)

    // A failed read can be unknown. Cancellation is a control-flow signal,
    // not an unsupported cap or authority to continue the tick.
    private suspend fun <T> readCapOrNull(read: suspend () -> T): T? = try {
        read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    override suspend fun pause(infoHash: String): Boolean {
        stopAttempted = true
        return withContext(RemoteWriteOwnerFence(ownerCurrent)) {
            if (!ownerCurrent()) return@withContext false
            io.github.gamesbyian.chunks.rpc.recordedRule(environment, infoHash, TransferActionKind.STOP,
                TransferActionOrigin.SEEDING) {
                    val job = full[infoHash]
                    if (job == null) operations.setStarted(infoHash, false)
                    else withContext(io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary {
                        if (!ownerCurrent()) throw io.github.gamesbyian.chunks.rpc.ClientRefusedException(tr("common.session_changed",
                            "Session changed"))
                    }) { qbittorrent.setReportedStarted(job, false) }
                } is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified
        }
    }
}

/**
 * Remote Smart Seeding for one exact authenticated rTorrent account, while
 * Chunks is open and connected. Off unless the person explicitly enables it
 * for that server; nothing runs (not even a read) otherwise.
 */
internal object RemoteSeeding {
    /** The seeding-rule environment ID of the exact account behind [remote]. */
    fun environmentOf(remote: RTorrentRemote): String? =
        EnvironmentSnapshots.serverIdOfAliasScope(remote.addAccountScope())?.let { "remote:" + it.value }

    /** Per-account opt-in, default off; stored per exact environment ID only. */
    class EnforcementSwitch(context: Context) {
        private val prefs = context.applicationContext
            .getSharedPreferences("chunks_remote_seeding_enforcement", Context.MODE_PRIVATE)
        fun enabled(environment: String): Boolean = enabledKey(key(environment))
        fun currentPreference(environment: String): () -> Boolean {
            val preference = key(environment)
            return { enabledKey(preference) }
        }
        private fun enabledKey(preference: String): Boolean =
            runCatching { prefs.getBoolean(preference, false) }.getOrDefault(false)
        fun set(environment: String, on: Boolean): Boolean =
            runCatching { prefs.edit().putBoolean(key(environment), on).commit() }.getOrDefault(false)
        /** A new grant cannot manage jobs that arrived while enforcement was off. */
        fun ariaActivation(authority: String): String? = try {
            prefs.getString("aria:" + key(authority), null)?.takeIf { java.util.UUID.fromString(it).toString() == it }
        } catch (_: RuntimeException) { null }

        fun setAriaCaps(authority: String, on: Boolean): Boolean = try {
            val key = "aria:" + key(authority)
            val edit = prefs.edit()
            if (on) edit.putString(key, java.util.UUID.randomUUID().toString()) else edit.remove(key)
            edit.commit().also { saved -> if (!saved && on) prefs.edit().remove(key).apply() }
        } catch (_: RuntimeException) { false }

        private fun key(environment: String) = "on:" + PreferencesAssignmentStore.digest(environment)
    }

    enum class Tick {
        /** Disabled, unknown account or unreadable rules: nothing was read or sent. */
        NOT_RUN,
        /** Rules were evaluated; no Stop was sent. */
        NO_WRITE,
        /** A Stop was sent (verified or not): refresh before any other server change. */
        STOP_ATTEMPTED
    }

    /** Cheap gate check before taking the server mutation gate: no RPC. */
    fun enabledFor(context: Context, remote: RTorrentRemote): Boolean =
        environmentOf(remote)?.let { EnforcementSwitch(context).enabled(it) } == true

    /** One controller step for [remote]. Call off main, holding the server's mutation gate. */
    suspend fun tick(
        context: Context,
        remote: RTorrentRemote,
        nowMs: Long = System.currentTimeMillis(),
        ownerCurrent: () -> Boolean = { true }
    ): Tick {
        val environment = environmentOf(remote) ?: return Tick.NOT_RUN
        return run(context, environment, nowMs) { baseline, enabled ->
            RTorrentSeedingPort(remote, baseline, { ownerCurrent() && enabled() }) { nowMs }
        }
    }

    /** The seeding-rule environment ID of a Transmission/qBittorrent/Deluge profile. */
    fun protocolEnvironment(profileId: String): String = "remote:$profileId"

    /** One controller step for a protocol profile. Call off main, serialized with its other changes. */
    suspend fun tickProtocol(
        context: Context, profileId: String,
        operations: io.github.gamesbyian.chunks.rpc.ClientOperations,
        nowMs: Long = System.currentTimeMillis(),
        inventory: List<ClientTorrent>? = null,
        ownerCurrent: () -> Boolean = { true },
        receipts: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner
    ): Tick = run(context, protocolEnvironment(profileId), nowMs) { baseline, enabled ->
        ProtocolSeedingPort(operations, baseline, inventory, { ownerCurrent() && enabled() },
            reservePolicy = { hash -> receipts.reservePolicy(profileId, hash, ProtocolOperationKind.SMART_SEEDING) },
            environment = profileId
        ) { nowMs }
    }

    suspend fun tickAria2(
        context: Context, profileId: String, authority: String, activation: String,
        read: io.github.gamesbyian.chunks.rpc.Aria2Rpc.RuleCaps,
        ownerCurrent: () -> Boolean, receipts: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner
    ): Tick {
        val now = System.currentTimeMillis()
        val switch = EnforcementSwitch(context)
        val scope = "$authority:$activation:${read.policyScope(profileId)}"
        return run(context, protocolEnvironment(profileId), now, scope,
            enabled = { switch.ariaActivation(authority) == activation }) { _, enabled ->
            Aria2SeedingPort(read, now, { ownerCurrent() && enabled() },
                SeedingAddChoice.nativeStore(context, profileId), environment = profileId) { hash ->
                receipts.reservePolicy(profileId, hash, ProtocolOperationKind.SMART_SEEDING)
            }
        }
    }

    private suspend fun run(context: Context, environment: String, nowMs: Long,
                    assignmentScope: String = environment,
                    enabled: () -> Boolean = EnforcementSwitch(context).currentPreference(environment),
                    port: (activationBaseline: Boolean, enabled: () -> Boolean) -> StopTrackingPort): Tick {
        if (!enabled()) return Tick.NOT_RUN
        val snapshot = SeedingRuleStore(context).load()
        if (snapshot.unreadable) return Tick.NOT_RUN
        val store = PreferencesAssignmentStore(context, assignmentScope)
        val needsBaseline = !store.remoteBaselineComplete()
        val engine = port(needsBaseline, enabled)
        try {
            if (needsBaseline) {
                if (!engine.mayMutate()) return Tick.NOT_RUN
                val roster = engine.transfers().map { it.infoHash }
                if (!store.establishRemoteBaseline(nowMs, roster, engine::mayMutate)) return Tick.NOT_RUN
                return Tick.NO_WRITE
            }
            // Until this account's v2 and hybrid jobs have been recorded once, none of them is managed.
            if (engine is ProtocolSeedingPort && !store.fullBaselineComplete()) engine.fullRoster()?.let {
                if (engine.mayMutate()) store.establishFullBaseline(it, engine::mayMutate)
                engine.holdFull()
            }
            SeedingController(engine, when (engine) {
                is Aria2SeedingPort -> engine.assignments(store)
                is ProtocolSeedingPort -> engine.assignments(store)
                else -> store
            })
                .tick(environment, snapshot.rules, if (engine is Aria2SeedingPort) SeedingPolicy()
                    else snapshot.defaults[environment] ?: SeedingPolicy(), nowMs)
        } catch (cancel: CancellationException) {
            // The scheduler must abandon the rest of this profile tick, including
            // Finish in Order. Durable Stop attempt markers remain in the store.
            throw cancel
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_SEEDING, failure)
            // A read fault ends this tick; a fault after a Stop still needs a refresh.
            if (!engine.stopAttempted) return Tick.NO_WRITE
        }
        return if (engine.stopAttempted) Tick.STOP_ATTEMPTED else Tick.NO_WRITE
    }
}

/**
 * A private transfer's tracker hosts in the form the rule engine reads (`TrackerHosts.host`
 * returns exactly the host back). No path, query or passkey: those were never kept.
 */
internal fun hostOnlyTrackers(hosts: List<String>): List<String> = hosts.map { "https://$it/" }
