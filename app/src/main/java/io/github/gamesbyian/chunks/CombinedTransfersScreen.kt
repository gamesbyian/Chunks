package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.combined.rememberCombinedInventoryReads
import io.github.gamesbyian.chunks.combined.CombinedAccess
import io.github.gamesbyian.chunks.combined.CombinedBatchIdentity
import io.github.gamesbyian.chunks.combined.CombinedCommandGate
import io.github.gamesbyian.chunks.combined.CombinedLocalRead
import io.github.gamesbyian.chunks.combined.CombinedViewState
import io.github.gamesbyian.chunks.combined.QuickStartStop
import io.github.gamesbyian.chunks.combined.rememberCombinedPrivacy
import androidx.activity.compose.LocalActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

import android.os.SystemClock
import androidx.compose.ui.platform.testTag
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalInventoryDetailDemand
import io.github.gamesbyian.chunks.engine.LocalSavingProblem
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferCatalog
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteStallEvidence
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.size
import androidx.compose.ui.semantics.selected
import io.github.gamesbyian.chunks.model.EnvironmentHue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Exact-principal match only. A user-selected display name takes precedence
 * over an endpoint banner in the Combined list, without changing server
 * identity, authenticated authority or a similarly named account's colour.
 */
internal fun connectedServerFriendlyLabel(
    aliasScope: String,
    serverId: EnvironmentId,
    savedProfiles: List<CombinedSavedProfile>
): String = savedProfiles.firstOrNull { it.id == serverId.value }
    ?.let { remoteLabel(it.label) }
    ?: serverEnvironmentLabel(aliasScope)

internal class CombinedBrowseDisclosures(view: Boolean = false, tool: TransferTool = TransferTool.NONE, source: Boolean = false) {
    var showingViewOptions by mutableStateOf(view)
    var tool by mutableStateOf(tool)
    var showingSourceStatus by mutableStateOf(source)

    companion object {
        val Saver = androidx.compose.runtime.saveable.listSaver<CombinedBrowseDisclosures, Any>(
            save = { listOf(it.showingViewOptions, it.tool.name, it.showingSourceStatus) },
            restore = { CombinedBrowseDisclosures(it[0] as Boolean, TransferTool.valueOf(it[1] as String), it[2] as Boolean) }
        )
    }
}

/** The connected server's latest accepted list, as the server screen holds it. */
internal data class CombinedServerSource(
    val aliasScope: String,
    val transfers: List<RemoteTransfer>,
    val stale: Boolean,
    val fullView: Boolean,
    val observedAtEpochMillis: Long?,
    /** Start/Stop through the server screen's own mutation gate; null when not offered. */
    val lifecycle: CombinedServerLifecycle? = null,
    /** Live authenticated RTorrentRemote identity, never a saved profile string. */
    val authenticatedSession: Any? = null,
    /** Parent's accepted inventory revision, required for destructive review identity. */
    val snapshotRevision: Long = 0L,
    /** Read-only refresh. Unlike lifecycle.settled, it does not release a mutation lease. */
    val refresh: () -> Unit = {},
    /** A read of this list is under way, as opposed to a list that is merely out of date. */
    val loading: Boolean = false,
    /** Progress and speeds of the asked transfers only, on this same signed-in session. */
    val liveProgress: LiveProgressRead? = null
)

/**
 * Destructive Details controls require a *transport-backed* principal match.
 * A rendered source alias and ID are independently supplied view data, so
 * matching those to each other never proves that their RTorrentRemote adapter
 * targets the same endpoint, username and numbered ruTorrent route.
 *
 * This is a pure eligibility check: it sends no RPC, creates no mutation
 * ticket and only returns the exact live row already in the source snapshot.
 */
internal fun authenticatedExactRemovalRow(
    key: UnifiedTransferKey,
    source: CombinedServerSource?,
    advertisedServerId: EnvironmentId?
): RemoteTransfer? {
    val owner = source ?: return null
    val remote = owner.authenticatedSession as? RTorrentRemote ?: return null
    if (remote.addAccountScope() != owner.aliasScope) return null
    val derivedId = EnvironmentSnapshots.serverIdOfAliasScope(owner.aliasScope) ?: return null
    if (derivedId != key.environment || derivedId != advertisedServerId) return null
    return owner.transfers.singleOrNull { it.hash.equals(key.infoHash, ignoreCase = true) }
}

/** The connected server's lease, command and settle, exactly as its own list uses them. */
internal class CombinedServerLifecycle(
    val begin: () -> Boolean,
    val settled: () -> Unit,
    val setStarted: suspend (String, Boolean) -> LifecycleOutcome,
    /** Read-only method-list probe of the same signed-in server; null skips the pre-check. */
    val probe: (suspend () -> io.github.gamesbyian.chunks.rpc.RemoteProbe)? = null,
    /** Exact-identity, read-only diagnosis on the same live authenticated server. */
    val inspectStall: (suspend (String) -> RemoteStallEvidence)? = null,
    /** The command lease and RPC are owned by this exact transport, not a label. */
    val ownerSession: RTorrentRemote? = null
)

/** Exact adapter-to-view binding for mutating canonical rTorrent operations. */
internal fun verifiedCombinedLifecycleOwner(
    source: CombinedServerSource?, advertisedServerId: EnvironmentId?
): RTorrentRemote? {
    val owner = source ?: return null
    val remote = owner.authenticatedSession as? RTorrentRemote ?: return null
    if (owner.lifecycle?.ownerSession !== remote) return null
    if (remote.addAccountScope() != owner.aliasScope) return null
    if (EnvironmentSnapshots.serverIdOfAliasScope(owner.aliasScope) != advertisedServerId) return null
    return remote
}

/** A saved profile that is not signed in during this session. */
internal data class CombinedSavedProfile(
    val id: String,
    val label: String,
    /** Authenticated endpoint + NUL + username, for its own privacy gate and aliases. */
    val aliasScope: String? = null,
    /** The person's friendly profile name alone, for compact rows; [label] stays exact. */
    val shortLabel: String? = null,
    /** Starts one verified session for progress reads; only used where [listOnly] is allowed. */
    val liveProgress: (() -> LiveProgressRead)? = null,
    /** Read-only list of its "main" view with its own saved credentials; null when unavailable. */
    val listOnly: (suspend () -> List<RemoteTransfer>)? = null
)

private fun displayKey(id: EnvironmentId, label: String) =
    environmentToggleName(id, label).trim().lowercase(java.util.Locale.ROOT)

/** Only disambiguate presentation. Keep the full environment keys for every action. */
internal fun distinctAccountLabels(labels: Map<EnvironmentId, String>): Map<EnvironmentId, String> {
    val keys = labels.mapValues { (id, label) -> displayKey(id, label) }
    val counts = keys.values.groupingBy { it }.eachCount()
    val reserved = keys.values.toMutableSet()
    val result = LinkedHashMap(labels)
    for (id in labels.keys.sortedBy { it.value }) {
        if (id == EnvironmentSnapshots.LOCAL || counts.getValue(keys.getValue(id)) == 1) continue
        val original = labels.getValue(id)
        val plain = original.withoutRemotePrefix()
        val known = protocolAccountReference(id.value)
        val reference = known?.let { tr("common.account", "Account {value}", it) } ?: tr("common.account_2", "Account")
        var ordinal = 1
        while (true) {
            val suffix = if (known == null || ordinal > 1) " ($ordinal)" else ""
            val name = "$reference$suffix · $plain".let { if (plain == original) it else remoteLabel(it) }
            if (reserved.add(displayKey(id, name))) {
                result[id] = name
                break
            }
            ordinal++
        }
    }
    return result
}

/**
 * Compact visible origin labels for rows and view chips. The exact label
 * (which includes the server address) remains in headings, confirmations,
 * details and every spoken row action. A compact name is used only when it is
 * unique among the environments shown; otherwise the exact label is kept, so
 * two instances on one host can never look identical.
 */
internal fun compactEnvironmentLabels(
    exact: Map<EnvironmentId, String>,
    compact: Map<EnvironmentId, String>
): Map<EnvironmentId, String> {
    val exactKeys = exact.mapValues { (id, label) -> displayKey(id, label) }
    val exactCounts = exactKeys.values.groupingBy { it }.eachCount()
    val shortLabels = compact.mapValues { (_, label) -> label.trim() }
    val shortKeys = exact.keys.mapNotNull { id ->
        shortLabels[id]?.takeIf(String::isNotEmpty)?.let { id to displayKey(id, it) }
    }.toMap()
    val counts = shortKeys.values.groupingBy { it }.eachCount()
    return exact.mapValues { (id, full) ->
        val candidate = shortKeys[id]
        val ownExact = if (candidate == exactKeys[id]) 1 else 0
        if (candidate != null && counts[candidate] == 1 && (exactCounts[candidate] ?: 0) == ownExact)
            shortLabels.getValue(id) else full
    }
}

/** "Server · user @ host" without the RPC path, for compact display only. */
internal fun compactServerLabel(aliasScope: String): String {
    val endpoint = aliasScope.substringBefore('\u0000')
    val user = aliasScope.substringAfter('\u0000', "").trim()
    val host = try { java.net.URI(endpoint.trim()).host } catch (_: Exception) { null }
        ?.takeIf { it.isNotBlank() } ?: return serverEnvironmentLabel(aliasScope)
    return remoteLabel(if (user.isEmpty()) host else "$user @ $host")
}

/** One read-only fetch of another saved server: never a command, never a sign-in switch. */
internal data class SavedServerListing(
    val transfers: List<RemoteTransfer> = emptyList(),
    val observedAtEpochMillis: Long? = null,
    val loading: Boolean = false,
    val error: String? = null,
    /** Source witness; a profile change must not reuse a previous account's rows. */
    val sourceAliasScope: String? = null,
    /** Failed reads in a row, for backoff. */
    val failures: Int = if (error != null) 1 else 0,
    val signInRefused: Boolean = false,
    val lastAttemptAt: Long? = null
) {
    fun failedAgain(failure: Exception, at: Long?) = copy(loading = false, error = listingFailure(failure),
        failures = failures + 1, signInRefused = isLoginRefused(failure), lastAttemptAt = at)
}

internal fun listingFailure(failure: Throwable): String = when (failure) {
    is kotlinx.coroutines.TimeoutCancellationException -> tr("combined_transfers_screen.did_not_answer_in_time", "did not answer in time")
    // A read timeout is an unresponsive server, not a generic network fault.
    is java.net.SocketTimeoutException -> tr("combined_transfers_screen.did_not_answer_in_time", "did not answer in time")
    is java.net.UnknownHostException -> tr("combined_transfers_screen.host_name_not_found", "host name not found")
    is java.net.ConnectException -> tr("combined_transfers_screen.connection_refused", "connection refused")
    is javax.net.ssl.SSLException -> tr("combined_transfers_screen.secure_connection_failed", "secure connection failed")
    // Only a genuine transport-observed status is classified; sign-in
    // rejection and a gateway without its rTorrent need different actions.
    is io.github.gamesbyian.chunks.rpc.RpcHttpStatusException -> when (failure.status) {
        401, 403 -> tr("combined_transfers_screen.sign_in_rejected_check_this_saved_login", "sign-in rejected; check this saved login")
        502, 503, 504 -> tr("combined_transfers_screen.web_gateway_reached_but_rtorrent_did_not",
            "web gateway reached but rTorrent did not answer (HTTP {status})",
            failure.status)
        else -> tr("combined_transfers_screen.client_returned_http", "client returned HTTP {status}", failure.status)
    }
    is java.io.IOException -> tr("combined_transfers_screen.network_error", "network error")
    else -> tr("combined_transfers_screen.unexpected_reply", "unexpected reply")
}

/**
 * Listings retained across a screen re-entry: a cancelled in-flight read keeps
 * its last-known rows/error (no longer loading) or is dropped if it had none.
 */
