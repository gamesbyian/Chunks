package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.SignInProblem
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.model.CapabilityEvidence
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentCapabilitySnapshot
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentOperation
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.InventoryReadContinuity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/** A saved typed connection, without transport secrets in the UI data fields. */
internal data class CombinedReadOnlyProtocolProfile(
    val id: String,
    val backend: RemoteBackendKind,
    val label: String,
    /** Changes whenever exact credentials are replaced and reauthenticated. */
    val verifiedAtMillis: Long,
    /**
     * A fresh write-capable session bound to the SAME exact credentials and
     * identity. Details uses it only through the shared operation workflow.
     */
    val operations: (() -> io.github.gamesbyian.chunks.rpc.ClientOperations)? = null,
    /** Add-only authority cannot grant Details, search, queue or rule operations. */
    val addOnly: (() -> io.github.gamesbyian.chunks.rpc.ClientOperations)? = null,
    /** The host this client is reached at, offered as a peer address. Never shown as the client's identity. */
    val host: String? = null,
    /** Must perform fresh exact-client, challenged/cookie-authenticated read. */
    val inspect: suspend () -> CombinedReadOnlyProtocolReceipt
) {
    val addOperations get() = addOnly ?: operations
    val environment: EnvironmentId get() = EnvironmentId(id)
    val identityWitness: String get() = "chunks-readonly-protocol-v1:" +
        backend.name + ":" + id + ":" + verifiedAtMillis
    /** This exact client principal's Chunks display-alias scope (never a label or endpoint text). */
    val aliasScope: String get() = ProtocolAliasScope.of(id)
    override fun toString(): String = "Read-only remote client (<redacted>)"
}

/**
 * Receipts are deliberately separate from the display row model. A source
 * can publish its rows only when identity, backend, time and unavailable
 * mutation capabilities match the actual saved profile.
 */
internal data class CombinedReadOnlyProtocolReceipt(
    val backend: RemoteBackendKind,
    val snapshot: EnvironmentTransferSnapshot,
    val capabilities: EnvironmentCapabilitySnapshot,
    val ariaRegistration: io.github.gamesbyian.chunks.rpc.Aria2Rpc.RegistrationRead? = null,
    val biglyReports: io.github.gamesbyian.chunks.rpc.BiglyBtRpc.Reports? = null,
    val ariaRuleCaps: io.github.gamesbyian.chunks.rpc.Aria2Rpc.RuleCaps? = null
)

internal object CombinedReadOnlyProtocolAdmission {


    fun privacyScope(profile: CombinedReadOnlyProtocolProfile): String? =
        privacyScope(profile.backend, profile.id, profile.verifiedAtMillis)

    fun privacyScope(backend: RemoteBackendKind, id: String, verifiedAtMillis: Long): String? =
        if (verifiedAtMillis > 0) accountPrivacyScope(backend, id) else null

    /** Resolve the privacy lock before authentication. Never a LIVE or credential receipt. */
    fun accountPrivacyScope(backend: RemoteBackendKind, id: String): String? =
        if (backend != RemoteBackendKind.RTORRENT && EnvironmentId.isRemoteProfileKey(id))
            SCOPE_PREFIX + backend.name + ":" + id
        else null

    private const val SCOPE_PREFIX = "chunks-readonly-remote-client-v1:"

    /** The lock an Add handoff belongs to: this client's own scope, or the signed-in server's account. */
    fun handoffPrivacyScope(scope: String): String? = if (scope.startsWith(SCOPE_PREFIX)) scope
        else io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(scope)

    fun accept(
        profile: CombinedReadOnlyProtocolProfile,
        read: CombinedReadOnlyProtocolReceipt,
        nowMillis: Long
    ): EnvironmentTransferSnapshot {
        val environment = profile.environment
        val timestamp = read.snapshot.observedAtEpochMillis
        if (privacyScope(profile) == null || read.backend != profile.backend ||
            read.snapshot.environment != environment ||
            read.capabilities.environment != environment ||
            timestamp == null || timestamp <= 0 || timestamp > nowMillis ||
            nowMillis - timestamp > EnvironmentSnapshots.SERVER_INVENTORY_FRESH_MS ||
            !read.snapshot.canClaimCompleteLiveInventory ||
            read.capabilities.observedAtEpochMillis != timestamp ||
            read.capabilities.of(EnvironmentOperation.LIST) != CapabilityEvidence.UNKNOWN ||
            EnvironmentOperation.entries.filter { it != EnvironmentOperation.LIST }.any {
                read.capabilities.decide(it, EnvironmentAvailability.LIVE).allowed
            }) {
            throw SignInProblem(tr("combined_read_only_protocol_sources.saved_client_authentication_or_read_only_inventory",
                "Saved client authentication or read-only inventory could not be verified"))
        }
        return read.snapshot
    }
}

