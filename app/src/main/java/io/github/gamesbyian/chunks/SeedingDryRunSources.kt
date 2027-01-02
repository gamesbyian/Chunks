package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.seedingFacts
import io.github.gamesbyian.chunks.engine.seedingFactsBestEffort
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.seeding.hostOnlyTrackers
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.seeding.PreferencesAssignmentStore
import io.github.gamesbyian.chunks.seeding.ProtocolSeedingPort
import io.github.gamesbyian.chunks.seeding.RTorrentSeedingPort
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingLastKnown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal val CombinedReadOnlyProtocolProfile.rulePreviewOnly: Boolean
    get() = backend == RemoteBackendKind.ARIA2 || backend == RemoteBackendKind.BIGLYBT

/** Use only registrations corroborated by the same fresh, admitted inventory. */
internal fun previewRuleSnapshot(
    profile: CombinedReadOnlyProtocolProfile, read: CombinedReadOnlyProtocolReceipt, now: Long
): SeedingDryRunSnapshot {
    val inventory = CombinedReadOnlyProtocolAdmission.accept(profile, read, now)
    val rows = when (profile.backend) {
        RemoteBackendKind.ARIA2 -> {
            require(read.biglyReports == null)
            requireNotNull(read.ariaRegistration).snapshot.torrents.map {
                SeedingController.Facts(it.infoHash, 0L, it.ruleHosts?.let(::hostOnlyTrackers), null)
            }
        }
        RemoteBackendKind.BIGLYBT -> {
            require(read.ariaRegistration == null)
            requireNotNull(read.biglyReports).snapshot.jobs.map {
                // The catalog accepts only explicitly public v1 jobs with corroborated topics.
                SeedingController.Facts(requireNotNull(it.catalogIdentity?.v1), 0L,
                    it.ruleHosts?.let(::hostOnlyTrackers), false)
            }
        }
        else -> error(tr("seeding_dry_run_sources.not_a_preview_client", "Not a preview client"))
    }
    val keys = inventory.transfers.map { it.key.infoHash }
    require(rows.size == keys.size && keys.distinct().size == keys.size &&
        rows.map { it.infoHash }.toSet() == keys.toSet())
    // No assignment or activation baseline. addedAtMs is unused in the dry run.
    return SeedingDryRunSnapshot(rows.take(LiveSeedingDryRunSource.MAX_TRANSFERS), rows.size) { null }
}

/** One environment's current transfers and frozen assignments, read together for a dry run. */
internal class SeedingDryRunSnapshot(
    /** Transfers with the facts Smart Seeding itself would evaluate (unknown stays null). */
    val transfers: List<SeedingController.Facts>,
    /** How many transfers the client listed; more than were checked when the bound applied. */
    val listed: Int = transfers.size,
    /** Transfers whose tracker details could not be read; they are left out, not guessed. */
    val unreadable: Int = 0,
    /**
     * This exact environment's own assignment store, only where Smart Seeding is enforced there
     * (always on This device; on a remote client only with "Apply while Chunks is open" on and its
     * baseline recorded). Null: limits cannot be applied to existing transfers here.
     */
    val applyStore: SeedingController.AssignmentStore? = null,
    val assignment: (String) -> SeedingController.Assignment?
)

internal sealed interface SeedingDryRunRead {
    class Ready(val snapshot: SeedingDryRunSnapshot) : SeedingDryRunRead
    /** Nothing was read (or the result was discarded); [message] says why in plain words. */
    class Unavailable(val message: String) : SeedingDryRunRead
}

/** Which environments' current transfers can be read now, and the read itself. */
internal interface SeedingDryRunSource {
    /** Cheap and pure: no I/O. */
    fun checkable(environment: String): Boolean
    suspend fun read(environment: String): SeedingDryRunRead
    /**
     * Chunks' own last record of [ruleId] on [environment], without contacting the client. Null:
     * not available here.
     */
    suspend fun lastKnown(environment: String, ruleId: String): SeedingLastKnown? = null
}

/**
 * The real readers. Every read is explicit, off the main thread, bounded to [MAX_TRANSFERS]
 * per-transfer detail reads, cancellable between transfers and read-only: the seeding ports are
 * used only for their list and detail reads, never for a cap, Pause or baseline write. A client
 * whose transfers are privacy-locked is not read.
 */