internal fun retainedSavedListings(
    listings: Map<EnvironmentId, SavedServerListing>
): Map<EnvironmentId, SavedServerListing> = listings.mapNotNull { (id, listing) ->
    when {
        !listing.loading -> id to listing
        listing.observedAtEpochMillis != null || listing.error != null -> id to listing.copy(loading = false)
        else -> null
    }
}.toMap()

/**
 * What retained listings may stay in memory after a lock or a return to the app: only those of
 * accounts whose own lock is open. One that cannot be tied to an exact lock is dropped.
 */
internal fun viewableSavedListings(
    listings: Map<EnvironmentId, SavedServerListing>, mayView: (String) -> Boolean
): Map<EnvironmentId, SavedServerListing> = listings.filterValues { listing ->
    listing.sourceAliasScope?.let(RemoteTransferPrivacyScope::fromAuthenticatedAliasScope)?.let(mayView) == true
}

/** A listing older than this is shown as out of date until a newer read succeeds. */
internal const val SAVED_LISTING_FRESH_MS = EnvironmentSnapshots.SERVER_INVENTORY_FRESH_MS

/**
 * Restore-connections policy for saved, non-active profiles (UX "Restore
 * connections, not merely credentials"): their `main` inventory is READ
 * automatically while Transfers is visible, so chips and rows reflect every
 * configured client without a bottom-of-list tap. This only governs *when* the
 * existing fenced, privacy-gated, read-only loader runs; it never signs in,
 * switches the active server, sends a command or retries a write.
 *
 * Healthy reads refresh inside the freshness window so a working source is not
 * shown as out of date; a failed read backs off to a slower cadence, and an
 * in-flight read is never duplicated. Attempts are keyed by exact profile ID
 * plus verified account scope, so a reconfigured account is read afresh rather
 * than inheriting the previous account's schedule or rows.
 */
internal object SavedProfileAutoRead {
    const val HEALTHY_REFRESH_MS = 60_000L

    data class Key(val environment: EnvironmentId, val aliasScope: String)

    fun due(listing: SavedServerListing?, lastAttemptAt: Long?, now: Long,
        mode: RemoteInventoryRefresh = RemoteInventoryRefresh.ADAPTIVE): Boolean =
        mode.due(listing?.loading == true, listing?.failures ?: 0, listing != null, lastAttemptAt, now,
            listing?.signInRefused == true)
}

/** A failed refresh invalidates live status immediately, while preserving last-known rows. */
internal fun savedListingIsStale(listing: SavedServerListing, now: Long): Boolean =
    listing.loading || listing.error != null ||
        EnvironmentSnapshots.serverInventoryIsOutOfDate(listing.observedAtEpochMillis, now)

/** Shared sort keys. A row whose client does not report the value sorts last in both directions. */
internal val CombinedSortChoices by localized { listOf(
    UnifiedSortKey.NAME to tr("common.name", "Name"), UnifiedSortKey.ADDED_AT to tr("combined_transfers_screen.date_added", "Date added"),
    UnifiedSortKey.FINISHED_AT to tr("combined_transfers_screen.date_finished", "Date finished"),
    UnifiedSortKey.PROGRESS to tr("common.progress", "Progress"), UnifiedSortKey.SIZE to tr("common.size", "Size"),
    UnifiedSortKey.DOWNLOAD_SPEED to tr("combined_transfers_screen.download_speed", "Download speed"), UnifiedSortKey.UPLOAD_SPEED to tr("combined_transfers_screen.upload_speed",
        "Upload speed"),
    UnifiedSortKey.PEERS to tr("common.peers_2", "Peers"), UnifiedSortKey.RATIO to tr("common.ratio_2", "Ratio"),
    UnifiedSortKey.REMAINING to tr("combined_transfers_screen.remaining", "Remaining"), UnifiedSortKey.SEEDS to tr("common.seeds", "Seeds"),
    UnifiedSortKey.AVAILABILITY to tr("combined_transfers_screen.availability", "Availability"), UnifiedSortKey.TIME_LEFT to tr("combined_transfers_screen.time_left", "Time left"),
    UnifiedSortKey.UPLOADED to tr("common.uploaded", "Uploaded"), UnifiedSortKey.LAST_ACTIVE to tr("combined_transfers_screen.last_active", "Last active"),
    UnifiedSortKey.QUEUE_PLACE to tr("combined_transfers_screen.queue_place", "Queue place")) }

internal fun UnifiedSortKey.orderingKind(): TransferSortOrdering.Kind = when (this) {
    UnifiedSortKey.NAME -> TransferSortOrdering.Kind.NAME
    UnifiedSortKey.ADDED_AT, UnifiedSortKey.FINISHED_AT -> TransferSortOrdering.Kind.ADDED
    UnifiedSortKey.SIZE -> TransferSortOrdering.Kind.SIZE
    UnifiedSortKey.PROGRESS -> TransferSortOrdering.Kind.PROGRESS
    UnifiedSortKey.DOWNLOAD_SPEED, UnifiedSortKey.UPLOAD_SPEED -> TransferSortOrdering.Kind.SPEED
    UnifiedSortKey.PEERS -> TransferSortOrdering.Kind.PEERS
    UnifiedSortKey.RATIO -> TransferSortOrdering.Kind.RATIO
    UnifiedSortKey.REMAINING -> TransferSortOrdering.Kind.REMAINING
    UnifiedSortKey.SEEDS -> TransferSortOrdering.Kind.SEEDS
    UnifiedSortKey.AVAILABILITY -> TransferSortOrdering.Kind.AVAILABILITY
    UnifiedSortKey.TIME_LEFT -> TransferSortOrdering.Kind.TIME_LEFT
    UnifiedSortKey.UPLOADED -> TransferSortOrdering.Kind.UPLOADED
    UnifiedSortKey.LAST_ACTIVE -> TransferSortOrdering.Kind.ACTIVE
    UnifiedSortKey.QUEUE_PLACE -> TransferSortOrdering.Kind.QUEUE
}

internal fun availabilityText(source: EnvironmentTransferSnapshot): String = when (source.availability) {
    EnvironmentAvailability.LIVE -> if (source.canClaimCompleteLiveInventory) tr("combined_transfers_screen.live", "Live") else tr("combined_transfers_screen.live_list_may_be_incomplete",
        "Live, list may be incomplete")
    EnvironmentAvailability.STALE -> tr("combined_transfers_screen.out_of_date_showing_last_list", "Out of date, showing last list")
    EnvironmentAvailability.OFFLINE -> if (source.environment == EnvironmentSnapshots.LOCAL)
        tr("combined_transfers_screen.engine_not_running_open_transfers_on_this", "Engine not running; open transfers on this device") else tr("common.not_connected", "Not connected")
    EnvironmentAvailability.LOCKED -> tr("combined_transfers_screen.locked_open_it_to_unlock", "Locked, open it to unlock")
}

/** Facts from a stale/incomplete source remain visible, never advertised as current row status. */
internal fun combinedRowFreshnessLabel(source: EnvironmentTransferSnapshot?): String? = when {
    source == null -> tr("combined_transfers_screen.source_unavailable_status_unverified", "Source unavailable; status unverified")
    source.canClaimCompleteLiveInventory -> null
    source.availability == EnvironmentAvailability.LOCKED -> tr("combined_transfers_screen.locked_current_status_hidden",
        "Locked; current status hidden")
    source.availability == EnvironmentAvailability.OFFLINE -> tr("combined_transfers_screen.offline_last_known_facts_only",
        "Offline; last known facts only")
    source.availability == EnvironmentAvailability.STALE -> tr("combined_transfers_screen.out_of_date_last_known_facts_only",
        "Out of date; last known facts only")
    else -> tr("combined_transfers_screen.list_not_verified_complete_last_known_facts", "List not verified complete; last known facts only")
}

internal data class CombinedEnvironmentPresentation(
    val labels: Map<EnvironmentId, String>,
    val rowLabels: Map<EnvironmentId, String>,
    val hueFor: (EnvironmentId) -> EnvironmentHue?
)

@Composable
private fun rememberCombinedEnvironmentPresentation(
    serverAliasScope: String?,
    serverId: EnvironmentId?,
    savedProfiles: List<CombinedSavedProfile>,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>
): CombinedEnvironmentPresentation {
    val labels = remember(serverAliasScope, serverId, savedProfiles, protocolProfiles) {
        distinctAccountLabels(buildMap {
            put(EnvironmentSnapshots.LOCAL, LOCAL_ENVIRONMENT_LABEL)
            if (serverAliasScope != null && serverId != null)
                put(serverId, connectedServerFriendlyLabel(serverAliasScope, serverId, savedProfiles))
            savedProfiles.forEach { profile -> putIfAbsent(EnvironmentId(profile.id), remoteLabel(profile.label)) }
            protocolProfiles.forEach { profile ->
                putIfAbsent(profile.environment,
                    profile.backend.name.lowercase().replaceFirstChar { it.uppercase() } + " · " + profile.label)
            }
        })
    }
    val rowLabels = remember(labels, savedProfiles, protocolProfiles, serverAliasScope, serverId) {
        compactEnvironmentLabels(labels, buildMap {
            put(EnvironmentSnapshots.LOCAL, LOCAL_ENVIRONMENT_LABEL)
            savedProfiles.forEach { profile ->
                profile.shortLabel?.let { put(EnvironmentId(profile.id), remoteLabel(it)) }
            }
            protocolProfiles.forEach { profile -> put(profile.environment, profile.label) }
            if (serverAliasScope != null && serverId != null && serverId !in this)
                put(serverId, compactServerLabel(serverAliasScope))
        })
    }
    val appearance = LocalEnvironmentAppearance.current
    return remember(labels, rowLabels, appearance) {
        CombinedEnvironmentPresentation(labels, rowLabels, appearance::displayedHue)
    }
}

/**
 * Combined Transfers: one globally sorted (or grouped) union of the selected
 * environments. The environment chips are a VIEW scope only. The one action
 * offered is reviewed Start/Stop over an explicit row selection, run per
 * environment through that environment's own gate; Add, remove and every
 * other change stay in each environment's own list.
 */