internal data class CombinedReadOnlyProtocolListing(
    val snapshot: EnvironmentTransferSnapshot? = null,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val witness: String,
    val pendingAuthorization: Pair<Int, Int>? = null,
    /** Failed reads in a row, for backoff. */
    val failures: Int = if (failed) 1 else 0,
    val signInRefused: Boolean = false,
    val lastAttemptAt: Long? = null,
    val ariaRegistration: io.github.gamesbyian.chunks.rpc.Aria2Rpc.RegistrationRead? = null,
    val biglyReports: io.github.gamesbyian.chunks.rpc.BiglyBtRpc.Reports? = null
)

private fun CombinedReadOnlyProtocolListing.failedAgain(at: Long?, signInRefused: Boolean = false) =
    copy(loading = false, failed = true, failures = failures + 1, signInRefused = signInRefused, lastAttemptAt = at)

internal data class CombinedProtocolSources(
    val sources: List<EnvironmentTransferSnapshot>,
    val listings: Map<EnvironmentId, CombinedReadOnlyProtocolListing>,
    val reload: (EnvironmentId) -> Unit,
    val refreshDue: (Long) -> Unit
)

internal object CombinedProtocolRefreshPolicy {
    fun due(
        listing: CombinedReadOnlyProtocolListing?,
        lastAttemptAt: Long?,
        nowMillis: Long,
        mode: RemoteInventoryRefresh = RemoteInventoryRefresh.ADAPTIVE
    ): Boolean = mode.due(listing?.loading == true, listing?.failures ?: 0,
        listing != null, lastAttemptAt, nowMillis, listing?.signInRefused == true)

    /** Delays from a pending list read must not invalidate a queue review doing its own exact reads. */
    fun hasPendingReadOf(
        listing: CombinedReadOnlyProtocolListing?, witness: String, key: UnifiedTransferKey, nowMillis: Long
    ): Boolean {
        val pending = listing ?: return false
        if (pending.witness != witness || !pending.loading || pending.failed) return false
        val last = pending.snapshot ?: return false
        if (!last.canClaimCompleteLiveInventory || last.environment != key.environment ||
            EnvironmentSnapshots.serverInventoryIsOutOfDate(last.observedAtEpochMillis, nowMillis)) return false
        val row = last.transfers.singleOrNull { it.key == key } ?: return false
        return row.metadataPending != true
    }

    fun project(
        profile: CombinedReadOnlyProtocolProfile,
        listing: CombinedReadOnlyProtocolListing?,
        unlocked: Boolean,
        clock: Long,
        mode: RemoteInventoryRefresh = RemoteInventoryRefresh.ADAPTIVE
    ): EnvironmentTransferSnapshot {
        val id = profile.environment
        if (!unlocked) return EnvironmentTransferSnapshot(id, EnvironmentAvailability.LOCKED,
            inventoryComplete = false, observedAtEpochMillis = null, transfers = emptyList())
        val current = listing?.takeIf { it.witness == profile.identityWitness }
        val last = current?.snapshot ?: return EnvironmentTransferSnapshot(id, EnvironmentAvailability.OFFLINE,
            inventoryComplete = false, observedAtEpochMillis = null, transfers = emptyList())
        val aged = EnvironmentSnapshots.serverInventoryIsOutOfDate(last.observedAtEpochMillis, clock)
        return last.copy(
            availability = if (current.loading || current.failed || aged) EnvironmentAvailability.STALE
                else EnvironmentAvailability.LIVE,
            readContinuity = mode.periodMillis?.let { period ->
                InventoryReadContinuity(current.witness, period + 2 * REMOTE_INVENTORY_TICK_MS,
                    pending = current.loading && !current.failed && !aged)
            }
        )
    }
}

/**
 * One small feed to the canonical Combined catalog. It has no torrent
 * commands, separate list UI, stored auth tickets or private source cache.
 * Rows become invisible immediately on privacy lock/roster replacement and
 * a stale asynchronous read cannot restore them.
 */