internal class LiveSeedingDryRunSource(
    private val context: Context,
    /** The connected rTorrent account, if any, with a check that it is still the same session. */
    private val rtorrent: RTorrentRemote?,
    private val rtorrentAliasScope: String,
    private val rtorrentStillCurrent: () -> Boolean,
    private val protocolProfiles: List<CombinedReadOnlyProtocolProfile>
) : SeedingDryRunSource {
    companion object {
        const val MAX_TRANSFERS = 300
        private val CHANGED: String get() = tr("seeding_dry_run_sources.the_connection_changed_while_checking_nothing_was",
            "The connection changed while checking. Nothing was changed; check again.")
        private val LOCKED: String get() = tr("seeding_dry_run_sources.this_clients_transfers_are_locked_unlock_them",
            "This client's transfers are locked. Unlock them in Transfers, then check again.")
        private val FAILED: String get() = tr("seeding_dry_run_sources.current_transfers_couldnt_be_read_nothing_was",
            "Current transfers couldn't be read. Nothing was changed.")

        /**
         * List, then read details for at most [MAX_TRANSFERS] transfers whose trackers are not
         * yet known. A failed detail read is counted as unreadable, never guessed.
         */
        internal suspend fun collect(
            port: SeedingController.EnginePort, stillCurrent: () -> Boolean,
            assignment: (String) -> SeedingController.Assignment?
        ): SeedingDryRunSnapshot? {
            val listed = port.transfers()
            val checked = mutableListOf<SeedingController.Facts>()
            var unreadable = 0
            for (facts in listed.take(MAX_TRANSFERS)) {
                currentCoroutineContext().ensureActive()
                if (!stillCurrent()) return null
                if (facts.trackerUrls != null) { checked += facts; continue }
                val described = try { port.details(facts) } catch (e: CancellationException) { throw e
                } catch (_: Exception) { null }
                if (described == null) unreadable++ else checked += described
            }
            if (!stillCurrent()) return null
            return SeedingDryRunSnapshot(checked, listed.size, unreadable, assignment = assignment)
        }

        private fun frozen(context: Context, environment: String?, hashes: List<String>):
            (String) -> SeedingController.Assignment? {
            val store = PreferencesAssignmentStore(context, environment)
            val map = hashes.associateWith { store.get(it) }
            return { map[it] }
        }
    }

    private val rtorrentEnvironment = rtorrent?.let { RemoteSeeding.environmentOf(it) }

    override fun checkable(environment: String): Boolean =
        environment == SeedingEnvironment.LOCAL_ID || environment == rtorrentEnvironment ||
            protocolProfiles.any { RemoteSeeding.protocolEnvironment(it.id) == environment && (it.operations != null || it.rulePreviewOnly) }

    override suspend fun read(environment: String): SeedingDryRunRead = withContext(Dispatchers.IO) {
        try {
            when {
                environment == SeedingEnvironment.LOCAL_ID -> {
                    val engine = LocalEngineHolder.current() ?: return@withContext SeedingDryRunRead.Unavailable(
                        tr("seeding_dry_run_sources.transfers_on_arent_loaded_right_now_so",
                            "Transfers on {localENVIRONMENTLABEL} aren't loaded right now, so there is nothing to check. Nothing was " +
                            "changed.",
                            LOCAL_ENVIRONMENT_LABEL))
                    val all = engine.baseInventory()
                    val transfers = seedingFactsBestEffort(all.take(MAX_TRANSFERS)) { row ->
                        val owner = row.seedingIdentity()
                        if (owner == null) row.seedingFacts("pending:" + row.nativeReviewToken)
                        else engine.seedingDetails(row)
                    }
                    SeedingDryRunRead.Ready(SeedingDryRunSnapshot(transfers, all.size,
                        applyStore = PreferencesAssignmentStore(context),
                        assignment = frozen(context, null, transfers.map { it.infoHash })))
                }
                environment == rtorrentEnvironment && rtorrent != null -> {
                    val scope = RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(rtorrentAliasScope)
                        ?: return@withContext SeedingDryRunRead.Unavailable(FAILED)
                    if (!mayView(scope)) return@withContext SeedingDryRunRead.Unavailable(LOCKED)
                    val current = { rtorrentStillCurrent() && TransferPrivacyRuntime.session.mayView(scope) }
                    // Reads only: a port that may never mutate, used for list and details.
                    val port = RTorrentSeedingPort(rtorrent, activationBaseline = false, ownerCurrent = { false })
                    snapshotOrChanged(port, current, environment)
                }
                else -> {
                    val profile = protocolProfiles.firstOrNull { RemoteSeeding.protocolEnvironment(it.id) == environment }
                        ?: return@withContext SeedingDryRunRead.Unavailable(
                        tr("seeding_dry_run_sources.connect_to_this_remote_client_first_then",
                            "Connect to this remote client first, then check again. Nothing was changed."))
                    val scope = CombinedReadOnlyProtocolAdmission.privacyScope(profile)
                        ?: return@withContext SeedingDryRunRead.Unavailable(FAILED)
                    if (!mayView(scope)) return@withContext SeedingDryRunRead.Unavailable(LOCKED)
                    val generation = RemoteCredentialLock.capture()
                    val current = { RemoteCredentialLock.current(generation) && TransferPrivacyRuntime.session.mayView(scope) }
                    if (profile.rulePreviewOnly) {
                        val revision = TransferPrivacyPolicyStore.revision
                        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
                        if (!current()) return@withContext SeedingDryRunRead.Unavailable(LOCKED)
                        val read = profile.inspect()
                        if (!current() || revision != TransferPrivacyPolicyStore.revision ||
                            lifecycle != TransferPrivacyRuntime.lifecycleRevision)
                            return@withContext SeedingDryRunRead.Unavailable(CHANGED)
                        return@withContext SeedingDryRunRead.Ready(previewRuleSnapshot(profile, read, System.currentTimeMillis()))
                    }
                    val operations = requireNotNull(profile.operations).invoke()
                    val inventory = operations.client.torrents()
                    // ProtocolSeedingPort lists only while its owner is current; it is
                    // never asked to write here (no tick, no cap, no Pause).
                    val port = ProtocolSeedingPort(operations, activationBaseline = false, inventory = inventory,
                        ownerCurrent = current)
                    snapshotOrChanged(port, current, environment)
                }
            }
        } catch (e: CancellationException) { throw e
        } catch (_: Exception) { SeedingDryRunRead.Unavailable(FAILED) }
    }

    override suspend fun lastKnown(environment: String, ruleId: String): SeedingLastKnown? =
        withContext(Dispatchers.IO) {
            PreferencesAssignmentStore(context, environment.takeUnless { it == SeedingEnvironment.LOCAL_ID })
                .lastKnownForRule(ruleId)
        }

    private fun mayView(scope: String): Boolean =
        TransferPrivacyPolicyStore(context).loadInto(TransferPrivacyRuntime.session, scope) &&
            TransferPrivacyRuntime.session.mayView(scope)

    private suspend fun snapshotOrChanged(
        port: SeedingController.EnginePort, current: () -> Boolean, environment: String
    ): SeedingDryRunRead {
        val listed = collect(port, current) { null } ?: return SeedingDryRunRead.Unavailable(CHANGED)
        // This exact account's own assignment store, read for exactly the transfers checked.
        val assignment = frozen(context, environment, listed.transfers.map { it.infoHash })
        val store = PreferencesAssignmentStore(context, environment)
        val enforced = RemoteSeeding.EnforcementSwitch(context).activation(environment)?.let(store::remoteBaselineComplete) == true
        return SeedingDryRunRead.Ready(SeedingDryRunSnapshot(listed.transfers, listed.listed, listed.unreadable,
            if (enforced) store else null, assignment))
    }
}

/** This device only: what the rules screen uses when no live source is supplied. */
internal class LocalOnlySeedingDryRunSource(context: Context) : SeedingDryRunSource {
    private val live = LiveSeedingDryRunSource(context, null, "", { false }, emptyList())
    override fun checkable(environment: String) = environment == SeedingEnvironment.LOCAL_ID
    override suspend fun read(environment: String) = live.read(environment)
    override suspend fun lastKnown(environment: String, ruleId: String) = live.lastKnown(environment, ruleId)
}