@Composable
internal fun CombinedTransfersScreen(
    server: CombinedServerSource?,
    savedProfiles: List<CombinedSavedProfile>,
    onOpenLocal: () -> Unit,
    onOpenServer: (() -> Unit)?,
    /** Opens the connected, verified server's existing Add review. Never targets a saved-only profile. */
    onAddToRemoteClient: (() -> Unit)? = null,
    /** Opens this exact transfer in its own environment's list; only local and the signed-in server. */
    onOpenTransfer: (UnifiedTransferKey) -> Unit = {},
    onBack: () -> Unit,
    showNavigationFooter: Boolean = true,
    /** Caller-owned list position, kept when visiting an owning list and returning. */
    listState: androidx.compose.foundation.lazy.LazyListState? = null,
    /**
     * Caller-owned search text, kept when opening a transfer in its owning
     * list and coming Back. It is still never written to preferences.
     */
    searchState: androidx.compose.runtime.MutableState<String>? = null,
    initialAddSearch: String? = null,
    onManualSearchEdited: () -> Unit = {},
    addActivityByEnvironment: List<Pair<EnvironmentId, StripItem>> = emptyList(),
    onReviewAdd: (EnvironmentId) -> Unit = {},
    /** What the app itself is doing or has just done, for the strip above the footer. */
    appActivity: List<StripItem> = emptyList(),
    /**
     * Caller-owned last read-only listings of other saved profiles, so returning
     * from Add/Connections/Options shows last-known counts and rows instead of
     * `?` while the next automatic read runs. Rows are still shown only when the
     * exact profile scope and its privacy gate currently allow them; the caller
     * must drop this state on any privacy lifecycle change.
     */
    savedListingsState: androidx.compose.runtime.MutableState<Map<EnvironmentId, SavedServerListing>>? = null,
    /** Caller-supplied verified Add identity, never inferred from a title or an inventory delta. */
    recentlyAddedTransfer: UnifiedTransferKey? = null,
    /** The person's own Add that has just been verified, to be shown once. */
    addReveal: AddReveal? = null,
    /** The same app-wide Connections destination as local and signed-in-server lists. */
    onConnections: (() -> Unit)? = null,
    onDiscover: (() -> Unit)? = null,
    /** A distinct Add callback: merely opening the local device inventory must not consume a shared source. */
    onAddToLocal: (() -> Unit)? = null,
    /** Source content remains in MainActivity process memory; only presence/status reach this list. */
    pendingSharedMagnet: Boolean = false,
    pendingSharedLink: Boolean = false,
    pendingSharedTorrent: Boolean = false,
    readingSharedTorrent: Boolean = false,
    sharedTorrentError: String? = null,
    /** A one-shot view-only request keyed to immutable saved profile ID. */
    scopeFocusRequest: String? = null,
    onScopeFocusConsumed: () -> Unit = {},
    /** Root Transfers returns from full Details without changing filters or identity. */
    returnToCatalogRevision: Long = 0L,
    onDetailVisibilityChanged: (Boolean) -> Unit = {},
    /** Explicit All environments navigation is distinct from a saved profile link. */
    showAllEnvironmentsRevision: Long = 0L,
    onShowAllEnvironmentsConsumed: (Long) -> Unit = {},
    /** Host opt-in: genuine first-run omits all inventory-management chrome. */
    enableFirstRunWelcome: Boolean = false,
    /** True for an existing verified vault login not yet represented by a roster. */
    hasRememberedRemoteLogin: Boolean = false,
    onWelcomeAdd: (() -> Unit)? = null,
    /** Authenticated read-only profiles for additional remote protocols. */
    protocolProfiles: List<CombinedReadOnlyProtocolProfile> = emptyList(),
    /** The host checks the captured saved record or transient session against live ownership. */
    protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean = { true },
    onClientLimitSettings: ((NativeClientSettingsTarget) -> Unit)? = null,
    onSeedingRules: (() -> Unit)? = null
) {
    val split = splitTransferDetails(LocalConfiguration.current.screenWidthDp, LocalDensity.current.fontScale)
    Layout(modifier = Modifier.fillMaxSize(), content = {
        CombinedTransfersContent(
            server, savedProfiles, onOpenLocal, onOpenServer,
            onAddToRemoteClient, onOpenTransfer, onBack, showNavigationFooter,
            listState, searchState, initialAddSearch, onManualSearchEdited,
            addActivityByEnvironment, onReviewAdd, appActivity, savedListingsState,
            recentlyAddedTransfer, addReveal, onConnections, onDiscover,
            onAddToLocal, pendingSharedMagnet, pendingSharedLink, pendingSharedTorrent,
            readingSharedTorrent, sharedTorrentError, scopeFocusRequest, onScopeFocusConsumed,
            returnToCatalogRevision, onDetailVisibilityChanged, showAllEnvironmentsRevision, onShowAllEnvironmentsConsumed,
            enableFirstRunWelcome, hasRememberedRemoteLogin, onWelcomeAdd, protocolProfiles,
            protocolOwnerCurrent, onClientLimitSettings, onSeedingRules,
            split = split
        )
    }) { measurables, constraints ->
        val width = constraints.maxWidth
        if (measurables.size == 2 && constraints.hasBoundedWidth) {
            val gap = 1.dp.roundToPx()
            val listWidth = ((width - gap) * 0.44f).toInt()
            val listing = measurables[0].measure(constraints.copy(minWidth = listWidth, maxWidth = listWidth))
            val detailWidth = width - gap - listWidth
            val detail = measurables[1].measure(constraints.copy(minWidth = detailWidth, maxWidth = detailWidth))
            layout(width, maxOf(listing.height, detail.height)) {
                listing.placeRelative(0, 0)
                detail.placeRelative(listWidth + gap, 0)
            }
        } else {
            val panes = measurables.map { it.measure(constraints) }
            layout(panes.maxOfOrNull { it.width } ?: constraints.minWidth,
                panes.maxOfOrNull { it.height } ?: constraints.minHeight) {
                panes.forEach { it.placeRelative(0, 0) }
            }
        }
    }
}