@Composable
internal fun rememberCombinedProtocolSources(
    profiles: List<CombinedReadOnlyProtocolProfile>,
    privacyAllowed: Set<EnvironmentId>,
    nowMillis: Long,
    refreshMode: RemoteInventoryRefresh?
): CombinedProtocolSources {
    val policyEpoch = TransferPrivacyPolicyStore.revision
    val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
    val authorization = policyEpoch to lifecycleEpoch
    val identities = profiles.map { it.id to it.identityWitness }
    val profileMap = remember(identities) {
        val byId = profiles.associateBy { it.environment }
        require(byId.size == profiles.size) { tr("combined_read_only_protocol_sources.duplicate_read_only_protocol_profile_identity",
            "Duplicate read-only protocol profile identity") }
        byId
    }
    val active = remember(identities, privacyAllowed) {
        profileMap.filterKeys { it in privacyAllowed }.mapValues { it.value.identityWitness }
    }
    val currentActive = rememberUpdatedState(active)
    val currentProfiles = rememberUpdatedState(profiles.associateBy { it.environment })
    val scope = rememberCoroutineScope()
    val fence = remember { SavedListingResponseFence() }
    var listings by remember { mutableStateOf<Map<EnvironmentId, CombinedReadOnlyProtocolListing>>(emptyMap()) }
    val attempts = remember { mutableMapOf<SavedProfileAutoRead.Key, Long>() }

    LaunchedEffect(active, policyEpoch, lifecycleEpoch) {
        fence.retireOutside(active)
        // Do not keep credentials, transfer names or a future read's callback
        // after a privacy lock, profile removal or credential replacement.
        listings = listings.filter { (id, value) -> active[id] == value.witness }
            .mapValues { (id, listing) ->
                if (listing.loading && listing.pendingAuthorization != authorization) {
                    attempts.remove(SavedProfileAutoRead.Key(id, listing.witness))
                    listing.copy(loading = false, failed = true, pendingAuthorization = null)
                } else listing
            }
    }

    fun authorizationCurrent() = policyEpoch == TransferPrivacyPolicyStore.revision &&
        lifecycleEpoch == TransferPrivacyRuntime.lifecycleRevision

    /** [replace] starts a newer read even while one is under way: a change makes that older one worthless. */
    fun refresh(id: EnvironmentId, replace: Boolean = false) {
        val profile = currentProfiles.value[id] ?: return
        val witness = profile.identityWitness
        if (!authorizationCurrent() || currentActive.value[id] != witness || !replace && listings[id]?.loading == true) return
        val ticket = fence.begin(SavedListingResponseFence.Source(id, witness))
        attempts[SavedProfileAutoRead.Key(id, witness)] = SystemClock.elapsedRealtime()
        val old = listings[id]?.takeIf { it.witness == witness }
            ?: CombinedReadOnlyProtocolListing(witness = witness)
        listings = listings + (id to old.copy(loading = true, failed = false, pendingAuthorization = authorization,
            lastAttemptAt = attempts[SavedProfileAutoRead.Key(id, witness)]))
        scope.launch {
            val result = try {
                withTimeout(45_000) {
                    val receipt = withContext(Dispatchers.IO) { profile.inspect() }
                    val accepted = CombinedReadOnlyProtocolAdmission.accept(profile, receipt, System.currentTimeMillis())
                    CombinedReadOnlyProtocolListing(accepted, witness = witness, ariaRegistration = receipt.ariaRegistration,
                        biglyReports = receipt.biglyReports)
                }
            } catch (cancel: CancellationException) {
                if (cancel !is kotlinx.coroutines.TimeoutCancellationException) throw cancel
                old.failedAgain(attempts[SavedProfileAutoRead.Key(id, witness)])
            } catch (failure: Exception) {
                old.failedAgain(attempts[SavedProfileAutoRead.Key(id, witness)], isLoginRefused(failure))
            }
            if (authorizationCurrent() && fence.accepts(ticket, currentActive.value)) {
                listings = listings + (id to result)
            }
        }
    }
    val refreshDue = rememberUpdatedState<(Long) -> Unit>({ clock ->
        if (refreshMode?.periodMillis != null) {
            currentProfiles.value.values.forEach { profile ->
                val id = profile.environment
                val witness = profile.identityWitness
                if (currentActive.value[id] == witness &&
                    CombinedProtocolRefreshPolicy.due(
                        listings[id]?.takeIf { it.witness == witness },
                        attempts[SavedProfileAutoRead.Key(id, witness)], clock, refreshMode
                    )) refresh(id)
            }
        }
    })

    val sources = profiles.map { profile ->
        val id = profile.environment
        val unlocked = id in privacyAllowed && active[id] == profile.identityWitness && authorizationCurrent()
        // An accepted read can be newer than the catalog's last scheduler tick.
        CombinedProtocolRefreshPolicy.project(profile, listings[id], unlocked,
            maxOf(nowMillis, System.currentTimeMillis()), refreshMode ?: RemoteInventoryRefresh.MANUAL)
    }
    val latestReload = rememberUpdatedState<(EnvironmentId) -> Unit>({ refresh(it, replace = true) })
    // Looked up when it is called, so a removal that outlives this frame still uses the current session.
    return CombinedProtocolSources(sources, listings,
        reload = remember { { id -> latestReload.value(id) } },
        refreshDue = remember { { clock -> refreshDue.value(clock) } })
}

/**
 * Chunks display aliases for a Transmission/qBittorrent/Deluge profile are
 * keyed by its exact client identity (backend, endpoint, principal, daemon:
 * RemoteBackendIdentity), so two accounts on one host never share names.
 * TransferAliasStore fingerprints the scope; nothing is sent to the client.
 */
internal object ProtocolAliasScope {
    private const val PREFIX = "chunks-protocol-alias-v1:"
    fun of(profileId: String): String {
        require(profileId.isNotBlank()) { tr("combined_read_only_protocol_sources.a_protocol_alias_scope_needs_the_exact",
            "A protocol alias scope needs the exact client identity") }
        return PREFIX + profileId
    }
}

/** Keep one owner per key. A null slot records an ambiguous key, including three or more occurrences. */
internal fun <K : Any, V : Any> Iterable<V>.uniqueRowsBy(keyOf: (V) -> K?): Map<K, V?> = buildMap {
    for (row in this@uniqueRowsBy) {
        val key = keyOf(row) ?: continue
        put(key, if (key in this) null else row)
    }
}