@Composable
private fun CombinedTransfersContent(
    server: CombinedServerSource?,
    savedProfiles: List<CombinedSavedProfile>,
    onOpenLocal: () -> Unit,
    onOpenServer: (() -> Unit)?,
    /** Opens the connected, verified server's existing Add review. Never targets a saved-only profile. */
    onAddToRemoteClient: (() -> Unit)?,
    /** Opens this exact transfer in its own environment's list; only local and the signed-in server. */
    onOpenTransfer: (UnifiedTransferKey) -> Unit,
    onBack: () -> Unit,
    showNavigationFooter: Boolean,
    /** Caller-owned list position, kept when visiting an owning list and returning. */
    listState: androidx.compose.foundation.lazy.LazyListState?,
    /**
     * Caller-owned search text, kept when opening a transfer in its owning
     * list and coming Back. It is still never written to preferences.
     */
    searchState: androidx.compose.runtime.MutableState<String>?,
    initialAddSearch: String?,
    onManualSearchEdited: () -> Unit,
    addActivityByEnvironment: List<Pair<EnvironmentId, StripItem>>,
    onReviewAdd: (EnvironmentId) -> Unit,
    /** What the app itself is doing or has just done, for the strip above the footer. */
    appActivity: List<StripItem>,
    /**
     * Caller-owned last read-only listings of other saved profiles, so returning
     * from Add/Connections/Options shows last-known counts and rows instead of
     * `?` while the next automatic read runs. Rows are still shown only when the
     * exact profile scope and its privacy gate currently allow them; the caller
     * must drop this state on any privacy lifecycle change.
     */
    savedListingsState: androidx.compose.runtime.MutableState<Map<EnvironmentId, SavedServerListing>>?,
    /** Caller-supplied verified Add identity, never inferred from a title or an inventory delta. */
    recentlyAddedTransfer: UnifiedTransferKey?,
    /** The person's own Add that has just been verified, to be shown once. */
    addReveal: AddReveal?,
    /** The same app-wide Connections destination as local and signed-in-server lists. */
    onConnections: (() -> Unit)?,
    onDiscover: (() -> Unit)?,
    /** A distinct Add callback: merely opening the local device inventory must not consume a shared source. */
    onAddToLocal: (() -> Unit)?,
    /** Source content remains in MainActivity process memory; only presence/status reach this list. */
    pendingSharedMagnet: Boolean,
    pendingSharedLink: Boolean,
    pendingSharedTorrent: Boolean,
    readingSharedTorrent: Boolean,
    sharedTorrentError: String?,
    /** A one-shot view-only request keyed to immutable saved profile ID. */
    scopeFocusRequest: String?,
    onScopeFocusConsumed: () -> Unit,
    /** Root Transfers returns from full Details without changing filters or identity. */
    returnToCatalogRevision: Long,
    onDetailVisibilityChanged: (Boolean) -> Unit,
    /** Explicit All environments navigation is distinct from a saved profile link. */
    showAllEnvironmentsRevision: Long,
    onShowAllEnvironmentsConsumed: (Long) -> Unit,
    /** Host opt-in: genuine first-run omits all inventory-management chrome. */
    enableFirstRunWelcome: Boolean,
    /** True for an existing verified vault login not yet represented by a roster. */
    hasRememberedRemoteLogin: Boolean,
    onWelcomeAdd: (() -> Unit)?,
    /** Authenticated read-only profiles for additional remote protocols. */
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>,
    /** The host checks the captured saved record or transient session against live ownership. */
    protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    onClientLimitSettings: ((NativeClientSettingsTarget) -> Unit)?,
    onSeedingRules: (() -> Unit)?,
    split: Boolean
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var fileMode by rememberSaveable { mutableStateOf(false) }
    var fileQuery by remember { mutableStateOf("") }
    val fileListState = rememberLazyListState()
    // A chosen collection narrows this session's view only; it is never saved with the view.
    val sessionView = rememberSaveable(saver = CombinedSessionView.Saver) { CombinedSessionView() }
    val view = remember(context) {
        val preferences = CombinedViewPreferences(context)
        CombinedViewState(initialAddSearch ?: searchState?.value.orEmpty(), preferences::load, preferences::save)
    }
    // Read again at each use: two quick taps (a sort key, then reverse) must build on each other.
    val query by view::query
    LaunchedEffect(view) { view.restore { load -> withContext(Dispatchers.IO) { load() } } }
    fun update(next: UnifiedTransferQuery, saveView: Boolean = true) = view.update(next, saveView) { search ->
        searchState?.value = search
        onManualSearchEdited()
    }
    fun showAllTransfers() {
        sessionView.showAll()
        update(CombinedViewPreferences.showAll(query))
    }

    // Only an explicit "All clients" action may clear the narrower
    // previously selected saved-profile scope; Details return preserves it.
    LaunchedEffect(showAllEnvironmentsRevision) {
        val requested = showAllEnvironmentsRevision
        if (requested > 0L) {
            // A historical nonzero counter must never replay when the catalog
            // remounts after navigating to a different exact saved profile.
            update(CombinedViewPreferences.showAll(query))
            onShowAllEnvironmentsConsumed(requested)
        }
    }

    // Local: observe a running engine or restore an authorized saved session
    // stopped, as the device controls do. No saved session state means no start.
    val inventory = remember { CombinedLocalInventory() }
    // No native engine can also mean saved torrents waiting for restoration.
    // Positive absence comes from read-only durable discovery, never an empty
    // in-memory list. Repeat after engine stop/list count change to avoid
    // stale absence evidence from a prior Add.
    var noPersistedLocalJobs by remember(context) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(context, inventory.localRunning, inventory.localFrame.entries.size) {
        noPersistedLocalJobs = try {
            withContext(Dispatchers.IO) {
                !io.github.gamesbyian.chunks.engine.LocalRestoreDiscovery.shouldAttemptRestore(
                    java.io.File(context.filesDir, "local-engine"))
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) { false }
    }
    val detailTarget = rememberCombinedDetailTarget(returnToCatalogRevision, onDetailVisibilityChanged)
    val detailKey = detailTarget.key
    val batchScope = rememberCoroutineScope()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(10_000); now = System.currentTimeMillis() } }

    val privacy = rememberCombinedPrivacy(context, activity, server?.aliasScope, savedProfiles, protocolProfiles)
    val localPrivacyScope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    val localPrivacy = privacy.local
    val serverPrivacy = privacy.server
    val savedPrivacy = privacy.saved
    val protocolPrivacy = privacy.protocol
    val protocolAllowed = privacy.protocolAllowed
    val serverPrivacyScope = privacy.serverScope
    val protocolPrivacyScopes = privacy.protocolScopes
    val verifiedSavedScopes = privacy.verifiedSaved
    val requestedPrivacyScopes = privacy.requestedScopes
    val privacyEvidence = privacy.evidence
    val privacyRevision = privacy.lifecycleRevision
    val privacyVisibilityRevision = privacy.visibilityRevision
    val policyRevision = privacy.policyRevision
    val privacySession = TransferPrivacyRuntime.session
    val localReaderMounted = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    DisposableEffect(Unit) {
        localReaderMounted.set(true)
        onDispose { localReaderMounted.set(false) }
    }
    val mayRestoreLocal = rememberUpdatedState {
        // The worker may run after a lock, policy/lifecycle revision, or route
        // disposal but before another composition. Never borrow its old grant.
        localReaderMounted.get() && localPrivacy.mayShow && privacy.evidenceCurrent() &&
            privacySession.mayAct(localPrivacyScope)
    }
    val localInCatalog = localPrivacy.mayShow && environmentVisible(query.scope, EnvironmentSnapshots.LOCAL)
    val trackerFilterNeedsLocal = localInCatalog && query.filter == UnifiedTransferFilter.TRACKER_ERROR
    val availabilitySortNeedsLocal = localInCatalog && query.sortKey == UnifiedSortKey.AVAILABILITY
    val localDetailDemand = rememberUpdatedState(LocalInventoryDetailDemand(
        allTrackers = trackerFilterNeedsLocal || localInCatalog && TransferRowField.TRACKERS in query.rowPresentation.fields,
        allAvailability = availabilitySortNeedsLocal || localInCatalog && TransferRowField.AVAILABILITY in query.rowPresentation.fields,
        availabilityLocators = setOfNotNull(detailKey?.takeIf {
            localPrivacy.mayShow && it.environment == EnvironmentSnapshots.LOCAL
        }?.identity?.legacyLocator())
    ))
    ObserveLocalInventory(inventory, context, mayRestoreLocal, detailTarget.state, localDetailDemand)
    val refreshMode = rememberRemoteInventoryRefresh()
    val protocolSources = rememberCombinedProtocolSources(protocolProfiles, protocolAllowed, now, refreshMode)
    // A typed client's own view owns its route exit (EVERY_ENTRY): leaving that view relocks it.
    // Its gate row inside the list may be disposed by scrolling or Details without leaving.
    val ownProtocolViewScope = CombinedProtocolGate.forView(query.scope, protocolProfiles, protocolPrivacyScopes)
        ?.privacyScope
    DisposableEffect(ownProtocolViewScope, activity) {
        onDispose {
            if (ownProtocolViewScope != null && activity?.isChangingConfigurations != true)
                TransferPrivacyRuntime.session.onExit(ownProtocolViewScope)
        }
    }
    val access = remember(server?.aliasScope, savedProfiles, protocolProfiles, localPrivacy, serverPrivacy, savedPrivacy,
        protocolAllowed, verifiedSavedScopes) {
        CombinedAccess(server?.aliasScope, savedProfiles, protocolProfiles, localPrivacy.mayShow, serverPrivacy?.mayShow,
            savedPrivacy.mapValues { it.value.mayShow }, protocolAllowed, verifiedSavedScopes)
    }
    val serverId = access.serverId
    val activeSavedScopes = access.activeSaved
    val loadable = access.loadable
    // The saved lists' own lifetime, and the one refresh that the toolbar, a pull and the timer share.
    val reads = rememberCombinedInventoryReads(savedListingsState, access, query.scope, privacyEvidence == null,
        verifiedSavedScopes, server.takeIf { serverPrivacy?.mayShow == true }, server?.loading == true, protocolProfiles,
        protocolSources, refreshMode, batchScope, onSettled = { now = System.currentTimeMillis() })
    val listings = reads.listings
    val listRefresh = reads.refresh

    // A saved-connection tap changes only the existing canonical browser's scope.
    // Never interpret a friendly label as identity and never fall back to All
    // when a profile is forgotten between tap and composition.
    LaunchedEffect(scopeFocusRequest) {
        val id = scopeFocusRequest ?: return@LaunchedEffect
        val eligible = (savedProfiles.map { it.id } + protocolProfiles.map { it.id }).toSet() +
            listOfNotNull(server?.aliasScope?.let(
                EnvironmentSnapshots::serverIdOfAliasScope)?.value)
        val requested = savedProfileViewScope(id, eligible)
            ?: runCatching { EnvironmentViewScope.Only(setOf(EnvironmentId(id))) }.getOrNull()
        if (requested != null) {
            update(query.copy(scope = requested))
            reads.request(id)
        }
        // A refused/invalid view request never changes Add or remote session state.
        onScopeFocusConsumed()
    }

    // A selection and its confirmation belong to an exact authenticated UI
    // session, saved-profile roster and privacy state, not merely to a hash.
    // Preserve independent browse/sort state when a session changes, but never
    // carry an armed cross-environment Start/Stop confirmation into the next.
    val batchIdentity = access.batchIdentity(server?.authenticatedSession, privacyVisibilityRevision)
    val reviewed = CombinedReviewedView(batchIdentity, rememberUpdatedState(batchIdentity), policyRevision, privacyRevision,
        privacyVisibilityRevision)
    val capacityDialog = remember(batchIdentity) { LocalCapacityDialog() }
    capacityDialog.Host()
    val batchControls = remember(batchIdentity) { CombinedBatchViewControls() }
    val clientMove = remember { ClientBatchMoveState() }
    val nameReviews = remember(batchIdentity) { mutableMapOf<EnvironmentId, TransferNamesReviewState>() }
    // Rows are compact by default; one tap expands a row in place for quick controls.
    // Exact env|hash keys, so a recycled lazy row never expands a different transfer.
    var expandedRows by rememberSaveable { mutableStateOf(listOf<String>()) }
    val presentation = rememberCombinedEnvironmentPresentation(server?.aliasScope, serverId, savedProfiles, protocolProfiles)
    val (labels, rowLabels, hueFor) = presentation
    val disclosures = rememberSaveable(saver = CombinedBrowseDisclosures.Saver) { CombinedBrowseDisclosures() }
    // Only environments with a live list here can open a row there.
    fun openFor(key: UnifiedTransferKey): (() -> Unit)? =
        if (key.environment == EnvironmentSnapshots.LOCAL || (serverId != null && key.environment == serverId))
            ({
                detailTarget.close()
                onOpenTransfer(key)
            }) else null

    // Keyed on data only: MainActivity rebuilds the server source (and its lifecycle lambdas) each frame.
    val observedSources = remember(inventory.localFrame, inventory.localConfirmed, inventory.localRunning, inventory.localObservedAt, localPrivacy,
        server?.aliasScope, server?.transfers, server?.stale, server?.fullView, server?.observedAtEpochMillis,
        serverPrivacy, savedPrivacy, activeSavedScopes, listings,
        protocolSources.sources, now, batchControls.batchRunning, batchControls.quickRunning,
        LocalMutationFence.revision.blocksMutations()) {
        access.sources(inventory.read(), server, listings, commandInFlight = !batchControls.idle,
            localFenced = LocalMutationFence.revision.blocksMutations(), now = System.currentTimeMillis()) +
            protocolSources.sources
    }
    val liveReaders = liveProgressReaders(server?.takeIf { serverPrivacy?.mayShow == true }, serverId,
        savedProfiles.filter { activeSavedScopes[EnvironmentId(it.id)] == it.aliasScope && it.aliasScope != null },
        protocolProfiles.filter { it.environment in protocolAllowed })
    val rawSources = rememberListedSources(rememberLiveProgress(observedSources, liveReaders, refreshMode) { id ->
        if (id == serverId) server?.refresh?.invoke()
        else if (protocolSources.listings.containsKey(id)) protocolSources.reload(id)
        else reads.load(loadable.filter { it.id == id.value })
    })
    val aliasScopes = access.aliasScopes
    val availableViewEnvironments = rawSources.asSequence().filter {
        it.environment in aliasScopes && (it.environment == EnvironmentSnapshots.LOCAL ||
            it.availability == EnvironmentAvailability.LIVE || it.availability == EnvironmentAvailability.STALE)
    }.map { it.environment }.toSet()
    fun namedViewAvailable(scope: EnvironmentViewScope): Boolean = when (scope) {
        EnvironmentViewScope.All -> true
        is EnvironmentViewScope.Only -> scope.ids.isEmpty() ||
            (privacyVisibilityRevision == TransferPrivacyRuntime.visibilityRevision &&
                privacyEvidence?.current(requestedPrivacyScopes,
                    TransferPrivacyPolicyStore.revision) == true &&
                availableViewEnvironments.containsAll(scope.ids))
    }
    val sources = rememberCombinedObservedInventory(
        context, rawSources, aliasScopes, batchIdentity,
        "$privacyRevision/$policyRevision", batchScope, now)
    val mediaTitles = io.github.gamesbyian.chunks.media.rememberMediaSearchTitles().value
    val collectionMemberships = rememberCombinedCollections(context, sources, aliasScopes)
    val mediaTypes = rememberCombinedMediaTypes(sources)
    val localFactsPending = inventory.localFrame.entries.isNotEmpty() &&
        (trackerFilterNeedsLocal && !inventory.detailsRequested.allTrackers ||
            availabilitySortNeedsLocal && !inventory.detailsRequested.allAvailability)
    val searched = rememberCombinedTransferSearch(sources, query, mediaTitles, collectionMemberships, sessionView.collection,
        mediaTypes, sessionView.type, sessionView.label)
    val result = searched ?: remember(sources, query.scope) {
        UnifiedTransferCatalog.pending(sources, query.scope)
    }
    val fileInventory = remember(batchIdentity, policyRevision, privacyVisibilityRevision) { TransferFileInventory() }
    val sourcesByEnvironment = result.sources.associateBy { it.environment }
    val commands = CombinedCommandGate(access, inventory.localRunning, server, sourcesByEnvironment) { environment ->
        typedLifecycleProfiles(protocolProfiles, protocolAllowed, setOf(environment), protocolSources.registration)
            .singleOrNull()?.let(protocolOwnerCurrent) == true
    }
    val firstRun = if (enableFirstRunWelcome) canonicalFirstRunWelcome(
        noPersistedJobs = noPersistedLocalJobs,
        nativeRunning = inventory.localRunning,
        nativeConfirmed = inventory.localConfirmed,
        nativeStale = inventory.localFrame.stale || LocalMutationFence.revision.blocksMutations(),
        nativeCount = inventory.localFrame.entries.size,
        inventoryUntouched = inventory.untouched,
        hasRemoteProfile = configuredRemoteForWelcome(
            server != null, savedProfiles.isNotEmpty() || protocolProfiles.isNotEmpty(),
            hasRememberedRemoteLogin),
        restrictedView = CombinedViewPreferences.narrowingActive(query) || sessionView.narrowing,
        privacyAllowed = localPrivacy.mayShow,
        pendingExternalSource = pendingSharedMagnet || pendingSharedLink ||
            pendingSharedTorrent || readingSharedTorrent ||
            sharedTorrentError != null || recentlyAddedTransfer != null
    ) else null
    val firstRunVisible = firstRun == FirstRunWelcome.WELCOME
    val checkingFreshLocal = firstRun == FirstRunWelcome.CHECKING_DEVICE

    // Hide this window from screenshots/recents whenever a protected scope is shown.
    // Typed protocol clients count too: their rows are shown here once allowed.
    io.github.gamesbyian.chunks.privacy.SecureWindowFlag.Protect(activity, CombinedSecureWindow.required(
        local = localPrivacy,
        server = serverPrivacy,
        savedShown = savedPrivacy.filter { (id, _) -> listings[id]?.observedAtEpochMillis != null }.values,
        protocol = protocolPrivacy.values))

    val listState = listState ?: rememberLazyListState()
    // Read-only receipt-check outcomes outlive the receipts they released (#2026).
    val absentReceiptResults = remember { androidx.compose.runtime.mutableStateMapOf<ProtocolOperationReceiptOwner.Key, String>() }
    DropForgottenReceiptResults(absentReceiptResults, protocolProfiles)
    // A shared Android magnet must expose its exact destination choices even
    // when the Combined list was last visited far below its Add card. This
    // changes only the view position, never authorizes an Add or remote call.
    LaunchedEffect(pendingSharedMagnet, pendingSharedTorrent, readingSharedTorrent, sharedTorrentError) {
        // A process-restored external .torrent has no surviving URI, draft or
        // pending source. Its interruption notice is still essential: reveal
        // the same source/destination panel without replaying the old Intent.
        if (pendingSharedMagnet || pendingSharedTorrent || readingSharedTorrent ||
            sharedTorrentError != null) listState.scrollToItem(COMBINED_ADD_ITEM_INDEX)
    }
    // Reading LazyListState.layoutInfo during composition creates a feedback
    // loop: layout publishes info, composition reads it, then remeasures.
    // Capture only actual size changes and use stable scroll state for visibility.
    val viewportHeightPx = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val focusedKey = detailKey
    val latestDetailScope = rememberUpdatedState(CombinedDetailActionScope(
        server, serverId, focusedKey, localPrivacy.mayShow, serverPrivacy?.mayShow == true
    ))
    val detailProbes = remember(batchScope) { CombinedDetailProbeOwner(batchScope) }
    val probeBinding = detailProbes.bind(
        session = verifiedCombinedLifecycleOwner(server, serverId),
        environment = serverId,
        focus = focusedKey,
        authorized = server?.stale == false && serverPrivacy?.mayShow == true,
        privacyEpoch = "$privacyRevision/$policyRevision"
    )
    DisposableEffect(detailProbes, probeBinding) {
        onDispose { probeBinding?.let(detailProbes::retire) }
    }

    var recoveryActivity by rememberRecoveryStripItem(focusedKey, privacyVisibilityRevision)
    // One Remove for a list row and for Details. The choice is offered for one transfer at a time and
    // never survives leaving the app or a lock; the removal itself outlives both surfaces.
    val removalAsk = remember(batchIdentity, privacyRevision) { mutableStateOf<String?>(null) }
    val removalHost = RemovalHost(removalAsk, target = { row ->
        val environment = row.key.environment
        when {
            environment == EnvironmentSnapshots.LOCAL -> localRemoveTarget(context)[environment]
                ?.takeIf { localPrivacy.mayShow && inventory.localRunning }
                ?.let { RemovalTarget(it, local = { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }) }
            environment == serverId -> rtorrentRemoveTarget({ latestDetailScope.value.server }, serverId,
                    labels[serverId]?.withoutRemotePrefix() ?: "rTorrent")[environment]
                ?.takeIf { serverPrivacy?.mayShow == true }
                ?.let { RemovalTarget(it, rtorrent = verifiedCombinedLifecycleOwner(server, serverId),
                    serverRow = { authenticatedExactRemovalRow(row.key, latestDetailScope.value.server, serverId) }) }
            else -> typedRemoveTargets(typedLifecycleProfiles(protocolProfiles, protocolAllowed, setOf(environment),
                    protocolSources.registration), labels, { protocolOwnerCurrent(it) }, protocolSources.registration)[environment]
                ?.let { RemovalTarget(it, refresh = { protocolSources.reload(environment) }) }
        }
    }, privacyScope = { key ->
        when (key.environment) {
            EnvironmentSnapshots.LOCAL -> localPrivacyScope
            serverId -> serverPrivacyScope
            else -> protocolPrivacyScopes[key.environment]
        }
    }, start = { row, target, deleteFiles -> TransferRemovals.start(context, row, target, deleteFiles) },
        explain = { recoveryActivity = StripItem("removal", it, false, justNow = true) })
    CloseRemovedDetails(focusedKey) { detailTarget.close() }
    var protocolActionActivity by rememberRecoveryStripItem(focusedKey, privacyVisibilityRevision)
    val batchRecovery = rememberRecoveryStripItem(batchIdentity, privacyVisibilityRevision)
    val naming = rememberAutoNaming()
    val activityItems = combinedTransferActivity(appActivity, addActivityByEnvironment, addReveal, onReviewAdd,
        aliasScopes.keys, labels, rowLabels, listRefresh, sources, sourcesByEnvironment, batchControls,
        localPrivacy.mayShow, listOfNotNull(naming.report, recoveryActivity, batchRecovery.value, protocolActionActivity))

    val listScope = CombinedListScope(sources, server, serverId, labels, rowLabels, aliasScopes, protocolProfiles, protocolAllowed,
        protocolSources, protocolOwnerCurrent)
    val listCommands = CombinedListCommands(context, batchScope, batchControls, capacityDialog, reviewed, listScope) {
        latestDetailScope.value.server
    }
    val quickStartStop: @Composable (UnifiedTransferObservation, Modifier, Boolean) -> Unit = { row, cell, compact ->
        QuickStartStop(row, cell, compact, commands, batchControls, listCommands::startOrStop)
    }
    if (focusedKey == null || split) {
    // The same measured Transfers / Add / Options footer as the local device and
    // rTorrent lists. Each action only moves within this view: Add leads to
    // the explicit destination choices, never to an inferred environment.
    val textSelection = remember(batchIdentity, query.scope, query.filter, query.search) { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(textSelection.value) { textSelection.value = false }
    // Presentation only. Leaving the list closes the revealed row.
    val swipedRow = remember(batchIdentity) { SwipedRow() }
    fun openRowReview(row: UnifiedTransferObservation, review: TransferRowReview) =
        detailTarget.openReview(row, review, swipedRow, removalHost)
    val pins = rememberTransferPins()
    val showTransferRow: @Composable (UnifiedTransferObservation) -> Unit = { row ->
        Box(Modifier.transferCardSpacing(10.dp)) {
            val source = sourcesByEnvironment[row.key.environment]
            if (textSelection.value) {
                val reviewedQuery = query
                val profile = protocolProfiles.singleOrNull { it.environment == row.key.environment }
                CombinedInventoryTextRow(row, rowLabels[row.key.environment].orEmpty(), source,
                    session = latestDetailScope, protocol = profile, protocolCurrent = protocolOwnerCurrent,
                    selectionCurrent = {
                        textSelection.value && query == reviewedQuery &&
                            reviewed.mayShow()
                    })
            } else {
            val pin = pins.of(row, { reviewed.mayAct() }, failed = removalHost.explain)
            TransferRowSwipe(rowKeyText(row.key), row.displayName, swipedRow,
                enabled = !batchControls.selecting && !batchControls.findingFiles,
                available = commands.ready(row.key), removal = SwipeRemoval(removalHost, row), pin = pin,
                onReview = { openRowReview(row, it) }) {
                CombinedTransferRow(row, labels[row.key.environment].orEmpty(), hueFor(row.key.environment),
                    visibleEnvironmentLabel = rowLabels[row.key.environment],
                    source = source,
                    selection = if (batchControls.findingFiles) row.key in batchControls.fileSelection else if (batchControls.selecting) row.key in batchControls.selected else null,
                    onSelect = { on ->
                        if (batchControls.findingFiles) batchControls.fileSelection = if (on) batchControls.fileSelection + row.key else batchControls.fileSelection - row.key
                        else if (batchControls.selecting) batchControls.selected = if (on) batchControls.selected + row.key else batchControls.selected - row.key
                    },
                    onDetails = {
                        DetailsShortcut.forget()
                        detailTarget.open(row.key)
                    },
                    expanded = rowKeyText(row.key) in expandedRows,
                    onToggleExpanded = if (batchControls.selecting || batchControls.findingFiles) null else ({
                        val id = rowKeyText(row.key)
                        expandedRows = if (id in expandedRows) expandedRows - id else expandedRows + id
                    }),
                    actions = Modifier.transferRowActions(!batchControls.selecting && !batchControls.findingFiles, pin) { openRowReview(row, it) },
                    controls = if (batchControls.selecting || batchControls.findingFiles) null else ({ expanded ->
                        TransferRowControls(row, expanded, fresh = source?.canClaimCompleteLiveInventory == true,
                            connected = commands.ready(row.key),
                            recheck = rowRecheck(row, commands.ready(row.key),
                                running = batchControls.quickRunning == row.key && batchControls.quickRecheck,
                                busy = batchControls.quickRunning != null || batchControls.batchRunning ||
                                    TransferRemovals.run(row.key)?.phase == RemovalPhase.RUNNING),
                            onRecheck = { listCommands.recheck(row) },
                            notes = listOfNotNull(commands.blocked(row)) + batchControls.quickResults[row.key].orEmpty(),
                            open = { section ->
                                DetailsShortcut.open(row.key, section)
                                detailTarget.open(row.key)
                            }) { cell -> quickStartStop(row, cell, true) }
                    }),
                    presentation = query.rowPresentation,
                    onStartSelection = if (!batchControls.selecting && !batchControls.findingFiles && batchControls.idle) ({
                        if (reviewed.mayShow() && batchControls.idle && !batchControls.selecting && !batchControls.findingFiles) {
                            batchControls.toggleSelecting()
                            batchControls.selected = setOf(row.key)
                        }
                    }) else null)
            }
            }
        }
    }
    val highlight = remember { RevealHighlight() }
    if (addReveal != null && addReveal.target != null && fileMode) LaunchedEffect(addReveal.target) { fileMode = false }
    if (addReveal != null && !fileMode) RevealAddedTransfer(addReveal, highlight, listState,
        rowKeys = searched?.let { combinedRowKeys(query, it, mediaTypes.takeIf { sessionView.byType }) },
        listed = { listedKey(it, sources) },
        shown = { key -> result.transfers.any { it.key == key } },
        hidden = { key -> key.environment in aliasScopes &&
            combinedAddedTransferHidden(key, sources, result.transfers.map { it.key }) },
        reason = { key -> hiddenBy(key, sources, query, sessionView.narrowing, environmentToggleName(key.environment, rowLabels[key.environment] ?: tr("combined_transfers_screen.its_client",
            "its client"))) },
        view = listOf(query, sessionView.collection, disclosures.showingViewOptions),
        reload = { id -> if (id == serverId) server?.refresh?.invoke()
            else if (id != EnvironmentSnapshots.LOCAL) protocolSources.reload(id) })
    Column(Modifier.fillMaxSize().testTag("transfers-list-pane").dismissesSwipe(swipedRow)) {
    val activeListState = if (fileMode) fileListState else listState
    val showBackToTop = rememberReturnToTop(
        activeListState, result.transfers.isNotEmpty() && !firstRunVisible && !checkingFreshLocal, viewportHeightPx
    )
    ListRefreshBox(listRefresh, Modifier.weight(1f).chunkCanvas()) {
        LazyColumn(Modifier.fillMaxSize().testTag(ChunksSemantics.TRANSFERS_SCREEN).semantics { paneTitle = tr("common.transfers",
            "Transfers") }
                .onSizeChanged { viewportHeightPx.intValue = it.height },
            state = activeListState, contentPadding = PaddingValues(start = ScreenInset, end = ScreenInset, top = 8.dp, bottom = if (!highlight.room) LIST_END
                else with(androidx.compose.ui.platform.LocalDensity.current) { viewportHeightPx.intValue.toDp() }.coerceAtLeast(LIST_END)),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // The global wordmark and footer already supply location and navigation.
        if (showNavigationFooter) item {
            CombinedTransfersHeader(onBack)
        }
        // A typed client's own view (exactly one typed client selected): its privacy gate.
        // While locked, the client's rows are already hidden by its privacy decision; this
        // item offers the unlock and, once unlocked, its Privacy & authentication controls.
        CombinedProtocolGate.forView(query.scope, protocolProfiles, protocolPrivacyScopes)?.let { gate ->
            item(key = "protocol-privacy-gate") {
                io.github.gamesbyian.chunks.privacy.ProtocolTransferPrivacyGate(
                    scope = gate.privacyScope, clientKind = gate.clientKind,
                    onBack = { update(query.copy(scope = EnvironmentViewScope.All)) },
                    exitOnDispose = false) {}
            }
        }

        if (firstRunVisible) {
            item(key = "canonical-fresh-welcome") {
                NoTransfersWelcome(
                    onAdd = onWelcomeAdd ?: onAddToLocal ?: onOpenLocal,
                    onConnections = onConnections
                )
            }
        } else if (checkingFreshLocal) {
            item(key = "canonical-fresh-probe") {
                Text(tr("combined_transfers_screen.checking_transfers_on_this_device", "Checking transfers on this device…"),
                    style = MaterialTheme.typography.bodyMedium)
            }
        } else {
        // Add lives in its own destination when this is the app's primary list.
        // A shared source still surfaces a target choice, never auto-submits.
        if (showNavigationFooter || pendingSharedMagnet || pendingSharedTorrent ||
            readingSharedTorrent || sharedTorrentError != null) item(key = COMBINED_ADD_ITEM_KEY) {
            CombinedAddActions(
                serverLabel = serverId?.let { labels[it] },
                hasOtherSavedServers = savedProfiles.any { EnvironmentId(it.id) != serverId } ||
                    protocolProfiles.isNotEmpty(),
                onOpenLocal = onAddToLocal ?: onOpenLocal,
                onAddToRemoteClient = onAddToRemoteClient,
                pendingSharedMagnet = pendingSharedMagnet,
                pendingSharedLink = pendingSharedLink,
                pendingSharedTorrent = pendingSharedTorrent,
                readingSharedTorrent = readingSharedTorrent,
                sharedTorrentError = sharedTorrentError,
                localHue = hueFor(EnvironmentSnapshots.LOCAL),
                serverHue = serverId?.let { hueFor(it) }
            )
        }
        // One persistent row of environment toggles, always visible above the list: no
        // Filters panel, Apply or Hide step. Each toggles only its own environment.
        if (!firstRunVisible) item(key = "environment-toggles") {
            CombinedEnvironmentToggles(labels, rowLabels, sources, query.scope, hueFor) { change ->
                // Read again at each tap: two quick taps must build on each other.
                update(query.copy(scope = change(query.scope)))
            }
        }
        if (localPrivacy.mayShow && inventory.savingProblem != null) item(key = "local-saving-problem") {
            LocalSavingNotice(inventory.savingProblem)
        }
        // One compact row: live search plus disclosure controls, following
        // the environment chips. Batch and filter panels are still the same
        // exact-account safety-gated sections; these icons only reveal them.
        item(key = TOOLBAR_KEY) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (textSelection.value) {
                    TransferTextSelectionButton(active = true) { textSelection.value = false }
                } else {
                    TransfersInlineToolbar(
                        search = if (fileMode) fileQuery else query.search,
                        onSearchChange = {
                            if (fileMode) fileQuery = it.take(SelectedFileSearch.MAX_QUERY_LENGTH)
                            else update(query.copy(search = it), saveView = false)
                        },
                        refreshing = listRefresh.active,
                        onRefresh = listRefresh::start,
                        filtersActive = transferFiltersActive(query, sessionView),
                        onFilters = { disclosures.showingViewOptions = true },
                        selecting = batchControls.selecting,
                        selected = batchControls.selected.size,
                        selectingEnabled = !fileMode && batchControls.idle,
                        onSelecting = batchControls::toggleSelecting,
                        highlight = highlight, fileMode = fileMode
                    ) {
                        AutoNameButton(naming, !fileMode) {
                            if (searched == null) null else NamingView(result.transfers, aliasScopes) {
                                reviewed.mayShow()
                            }
                        }
                    }
                    TransferToolButtons(fileMode, onFilesMode = { fileMode = it },
                        onTasks = {
                            fileMode = false
                            val on = !batchControls.findingFiles
                            batchControls.leave()
                            batchControls.findingFiles = on
                        },
                        onDiscover = onDiscover, onShortcuts = { disclosures.tool = TransferTool.SHORTCUTS },
                        onSelectText = if (!batchControls.idle || result.transfers.isEmpty()) null
                            else ({ batchControls.leave(); disclosures.tool = TransferTool.NONE; textSelection.value = true }),
                        onNames = { disclosures.tool = if (disclosures.tool == TransferTool.NAMES) TransferTool.NONE else TransferTool.NAMES },
                        onDevice = onOpenLocal)
                }
            }
        }
        if (fileMode) {
            item(key = "unified-files") {
                val fileRows = remember(sources, query.scope) {
                    sources.filter { environmentVisible(query.scope, it.environment) }.flatMap { it.transfers }
                }
                CombinedSelectedFileSearch(emptySet(), fileRows, sourcesByEnvironment, rowLabels, server, serverId,
                    localPrivacy.mayShow, serverPrivacy?.mayShow == true, protocolProfiles, protocolAllowed,
                    protocolOwnerCurrent, protocolSources.listings,
                    viewWitness = listOf(batchIdentity, query.scope, policyRevision, privacyVisibilityRevision),
                    viewStillCurrent = {
                        fileMode && reviewed.mayShow()
                    },
                    priorityRun = batchControls.filePriority, priorityScope = batchScope, priorityOwnerCurrent = { false },
                    onOpen = { key -> detailTarget.open(key) },
                    query = fileQuery, inventory = fileInventory,
                    includedClientsUnavailable = result.sources.any { !it.canClaimCompleteLiveInventory },
                    privacyScopes = protocolPrivacyScopes + listOfNotNull(serverId?.let { it to serverPrivacyScope }))
            }
            return@LazyColumn
        }
        // Stays while cards are being chosen: taking it away then would move them.
        if (!firstRunVisible && !textSelection.value && environmentVisible(query.scope, EnvironmentSnapshots.LOCAL) &&
            namedViewAvailable(WeeklyTransferReview.local)) item(key = "local-weekly-review") {
            val local = sources.singleOrNull { it.environment == EnvironmentSnapshots.LOCAL }
            if (local != null) WeeklyReview(local) { filter ->
                if (namedViewAvailable(WeeklyTransferReview.local)) {
                    sessionView.showAll()
                    update(query.copy(scope = WeeklyTransferReview.local, filter = filter, search = ""))
                }
            }
        }
        if (batchControls.findingFiles && !batchControls.batchRunning && batchControls.quickRunning == null) {
            item(key = "selected-file-search-selection") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("combined_transfers_screen.select_transfers_to_save_a_task_preview",
                        "Select transfers to save a task, preview Smart Routing or choose file priorities."), style = MaterialTheme.typography.bodyMedium)
                    val chosen = batchControls.fileSelection.toSet()
                    val viewed = query
                    androidx.compose.runtime.key(aliasScopes, policyRevision, privacyVisibilityRevision) {
                        RoutingInventoryPreview(chosen, result.transfers, sourcesByEnvironment, labels)
                        MultiJobTasksPanel(chosen, result.transfers, sourcesByEnvironment, aliasScopes, rowLabels,
                            current = {
                                batchControls.findingFiles && !batchControls.selecting &&
                                    !batchControls.batchRunning && batchControls.quickRunning == null &&
                                    chosen == batchControls.fileSelection && query == viewed &&
                                    reviewed.mayShow()
                            },
                            open = { key ->
                                batchControls.findingFiles = false
                                batchControls.fileSelection = emptySet()
                                detailTarget.open(key)
                            })
                    }
                    Text(tr("combined_transfers_screen.selected", "{fileSelectionCount} selected", batchControls.fileSelection.size), style = MaterialTheme.typography.titleSmall)
                    SelectAllForFileSearch(batchControls.fileSelection, result.transfers) { batchControls.fileSelection = it }
                    if (batchControls.fileSelection.isNotEmpty()) OutlinedButton(onClick = { batchControls.fileSelection = emptySet() },
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("combined_transfers_screen.clear_file_selection",
                            "Clear file selection")) }
                }
            }
        }
        if (searched != null && batchControls.findingFiles && batchControls.fileSelection.isNotEmpty() && !batchControls.batchRunning && batchControls.quickRunning == null) {
            item(key = "selected-file-search") {
                val searchSelection = batchControls.fileSelection.toSet()
                val searchQuery = query
                CombinedSelectedFileSearch(
                    selected = searchSelection,
                    visible = result.transfers,
                    sources = sourcesByEnvironment,
                    labels = rowLabels,
                    server = server,
                    serverId = serverId,
                    localAllowed = localPrivacy.mayShow,
                    serverAllowed = serverPrivacy?.mayShow == true,
                    protocolProfiles = protocolProfiles,
                    protocolAllowed = protocolAllowed,
                    protocolOwnerCurrent = protocolOwnerCurrent,
                    protocolListings = protocolSources.listings,
                    viewWitness = listOf(batchIdentity, searchQuery, policyRevision, privacyVisibilityRevision),
                    viewStillCurrent = {
                        batchControls.findingFiles && !batchControls.selecting && !batchControls.batchRunning && batchControls.quickRunning == null &&
                            batchControls.fileSelection == searchSelection && query == searchQuery &&
                            reviewed.mayShow()
                    },
                    priorityRun = batchControls.filePriority,
                    priorityScope = batchScope,
                    priorityOwnerCurrent = {
                        reviewed.mayAct()
                    },
                    onOpen = { key ->
                        // Do not retain private search terms or selection when leaving the search task.
                        batchControls.findingFiles = false
                        batchControls.fileSelection = emptySet()
                        detailTarget.open(key)
                    }
                )
            }
        }
        if (disclosures.tool == TransferTool.NAMES && !textSelection.value) combinedNameReviews(
            result.sources.filter { it.environment != EnvironmentSnapshots.LOCAL && it.environment != serverId },
            aliasScopes, labels, nameReviews, batchScope, snapshotRevision = privacyVisibilityRevision.toLong()) {
            reviewed.mayShow()
        }
        // Inventory count and aggregate live speeds belong together ABOVE the
        // transfer rows, not at the end of the list. Preserve incomplete-source
        // and unknown-rate caveats rather than inventing a precise total.
        item(key = "combined-compact-count") {
            if (searched == null) TransferSearchPending()
            else Text(combinedCompactSummaryText(
                shown = result.transfers.size,
                inSelectedEnvironments = result.sources.sumOf { it.transfers.size },
                totals = io.github.gamesbyian.chunks.model.UnifiedTransferTotals.of(result),
                incompleteOrStale = result.hasIncompleteOrStaleSource,
                includedClients = includedClientCount(result)
            ), style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactTotals(
                io.github.gamesbyian.chunks.model.UnifiedTransferTotals.of(result)))
        }
        // A local-only cold launch can have no running native engine, even
        // when saved jobs await explicit restoration. Never call that state
        // "zero transfers". Offer the existing source review without starting
        // an engine, choosing a Place or authorizing an Add.
        if (server == null && savedProfiles.isEmpty() && protocolProfiles.isEmpty() &&
            onAddToLocal != null &&
            result.transfers.isEmpty() && !CombinedViewPreferences.narrowingActive(query) && !sessionView.narrowing) {
            item(key = "combined-first-local-intake") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EmptyListArt()
                    Text(tr("common.transfers_on_this_device", "Transfers on this device"),
                        style = MaterialTheme.typography.titleMedium)
                    Text(localOnlyEmptyInventoryMessage(
                        sourcesByEnvironment[EnvironmentSnapshots.LOCAL]
                            ?.canClaimCompleteLiveInventory == true),
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = onAddToLocal,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        GlyphLabel(R.drawable.chunks_glyph_add, tr("combined_transfers_screen.review_a_new_torrent_on_this_device",
                            "Review a new torrent on this device"))
                    }
                }
            }
        }
        // Even when a saved subset or a filter hides every row, the way back
        // remains visible without finding an offscreen chip or opening Settings.
        // This changes presentation only, never an Add destination or command target.
        if (searched != null && !localFactsPending && result.transfers.isEmpty() &&
            (CombinedViewPreferences.narrowingActive(query) || sessionView.narrowing)) {
            item(key = "recover-empty-combined-view") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("combined_transfers_screen.no_transfers_to_show_in_this_view",
                        "No transfers to show in this view. Locked or offline clients may still need attention."),
                        style = MaterialTheme.typography.bodySmall)
                    if (query.filter != UnifiedTransferFilter.ALL ||
                        query.scope != EnvironmentViewScope.All) {
                        Text(
                            tr("combined_transfers_screen.new_downloads_may_be_hidden_by_this",
                                "New downloads may be hidden by this view. Show all transfers clears view filters, not your Add " +
                                "destination."),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedButton(
                        onClick = { showAllTransfers() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text(tr("combined_transfers_screen.show_all_transfers", "Show all transfers")) }
                }
            }
        }
        if (localFactsPending) item(key = "reading-local-row-facts") {
            Text(tr("combined_transfers_screen.reading_transfer_details_on_this_device", "Reading transfer details on this device…"), style = MaterialTheme.typography.bodySmall)
        }
        combinedGroupedTransferRows(query, result, labels, hueFor, { row ->
            RevealedCard(row.key, highlight) { showTransferRow(row) }
        }, mediaTypes.takeIf { sessionView.byType })
        // #2026: retained typed-client receipts whose job is no longer listed
        // cannot be reached from Details. Offer only their read-only check,
        // and only from a privacy-visible, complete, current inventory.
        val localReceiptId = EnvironmentSnapshots.LOCAL.value
        val localReceiptEngine = LocalEngineHolder.current()
        val localReceiptSource = if (localReceiptEngine != null && localPrivacy.mayShow &&
            sourcesByEnvironment[EnvironmentSnapshots.LOCAL]?.canClaimCompleteLiveInventory == true) {
            ProtocolReceiptCheckSource(localReceiptId, tr("common.this_device_2", "This device"),
                listedHashes(sourcesByEnvironment.getValue(EnvironmentSnapshots.LOCAL).transfers),
                { io.github.gamesbyian.chunks.rpc.ClientOperations(LocalTorrentClient.forApp(context)) }, {
                mayRestoreLocal.value() && LocalEngineHolder.current() === localReceiptEngine &&
                    !LocalMutationFence.revision.blocksMutations()
            })
        } else null
        if (localReceiptSource != null && localReceiptEngine != null &&
            result.sources.any { it.environment == EnvironmentSnapshots.LOCAL }) {
            item(key = "local-returned-magnets") {
                CombinedMagnetRecovery(localReceiptEngine, mayRestoreLocal)
            }
        }
        val receiptSources = listOfNotNull(localReceiptSource, rtorrentReceiptSource(server, serverId,
            serverPrivacy?.mayShow == true) { latestDetailScope.value.server }) +
            protocolReceiptSources(protocolProfiles, protocolAllowed, protocolSources, protocolOwnerCurrent)
        // A privacy-locked profile's earlier outcomes stay retained, never shown.
        val visibleReceiptProfiles = protocolProfiles.filter { it.environment in protocolAllowed }.map { it.id }.toSet()
        val receiptResultVisible: (ProtocolOperationReceiptOwner.Key) -> Boolean =
            { it.profileId in visibleReceiptProfiles || it.profileId == serverId?.value && serverPrivacy?.mayShow == true || (it.profileId == localReceiptId && localPrivacy.mayShow) }
        if (showAbsentReceiptsCard(ProtocolOperationReceipts.owner, receiptSources, absentReceiptResults,
                receiptResultVisible))
            item(key = "protocol-absent-receipts") {
                ProtocolAbsentReceiptsCard(receiptSources, results = absentReceiptResults,
                    onChecked = { profileId ->
                        protocolProfiles.firstOrNull { it.id == profileId }?.let { protocolSources.reload(it.environment) }
                        if (profileId == serverId?.value) server?.refresh?.invoke()
                    }, resultVisible = receiptResultVisible)
            }
        // Detailed environment status is available after the inventory, rather
        // than charging every user a tall status panel before the first row.
        item {
            CombinedSourceStatus(result, labels, disclosures, access, listings, protocolSources, refreshMode,
                privacyEvidence == null, reads::load)
        }
        // Colour choices live under Connections (each saved profile) and
        // Options > Appearance (Local and global display preference).
        // The client chips above are the only list-scope controls.
        } // genuine Welcome/probe has no management chrome or list actions
        }
        ReturnToTopControl(showBackToTop, { batchScope.launch { activeListState.returnToTop(context) } },
            Modifier.align(Alignment.BottomEnd))
        FilterTooltip(highlight)
    } // scroll viewport
    // What a selection offers is docked under the list, so choosing a card never moves the cards.
    if ((!fileMode && batchControls.selecting) || clientMove.working) SelectionDock { key(batchIdentity) {
        if (batchControls.selecting) SelectVisibleTransfers(
            batchControls, result.transfers.takeIf { searched != null }.orEmpty(), reviewed::mayShow
        )
        CombinedSelectionActions(batchControls, listCommands, listScope, reviewed, result.transfers, clientMove, batchRecovery,
            sourcesByEnvironment, serverShown = serverPrivacy?.mayShow == true,
            localUsable = localPrivacy.mayShow && !(inventory.localRunning && inventory.localFrame.stale), batchScope) {
            latestDetailScope.value
        }
    } }
    ActivityStrip(activityItems)
    if (showNavigationFooter) AuthenticatedTransfersFooter(
        optionsOpen = disclosures.showingViewOptions,
        onTransfers = {
            batchScope.launch {
                activeListState.returnToTop(context)
            }
        },
        onAdd = { batchScope.launch { listState.scrollToItem(COMBINED_ADD_ITEM_INDEX) } },
        onOptions = {
            textSelection.value = false
            disclosures.showingViewOptions = true
        },
        onConnections = onConnections,
        addDescription = tr("combined_transfers_screen.choose_where_to_add_a_torrent", "Choose where to add a torrent")
    )
    if (disclosures.showingViewOptions) TransferViewModal(query, sessionView, mediaTypes, collectionMemberships, result.sources, labels,
        ::namedViewAvailable, onDismiss = { disclosures.showingViewOptions = false }) {
        disclosures.showingViewOptions = false
        update(it)
    }
    if (disclosures.tool == TransferTool.SHORTCUTS) TransferShortcutsModal(
        resolve = { keys ->
            if (privacyVisibilityRevision != TransferPrivacyRuntime.visibilityRevision ||
                privacyEvidence?.current(requestedPrivacyScopes, TransferPrivacyPolicyStore.revision) != true) emptyMap()
            else TransferShortcuts.resolve(keys.filter { it.environment in aliasScopes }, sources, System.currentTimeMillis())
        },
        label = { environment -> labels[environment] ?: tr("common.client", "Client") },
        onDismiss = { disclosures.tool = TransferTool.NONE }) { key ->
        disclosures.tool = TransferTool.NONE
        detailTarget.open(key)
    }
    } // measured footer + viewport
    }
    if (focusedKey != null) {
        CombinedDetailsFrame(server, savedProfiles, protocolProfiles, protocolOwnerCurrent, access, privacy, protocolSources,
            sources, sourcesByEnvironment, commands, presentation, inventory, batchControls, disclosures, removalHost,
            detailProbes, probeBinding, latestDetailScope, activityItems, ::openFor, quickStartStop)
            .CombinedDetailsPane(focusedKey, detailTarget, onOpenLocal, onAddToLocal, onConnections, showNavigationFooter && !split,
                onRecovery = { recoveryActivity = it }, onOperation = { protocolActionActivity = it },
                onClientLimitSettings = onClientLimitSettings, onSeedingRules = onSeedingRules,
                showActivityStrip = !split)
    }
}

internal fun splitTransferDetails(widthDp: Int, fontScale: Float): Boolean =
    widthDp >= 900 * fontScale.coerceAtLeast(1f)

@Composable
private fun combinedTransferActivity(
    appActivity: List<StripItem>,
    addReceipts: List<Pair<EnvironmentId, StripItem>>,
    reveal: AddReveal?,
    review: (EnvironmentId) -> Unit,
    visible: Set<EnvironmentId>,
    labels: Map<EnvironmentId, String>,
    rowLabels: Map<EnvironmentId, String>,
    refresh: ListRefresh,
    sources: Collection<EnvironmentTransferSnapshot>,
    byEnvironment: Map<EnvironmentId, EnvironmentTransferSnapshot>,
    controls: CombinedBatchViewControls,
    localMayShow: Boolean,
    /** What the person just did here, newest concerns first. */
    own: List<StripItem>
): List<StripItem> {
    val added = addedStripItem(reveal, { id ->
        if (id in visible) environmentToggleName(id, rowLabels[id] ?: labels[id].orEmpty()) else null
    }, review)
    val quick = controls.quickRunning?.let { key ->
        byEnvironment[key.environment]?.transfers?.firstOrNull { it.key == key }?.displayName ?: "a transfer"
    }
    return appActivity + addReceipts.mapNotNull { (environment, item) ->
        item.takeIf { environment in visible }
    } + own + listOfNotNull(added) + transferActivity(refresh, TransferRemovals.runs.toList(), sources,
        visible = visible::contains, batchRunning = controls.batchRunning, quickName = quick,
        priority = controls.filePriority, localChange = localMayShow && LocalDetailsRuns.running.isNotEmpty())
}

/**
 * Own the presentation-only alias read and authorized media inventory feed.
 * The caller supplies only the already observed inventory and exact visible owner scopes.
 * Keep the fallback media session and its current authorization witness in one composition group.
 */

@Composable
private fun rememberCombinedObservedInventory(
    context: Context,
    rawSources: List<EnvironmentTransferSnapshot>,
    aliasScopes: Map<EnvironmentId, String>,
    batchIdentity: CombinedBatchIdentity,
    mediaPrivacyEpoch: String,
    batchScope: kotlinx.coroutines.CoroutineScope,
    now: Long
): List<EnvironmentTransferSnapshot> {
    RecordSeenChanges(rawSources)
    RecordProgressChunks(rawSources)
    val aliasRequests = remember(rawSources, aliasScopes) {
        CombinedAliasProjection.requests(rawSources, aliasScopes)
    }
    val currentAliases = rememberCombinedInventoryAliases(context, aliasRequests, batchIdentity)
    val sources = remember(rawSources, aliasScopes, currentAliases) {
        CombinedAliasProjection.apply(rawSources, aliasScopes, currentAliases)
    }
    SettleAbsentClientMoves(sources)
    // All currently observed, unlocked local + remote jobs enter one backend, independent
    // of the chosen tab, search/filter or composed LazyColumn rows. Exact owner scope,
    // observation generation and transfer identity are captured with each inventory.
    val mediaController = io.github.gamesbyian.chunks.media.LocalTransferMediaController.current
    val mediaGraph = remember(context) { io.github.gamesbyian.chunks.media.ChunksMedia.get(context) }
    // Privacy lifecycle/policy revisions break stale provider authority even if
    // the same account/title later reappears after lock and unlock.
    // Fresh inventory timestamps do not restart the unchanged ongoing work.
    val mediaSnapshot = remember(rawSources, aliasScopes, mediaPrivacyEpoch) {
        io.github.gamesbyian.chunks.media.AuthorizedMediaInventorySnapshot.build(
            rawSources, aliasScopes, mediaPrivacyEpoch)
    }
    // The activity-lifetime host (#1453) keeps working on the last fed inventory after this
    // screen unmounts and runs the connectivity/retry heartbeat itself. This screen only
    // feeds it. Without a host (isolated screen tests), fall back to a screen-owned session
    // with the same witness so no second executor or unauthorized pass can appear.
    val mediaHost = io.github.gamesbyian.chunks.media.LocalMediaInventoryHost.current
    val currentMediaSnapshot = rememberUpdatedState(mediaSnapshot)
    var mediaSession by remember(mediaGraph, mediaController, mediaHost) {
        mutableStateOf<io.github.gamesbyian.chunks.media.MediaInventoryEnrichmentSession?>(null)
    }
    // Creating/closing the fallback session is an effect; composition itself does no I/O.
    DisposableEffect(mediaGraph, mediaController, mediaHost, batchScope) {
        val owned = if (mediaHost == null) mediaController?.let {
            mediaGraph.openInventorySession(batchScope, it)
        } else null
        mediaSession = owned
        onDispose {
            owned?.close()
            if (mediaSession === owned) mediaSession = null
        }
    }
    LaunchedEffect(mediaHost, mediaSession, mediaSnapshot) {
        if (mediaHost != null) mediaHost.feed(mediaSnapshot)
        else mediaSession?.replace(mediaSnapshot) { key ->
            // Never accept the historical lookup's cached authorization: compare against
            // the current privacy/profile scope, fresh source and exact job membership.
            mediaSnapshot.stillAuthorizes(key, currentMediaSnapshot.value)
        }
    }
    // Fallback only: reuse the existing 10s source-status ticker, without creating a second
    // inventory worker. Connectivity/metering/power changes retry immediately; a sparse
    // 30-minute heartbeat also notices expired provider negative-cache and image-failure TTLs.
    val mediaNetworkChanges = remember(mediaSession) {
        io.github.gamesbyian.chunks.media.MediaNetworkChangeTracker()
    }
    val mediaRetryHeartbeat = remember(mediaSession) {
        io.github.gamesbyian.chunks.media.MediaInventoryRetryHeartbeat()
    }
    LaunchedEffect(mediaSession, now) {
        val active = mediaSession ?: return@LaunchedEffect
        val net = withContext(Dispatchers.IO) { mediaGraph.currentNetworkState() }
        val networkChanged = mediaNetworkChanges.changedAfterFirstObservation(net)
        val retryDue = mediaRetryHeartbeat.shouldRefresh(android.os.SystemClock.elapsedRealtime())
        // The controller remains the one lookup engine; it rechecks exact-key
        // exclusion, third-party consent, source authorization and retry TTL.
        if (networkChanged || retryDue) active.refresh()
    }
    return sources
}

internal fun availableMoveTargets(
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    aliasScopes: Map<EnvironmentId, String>, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean
) =
    protocolProfiles.filter {
        it.operations != null && it.environment in protocolAllowed
    }.distinctBy { it.id }.map {
        ProtocolMoveTarget(it.id, it.label, aliasScopes[it.environment],
            connectionWitness = it.identityWitness, ownerCurrent = { protocolOwnerCurrent(it) },
            host = it.host, createOperations = requireNotNull(it.operations))
    }

/** aria2 and BiglyBT take a copied job through their own Add, always stopped. They are no connection to an existing job. */
internal fun addOnlyMoveTargets(
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    aliasScopes: Map<EnvironmentId, String>, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean
) = protocolProfiles.filter { it.operations == null && it.addOnly != null && it.environment in protocolAllowed }
    .distinctBy { it.id }.map {
        ProtocolMoveTarget(it.id, it.label, aliasScopes[it.environment],
            connectionWitness = it.identityWitness, ownerCurrent = { protocolOwnerCurrent(it) }, host = it.host,
            addOnly = true, copyNote = if (it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT)
                tr("combined_transfers_screen.takes_a_copy_from_a_client_that",
                    "{label} takes a copy from a client that shares the .torrent file, and adds it stopped.",
                    it.label)
            else tr("combined_transfers_screen.adds_a_copy_stopped_in_its_default",
                "{label} adds a copy stopped, in its default folder.",
                it.label),
            createOperations = requireNotNull(it.addOnly))
    }

/** Read-only facts of one listed BiglyBT job. Its reports are bound to the read that listed it. */
internal fun biglyReadConnection(profile: CombinedReadOnlyProtocolProfile, sources: CombinedProtocolSources, hash: String,
                                ownerCurrent: () -> Boolean): ProtocolMoveTarget? {
    val reports = sources.listings[profile.environment]?.takeIf { it.witness == profile.identityWitness }?.biglyReports ?: return null
    val job = reports.snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == hash } ?: return null
    return ProtocolMoveTarget(profile.id, profile.label, connectionWitness = profile.identityWitness, ownerCurrent = ownerCurrent) {
        io.github.gamesbyian.chunks.rpc.ClientOperations(BiglyBtLifecycleClient(reports, job))
    }
}

/** The saved clients whose complete, current list can check a request that left it. */
private fun protocolReceiptSources(
    profiles: List<CombinedReadOnlyProtocolProfile>, allowed: Set<EnvironmentId>, sources: CombinedProtocolSources,
    ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean
): List<ProtocolReceiptCheckSource> = profiles.mapNotNull { profile ->
    if (profile.environment !in allowed) return@mapNotNull null
    val listing = sources.listings[profile.environment]
        ?.takeIf { it.witness == profile.identityWitness } ?: return@mapNotNull null
    val snapshot = listing.snapshot?.takeIf { it.canClaimCompleteLiveInventory } ?: return@mapNotNull null
    val aria = listing.ariaRegistration
    val bigly = listing.biglyReports?.takeIf {
        profile.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT
    }
    if (aria == null && profile.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.ARIA2 &&
        profile.addOnly != null && !listing.loading && !listing.failed && bigly == null) {
        // A paired inventory has no lifecycle authority. Only magnet receipts can use its Add reader.
        return@mapNotNull ProtocolReceiptCheckSource(profile.id, profile.label,
            listedHashes(snapshot.transfers), profile.addOnly, { ownerCurrent(profile) }, metadataOnly = true)
    }
    if (profile.operations == null && (listing.loading || listing.failed || bigly == null &&
            (profile.backend != io.github.gamesbyian.chunks.model.RemoteBackendKind.ARIA2 || aria == null)))
        return@mapNotNull null
    ProtocolReceiptCheckSource(profile.id, profile.label, listedHashes(snapshot.transfers),
        profile.operations, { ownerCurrent(profile) }, aria, bigly)
}

/** A removed profile's outcomes are dropped rather than kept hidden forever. */
@Composable
private fun DropForgottenReceiptResults(
    results: MutableMap<ProtocolOperationReceiptOwner.Key, String>, profiles: List<CombinedReadOnlyProtocolProfile>
) {
    val configured = profiles.map { it.id }.toSet()
    LaunchedEffect(configured) {
        results.keys.filter { it.profileId != EnvironmentSnapshots.LOCAL.value && it.profileId !in configured }
            .forEach { results.remove(it) }
    }
}

/** A request whose job has left the signed-in server's list has no Details to be checked from. */
private fun rtorrentReceiptSource(
    server: CombinedServerSource?, serverId: EnvironmentId?, visible: Boolean, latest: () -> CombinedServerSource?
): ProtocolReceiptCheckSource? {
    val remote = verifiedCombinedLifecycleOwner(server, serverId) ?: return null
    if (!visible || server == null || server.stale || !server.fullView) return null
    return ProtocolReceiptCheckSource(requireNotNull(serverId).value, "rTorrent",
        server.transfers.mapTo(mutableSetOf()) { it.hash.lowercase(java.util.Locale.ROOT) },
        { io.github.gamesbyian.chunks.rpc.ClientOperations(io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote)) },
        { verifiedCombinedLifecycleOwner(latest(), serverId) === remote })
}

/** This transient registration is never an Add, Move or automation destination. */
internal fun ariaDetailsControls(
    key: UnifiedTransferKey,
    profiles: List<CombinedReadOnlyProtocolProfile>,
    allowed: Set<EnvironmentId>,
    sources: CombinedProtocolSources,
    ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    started: Boolean?,
    current: Boolean
): (@Composable () -> Unit)? {
    if (key.environment !in allowed) return null
    val profile = profiles.singleOrNull {
        it.environment == key.environment && it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.ARIA2
    } ?: return null
    val listing = sources.listings[profile.environment]?.takeIf { it.witness == profile.identityWitness } ?: return null
    val registration = listing.ariaRegistration
    val row = registration?.snapshot?.torrents?.singleOrNull { it.infoHash == key.infoHash }
    val review = row != null && registration.awaitsReview(row)
    val removable = row?.state == io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED ||
        row?.state == io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.ERROR
    val operate: @Composable () -> Unit = {
        if (registration != null && row != null) {
            val factory = remember(registration, row) { { registration.operations(row.infoHash) } }
            ProtocolClientOperationsPanel(hash = key.infoHash, clientLabel = profile.label,
                sourceClientId = profile.id, sourceGeneration = profile.identityWitness, observedStarted = started,
                current = current && !listing.loading && !listing.failed,
                createOperations = factory, onChanged = { sources.reload(profile.environment) }, removeHosted = true,
                isOwnerCurrent = { ownerCurrent(profile) }, onRefreshList = { sources.reload(profile.environment) },
                listRefreshing = listing.loading, listRefreshFailed = listing.failed)
        }
    }
    if ((registration == null || review) && current && !listing.failed) {
        return {
            OnDetailsDashboard { AriaMetadataReceipt(profile, key.infoHash) { !listing.loading && ownerCurrent(profile) } }
            val observed = listing.snapshot?.transfers?.singleOrNull { it.key == key }
            if (observed != null && observed.metadataPending != true && started != null) {
                androidx.compose.runtime.key(profile.identityWitness, key, started) {
                    AriaHeldSelection(profile, key.infoHash, !listing.loading, started,
                        { sources.reload(profile.environment) }) { ownerCurrent(profile) }
                }
            } else if (observed?.metadataPending == true && started != null && observed.hasError != true) {
                androidx.compose.runtime.key(profile.identityWitness, key, listing.snapshot) {
                    OnDetailsDashboard { AriaPendingMetadata(profile, key.infoHash, started, { sources.reload(profile.environment) }) {
                        !listing.loading && ownerCurrent(profile)
                    } }
                }
            } else if (!removable) OnDetailsDashboard { Text(tr("combined_transfers_screen.check_metadata_in_aria2_chunks_cannot_start",
                "Check metadata in aria2. Chunks cannot start payload from this inventory.")) }
            if (removable) operate()
        }
    }
    if (registration == null || row == null) return null
    return {
        if (row.magnetGid != null) OnDetailsDashboard { AriaMetadataReceipt(profile, key.infoHash) { !listing.loading && ownerCurrent(profile) } }
        OnDetailsDashboard { Text(tr("combined_transfers_screen.start_can_allocate_files_start_directly_on",
            "Start can allocate files. Start directly on an idle client or review available or full slots under a fixed limit. Stop " +
            "pauses an active job and can change queue order. Pausing a queued job needs a full queue. Other waiting jobs must be " +
            "paused. Finished jobs cannot change state here.")) }
        operate()
        if (current && !listing.loading && !listing.failed)
            InSection(DetailsSection.DIAGNOSTICS) { AriaRegistrationReports(registration, row) { ownerCurrent(profile) } }
    }
}

internal class CombinedLocalInventory {
    var localFrame by mutableStateOf(LocalInventoryFrame<LocalTransferStatus>(emptyList(), stale = false))
    var localConfirmed by mutableStateOf(false)
    var localRunning by mutableStateOf(LocalEngineHolder.current() != null)
    var localObservedAt by mutableStateOf<Long?>(null)
    var detailsRequested by mutableStateOf(LocalInventoryDetailDemand())
        private set
    var savingProblem by mutableStateOf<LocalSavingProblem?>(null)
        private set
    val untouched get() = !localRunning && !localConfirmed
    fun read() = CombinedLocalRead(localFrame, localConfirmed, localRunning, localObservedAt)

    fun accept(
        update: LocalInventoryUpdate,
        mayRestoreLocal: () -> Boolean,
        target: androidx.compose.runtime.MutableState<ArrayList<String>?>
    ) {
        val observation = update as? LocalInventoryUpdate.Observed
        val list = observation?.inventory?.transfers
        if (observation == null || list == null) {
            localFrame = localFrame.copy(stale = true)
            return
        }
        val fence = LocalMutationFence.revision
        if (!fence.isCurrent(observation.revision)) return
        localRunning = observation.inventory.enginePresent
        savingProblem = observation.inventory.savingProblem
        if (!localRunning) {
            // The engine went away: nothing here is live any more.
            localConfirmed = false
            localFrame = LocalInventoryFrame(emptyList(), stale = false)
            localObservedAt = null
            return
        }
        if (!fence.acceptObservation(observation.revision, list)) return
        if (target.value != null && localConfirmed && !localFrame.stale && mayRestoreLocal()) {
            boundLocalDetailTarget(target.value, localFrame.entries, list)?.let { target.value = it }
        }
        localFrame = LocalInventoryFrame(list, stale = false)
        detailsRequested = observation.inventory.detailsRequested
        localConfirmed = true
        localObservedAt = observation.observedAt
    }
}

@Composable
private fun ObserveLocalInventory(
    inventory: CombinedLocalInventory,
    context: android.content.Context,
    mayRestoreLocal: androidx.compose.runtime.State<() -> Boolean>,
    target: androidx.compose.runtime.MutableState<ArrayList<String>?>,
    details: androidx.compose.runtime.State<LocalInventoryDetailDemand>
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(inventory, context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            inventory.localFrame = inventory.localFrame.copy(stale = true)
            LocalScreenInventoryReader.producer.observe(context, {
                lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && mayRestoreLocal.value()
            }, details = { if (mayRestoreLocal.value()) details.value else LocalInventoryDetailDemand() }) { update ->
                inventory.accept(update, mayRestoreLocal.value, target)
            }
        }
    }
}
