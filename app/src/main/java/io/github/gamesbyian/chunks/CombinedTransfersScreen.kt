package io.github.gamesbyian.chunks

import androidx.activity.compose.LocalActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

import android.os.SystemClock
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalInventoryDetailDemand
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentCapabilities
import io.github.gamesbyian.chunks.model.EnvironmentOperation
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
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferDeviceAuthenticator
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
import io.github.gamesbyian.chunks.rpc.permitsSelection
import io.github.gamesbyian.chunks.rpc.permitsRunControl
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteStallEvidence
import io.github.gamesbyian.chunks.model.LifecycleReply
import io.github.gamesbyian.chunks.model.UnifiedBatchLifecycle
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.describe
import io.github.gamesbyian.chunks.model.toLifecycleReply
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import io.github.gamesbyian.chunks.model.EnvironmentHue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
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

/** The connected server's latest accepted list, as the server screen holds it. */
/** Ephemeral selection owner. Never save credentials, sessions or selections to instance state. */

private data class CombinedBatchViewIdentity(
    val signedInServer: EnvironmentId?,
    val authenticatedScope: String?,
    val authenticatedSession: Any?,
    val savedScopes: List<Pair<String, String?>>,
    val privacyEpoch: String,
    val localVisible: Boolean,
    val serverVisible: Boolean?,
    val savedVisibility: List<Pair<String, Boolean>>
)

private class CombinedBatchViewControls {
    var selecting by mutableStateOf(false)
    var findingFiles by mutableStateOf(false)
    var fileSelection by mutableStateOf<Set<UnifiedTransferKey>>(emptySet())
    var selected by mutableStateOf<Set<UnifiedTransferKey>>(emptySet())
    var batchRunning by mutableStateOf(false)
    var batchResult by mutableStateOf<List<String>>(emptyList())
    var quickRunning by mutableStateOf<UnifiedTransferKey?>(null)
    /** [quickRunning] is a file check rather than a Start or Stop. */
    var quickRecheck by mutableStateOf(false)
    var quickResults by mutableStateOf<Map<UnifiedTransferKey, List<String>>>(emptyMap())
    val filePriority = SelectedFilePriorityRun()
    val idle get() = !batchRunning && quickRunning == null
    val offersActions get() = selected.isNotEmpty() || !idle || batchResult.isNotEmpty()

    /** Leaves both ways of choosing cards. Runs nothing. */
    fun leave() {
        selecting = false
        selected = emptySet()
        findingFiles = false
        fileSelection = emptySet()
    }

    /** The toolbar's one tap in and out. Going out drops the selection and the last result, and runs nothing. */
    fun toggleSelecting() {
        val on = !selecting
        leave()
        selecting = on
        batchResult = emptyList()
    }
}

private class CombinedBrowseDisclosures(view: Boolean = false, tool: TransferTool = TransferTool.NONE, source: Boolean = false) {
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
        val reference = protocolAccountReference(id.value)?.let { tr("common.account", "Account {value}", it) } ?: tr("common.account_2", "Account")
        var ordinal = 1
        while (true) {
            val suffix = if (reference == tr("common.account_2", "Account") || ordinal > 1) " ($ordinal)" else ""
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

private data class CombinedEnvironmentPresentation(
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
    protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean = { true }
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    // Persistent preference reads run off the composition thread. A saved
    // snapshot cannot replace a scope/filter/search chosen while it loads.
    var query by remember {
        mutableStateOf(UnifiedTransferQuery(search = initialAddSearch ?: searchState?.value.orEmpty()))
    }
    var fileMode by rememberSaveable { mutableStateOf(false) }
    var fileQuery by remember { mutableStateOf("") }
    val fileListState = rememberLazyListState()
    var queryTouched by remember { mutableStateOf(false) }
    // A chosen collection narrows this session's view only; it is never saved with the view.
    val sessionView = rememberSaveable(saver = CombinedSessionView.Saver) { CombinedSessionView() }
    // Read the mutable query state inside each callback. A remembered updated
    // value only refreshes on recomposition, so two rapid clicks (sort key,
    // then reverse) can otherwise invert the *previous* key's direction.
    val viewPreferences = remember(context) { CombinedViewPreferences(context) }
    var viewLoaded by remember(viewPreferences) { mutableStateOf(false) }
    LaunchedEffect(viewPreferences) {
        try {
            val saved = withContext(Dispatchers.IO) { viewPreferences.load() }
            query = CombinedViewPreferences.reconcileLoadedView(query, saved, queryTouched)
                .copy(search = query.search)
            viewLoaded = true
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Unknown or unreadable persisted view cannot replace user input.
        }
    }
    fun update(next: UnifiedTransferQuery, saveView: Boolean = true) {
        queryTouched = true
        val viewChanged = saveView && (!viewLoaded || next.copy(search = query.search) != query)
        if (next.search != query.search) {
            searchState?.value = next.search
            onManualSearchEdited()
        }
        query = next
        // SharedPreferences publishes each navigation choice to memory in event order.
        if (viewChanged) viewPreferences.save(next)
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

    // A saved-connection tap changes only the existing canonical browser's scope.
    // Never interpret a friendly label as identity and never fall back to All
    // when a profile is forgotten between tap and composition.
    var explicitSavedRead by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(scopeFocusRequest) {
        val id = scopeFocusRequest ?: return@LaunchedEffect
        val eligible = (savedProfiles.map { it.id } + protocolProfiles.map { it.id }).toSet() +
            listOfNotNull(server?.aliasScope?.let(
                EnvironmentSnapshots::serverIdOfAliasScope)?.value)
        val requested = savedProfileViewScope(id, eligible)
            ?: runCatching { EnvironmentViewScope.Only(setOf(EnvironmentId(id))) }.getOrNull()
        if (requested != null) {
            update(query.copy(scope = requested))
            explicitSavedRead = id
        }
        // A refused/invalid view request never changes Add or remote session state.
        onScopeFocusConsumed()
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
    // Restores only a read-only detail target, never an in-flight command or batch selection.
    val detailTargetState = rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var savedDetailTarget by detailTargetState
    LaunchedEffect(returnToCatalogRevision) {
        if (returnToCatalogRevision > 0L) savedDetailTarget = null
    }
    val detailKey = restoreCombinedDetailTarget(savedDetailTarget)
    LaunchedEffect(detailKey) { onDetailVisibilityChanged(detailKey != null) }
    androidx.activity.compose.BackHandler(detailKey != null) { savedDetailTarget = null }
    val batchScope = rememberCoroutineScope()
    val listingsHolder = savedListingsState
        ?: remember { mutableStateOf<Map<EnvironmentId, SavedServerListing>>(emptyMap()) }
    var listings by listingsHolder
    // A read that was in flight when an earlier screen left composition was
    // cancelled with it; never let its loading flag block the next read.
    LaunchedEffect(listingsHolder) { listings = retainedSavedListings(listings) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(10_000); now = System.currentTimeMillis() } }

    // Privacy policy storage and SHA-256 preference-key derivation must never
    // run during composition. Until a cancellable, exact-scope asynchronous
    // read completes, every environment is locked, including opt-out scopes.
    val privacyRevision = TransferPrivacyRuntime.lifecycleRevision
    // An unlock or lock in a typed client's gate row changes what its rows may show; reading
    // this revision makes the whole screen redraw at once, not on the next tick.
    val privacyVisibilityRevision = TransferPrivacyRuntime.visibilityRevision
    val policyRevision = TransferPrivacyPolicyStore.revision
    val localPrivacyScope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    val serverPrivacyScope = remember(server?.aliasScope) {
        server?.aliasScope?.let(RemoteTransferPrivacyScope::fromAuthenticatedAliasScope)
    }
    // Profile identity is verified before admission: neither a renamed
    // account nor a different ruTorrent instance may borrow a prior policy.
    val protocolPrivacyScopes = remember(protocolProfiles.map { it.id to it.backend }) {
        protocolProfiles.associate { profile ->
            profile.environment to CombinedReadOnlyProtocolAdmission.privacyScope(profile)
        }
    }
    val verifiedSavedScopes = remember(savedProfiles) {
        savedProfiles.mapNotNull { profile ->
            val scope = profile.aliasScope ?: return@mapNotNull null
            if (SavedProfileIdentity.matches(profile.id, scope)) EnvironmentId(profile.id) to scope else null
        }.toMap()
    }
    val savedPrivacyScopes = remember(savedProfiles, verifiedSavedScopes) {
        savedProfiles.associate { profile ->
            val id = EnvironmentId(profile.id)
            id to verifiedSavedScopes[id]?.takeIf { it == profile.aliasScope }
                ?.let(RemoteTransferPrivacyScope::fromAuthenticatedAliasScope)
        }
    }
    val requestedPrivacyScopes = remember(serverPrivacyScope, savedPrivacyScopes, protocolPrivacyScopes) {
        buildSet {
            add(localPrivacyScope)
            serverPrivacyScope?.let { add(it) }
            savedPrivacyScopes.values.filterNotNull().forEach { add(it) }
            protocolPrivacyScopes.values.filterNotNull().forEach { add(it) }
        }
    }
    var loadedPrivacy by remember { mutableStateOf<CombinedPrivacyEvidence?>(null) }
    LaunchedEffect(context, requestedPrivacyScopes, policyRevision, privacyRevision) {
        // A return to the app reads the policy again while the current one stays in force.
        if (loadedPrivacy?.current(requestedPrivacyScopes, policyRevision) != true) loadedPrivacy = null
        try {
            val modes = withContext(Dispatchers.IO) {
                val store = TransferPrivacyPolicyStore(context)
                requestedPrivacyScopes.associateWith(store::mode)
            }
            loadedPrivacy = CombinedPrivacyEvidence(
                requestedPrivacyScopes, policyRevision, modes)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A failed preference read never turns an unknown mode into NEVER.
            loadedPrivacy = null
        }
    }
    // An old policy result is invisible immediately after account or policy changes,
    // even before LaunchedEffect starts the next read.
    val privacyEvidence = loadedPrivacy?.takeIf {
        it.current(requestedPrivacyScopes, policyRevision)
    }
    val privacySession = TransferPrivacyRuntime.session
    val deviceSecure by lazy(LazyThreadSafetyMode.NONE) {
        activity != null && TransferDeviceAuthenticator.hasSecureLock(activity)
    }
    val localPrivacy = privacyEvidence?.decision(localPrivacyScope, privacySession) { deviceSecure }
        ?: TransferPrivacyVisibility.LOCKED
    val localReaderMounted = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    DisposableEffect(Unit) {
        localReaderMounted.set(true)
        onDispose { localReaderMounted.set(false) }
    }
    val mayRestoreLocal = rememberUpdatedState {
        // The worker may run after a lock, policy/lifecycle revision, or route
        // disposal but before another composition. Never borrow its old grant.
        localReaderMounted.get() && localPrivacy.mayShow &&
            privacyEvidence?.current(requestedPrivacyScopes,
                TransferPrivacyPolicyStore.revision) == true &&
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
    ObserveLocalInventory(inventory, context, mayRestoreLocal, detailTargetState, localDetailDemand)
    val serverPrivacy = serverPrivacyScope?.let {
        privacyEvidence?.decision(it, privacySession) { deviceSecure } ?: TransferPrivacyVisibility.LOCKED
    }
    val savedPrivacy = savedPrivacyScopes.mapValues { (_, scope) ->
        privacyEvidence?.decision(scope, privacySession) { deviceSecure } ?: TransferPrivacyVisibility.LOCKED
    }
    val protocolPrivacy = protocolPrivacyScopes.mapValues { (_, privacyScope) ->
        privacyEvidence?.decision(privacyScope, privacySession) { deviceSecure } ?: TransferPrivacyVisibility.LOCKED
    }
    val protocolAllowed = protocolPrivacy.filterValues { it.mayShow }.keys
    val refreshMode = rememberRemoteInventoryRefresh()
    val protocolSources = rememberCombinedProtocolSources(protocolProfiles, protocolAllowed, now, refreshMode)
    val latestProtocolListings = androidx.compose.runtime.rememberUpdatedState(protocolSources.listings)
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
    val serverId = remember(server?.aliasScope) {
        server?.aliasScope?.let(EnvironmentSnapshots::serverIdOfAliasScope)
    }
    // Only a verified saved account with a visible policy may publish a read.
    val activeSavedScopes = remember(savedProfiles, verifiedSavedScopes, serverId, savedPrivacy) {
        savedProfiles.mapNotNull { profile ->
            val id = EnvironmentId(profile.id)
            verifiedSavedScopes[id]?.takeIf {
                id != serverId && it == profile.aliasScope && profile.listOnly != null && savedPrivacy[id]?.mayShow == true
            }?.let { id to it }
        }.toMap()
    }
    val invalidSavedProfiles = remember(savedProfiles, verifiedSavedScopes, serverId) {
        savedProfiles.asSequence()
            .mapNotNull { profile ->
                val id = EnvironmentId(profile.id)
                id.takeIf { it != serverId && profile.aliasScope != null && verifiedSavedScopes[it] != profile.aliasScope }
            }.toSet()
    }
    val currentSavedScopes = rememberUpdatedState(activeSavedScopes)
    val savedListingFence = remember { SavedListingResponseFence() }
    // Privacy evidence is re-read asynchronously on every (re)entry. Until it
    // arrives nothing saved is shown (sources require activeSavedScopes), but a
    // retained listing for an unchanged, verifiable profile is not discarded.
    LaunchedEffect(activeSavedScopes, privacyEvidence == null) {
        savedListingFence.retireOutside(activeSavedScopes)
        // A profile with changed credentials/endpoint or a locked gate must not
        // leave its old rows or network status in this view.
        listings = listings.filter { (id, listing) ->
            activeSavedScopes[id]?.let { it == listing.sourceAliasScope }
                ?: (privacyEvidence == null && verifiedSavedScopes[id] != null &&
                    verifiedSavedScopes[id] == listing.sourceAliasScope)
        }
    }
    val loadable = remember(savedProfiles, activeSavedScopes) {
        savedProfiles.filter { profile ->
            profile.listOnly != null && profile.aliasScope != null &&
                activeSavedScopes[EnvironmentId(profile.id)] == profile.aliasScope
        }
    }
    // Last read attempt per exact profile + account scope (automatic or tapped).
    val autoReadAttempts = remember { mutableMapOf<SavedProfileAutoRead.Key, Long>() }
    // Automatic restore, the all-server and exact-server buttons share the same fenced, read-only path.
    // [replace] starts a newer read even while an older one is still under way.
    fun loadSavedServers(profiles: List<CombinedSavedProfile>, replace: Boolean = false) {
        profiles.forEach { profile ->
            val id = EnvironmentId(profile.id)
            val load = profile.listOnly ?: return@forEach
            val identity = profile.aliasScope ?: return@forEach
            if (activeSavedScopes[id] != identity || !replace && listings[id]?.loading == true) return@forEach
            autoReadAttempts[SavedProfileAutoRead.Key(id, identity)] = SystemClock.elapsedRealtime()
            val ticket = savedListingFence.begin(
                SavedListingResponseFence.Source(id, identity))
            val previous = listings[id]?.takeIf { it.sourceAliasScope == identity }
                ?: SavedServerListing(sourceAliasScope = identity)
            listings = listings + (id to previous.copy(loading = true, error = null))
            batchScope.launch {
                // Profile removal/lock may occur between the tap and dispatch.
                if (!savedListingFence.accepts(ticket, currentSavedScopes.value))
                    return@launch
                val next = try {
                    val list = withContext(Dispatchers.IO) {
                        kotlinx.coroutines.withTimeout(45_000) { load() }
                    }
                    SavedServerListing(list, System.currentTimeMillis(),
                        sourceAliasScope = identity)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    if (cancel is kotlinx.coroutines.TimeoutCancellationException)
                        previous.failedAgain(cancel, autoReadAttempts[SavedProfileAutoRead.Key(id, identity)])
                    else throw cancel
                } catch (failure: Exception) {
                    // Keep last-known rows, never claim the failed read is live.
                    previous.failedAgain(failure, autoReadAttempts[SavedProfileAutoRead.Key(id, identity)])
                }
                // A slow response from another account or a pre-lock read may
                // neither replace current rows nor resurrect hidden content.
                if (savedListingFence.accepts(ticket, currentSavedScopes.value)) {
                    listings = listings + (id to next)
                    now = System.currentTimeMillis()
                }
            }
        }
    }

    // An explicit refresh reads every client this view may show, at once and in place of any older read.
    // The device list is already read every second. Filters, sorting and position are not touched.
    val listRefresh = rememberListRefresh(
        reading = server?.loading == true || listings.values.any { it.loading } ||
            protocolSources.listings.values.any { it.loading },
        failed = listings.values.count { it.error != null } + protocolSources.listings.values.count { it.failed } +
            // An accepted read clears stale; one that failed leaves it set.
            (if (server?.stale == true && serverPrivacy?.mayShow == true) 1 else 0)) {
        server?.takeIf { serverPrivacy?.mayShow == true }?.refresh?.invoke()
        loadSavedServers(loadable, replace = true)
        protocolAllowed.forEach(protocolSources.reload)
    }

    // Restore every other saved profile's read-only inventory without a tap.
    // The loader re-checks exact identity and privacy itself, and drops any
    // response whose account scope changed while it was in flight.
    val currentLoadable = rememberUpdatedState(loadable)
    val currentLoader = rememberUpdatedState<(List<CombinedSavedProfile>) -> Unit> {
        loadSavedServers(it)
    }
    val inventoryLifecycle = LocalLifecycleOwner.current.lifecycle
    val protocolReadIdentities = protocolProfiles.mapNotNull { profile ->
        profile.identityWitness.takeIf { profile.environment in protocolAllowed }?.let { profile.environment to it }
    }.toMap()
    // A newly verified identity is due immediately. Existing accounts keep their attempt deadlines.
    LaunchedEffect(inventoryLifecycle, refreshMode, activeSavedScopes, protocolReadIdentities) {
        if (refreshMode?.periodMillis == null) return@LaunchedEffect
        inventoryLifecycle.pollRemoteInventory { nowMs ->
            protocolSources.refreshDue(nowMs)
            val due = currentLoadable.value.filter { profile ->
                val scope = profile.aliasScope ?: return@filter false
                val key = SavedProfileAutoRead.Key(EnvironmentId(profile.id), scope)
                val listing = listings[key.environment]?.takeIf { it.sourceAliasScope == scope }
                SavedProfileAutoRead.due(listing, autoReadAttempts[key], nowMs, refreshMode)
            }
            if (due.isNotEmpty()) currentLoader.value(due)
        }
    }

    // A saved profile requested explicitly from Connections may initiate one
    // bounded, fenced READ only once its independent privacy gate permits it.
    // Changing scope, forgetting the profile, or a live authenticated session
    // all retire the request without any RPC mutation or cross-account fallback.
    LaunchedEffect(explicitSavedRead, activeSavedScopes, query.scope, savedProfiles, serverId) {
        val id = explicitSavedRead ?: return@LaunchedEffect
        if (serverId?.value == id) {
            explicitSavedRead = null
            return@LaunchedEffect
        }
        if (savedProfiles.none { it.id == id } ||
            query.scope != EnvironmentViewScope.Only(setOf(EnvironmentId(id)))) {
            explicitSavedRead = null
            return@LaunchedEffect
        }
        val selected = loadable.singleOrNull { it.id == id } ?: return@LaunchedEffect
        explicitSavedRead = null
        loadSavedServers(listOf(selected))
    }

    // A selection and its confirmation belong to an exact authenticated UI
    // session, saved-profile roster and privacy state, not merely to a hash.
    // Preserve independent browse/sort state when a session changes, but never
    // carry an armed cross-environment Start/Stop confirmation into the next.
    val batchIdentity = CombinedBatchViewIdentity(
        signedInServer = serverId,
        authenticatedScope = server?.aliasScope,
        authenticatedSession = server?.authenticatedSession,
        savedScopes = (savedProfiles.map { it.id to it.aliasScope } +
            protocolProfiles.map { it.id to it.identityWitness }).sortedBy { it.first },
        // Selections outlast a visit to another app. Losing a grant ends them, and an armed
        // confirmation ends with every departure on its own (CombinedBatchSection).
        privacyEpoch = privacyVisibilityRevision.toString(),
        localVisible = localPrivacy.mayShow,
        serverVisible = serverPrivacy?.mayShow,
        savedVisibility = (savedPrivacy.map { (id, decision) -> id.value to decision.mayShow } +
            protocolProfiles.map { it.id to (it.environment in protocolAllowed) })
            .sortedBy { it.first }
    )
    val latestBatchIdentity = rememberUpdatedState(batchIdentity)
    val capacityDialog = remember(batchIdentity) { LocalCapacityDialog() }
    capacityDialog.Host()
    val batchControls = remember(batchIdentity) { CombinedBatchViewControls() }
    val clientMove = remember { ClientBatchMoveState() }
    val nameReviews = remember(batchIdentity) { mutableMapOf<EnvironmentId, TransferNamesReviewState>() }
    // Rows are compact by default; one tap expands a row in place for quick controls.
    // Exact env|hash keys, so a recycled lazy row never expands a different transfer.
    var expandedRows by rememberSaveable { mutableStateOf(listOf<String>()) }
    val (labels, rowLabels, hueFor) =
        rememberCombinedEnvironmentPresentation(server?.aliasScope, serverId, savedProfiles, protocolProfiles)
    val disclosures = rememberSaveable(saver = CombinedBrowseDisclosures.Saver) { CombinedBrowseDisclosures() }
    // Only environments with a live list here can open a row there.
    fun openFor(key: UnifiedTransferKey): (() -> Unit)? =
        if (key.environment == EnvironmentSnapshots.LOCAL || (serverId != null && key.environment == serverId))
            ({
                savedDetailTarget = null
                onOpenTransfer(key)
            }) else null

    // Keyed on data only: MainActivity rebuilds the server source (and its lifecycle lambdas) each frame.
    val observedSources = remember(inventory.localFrame, inventory.localConfirmed, inventory.localRunning, inventory.localObservedAt, localPrivacy,
        server?.aliasScope, server?.transfers, server?.stale, server?.fullView, server?.observedAtEpochMillis,
        serverPrivacy, savedPrivacy, activeSavedScopes, listings,
        protocolSources.sources, now, batchControls.batchRunning, batchControls.quickRunning,
        LocalMutationFence.revision.blocksMutations()) { buildList {
        // A quick row command is fenced exactly like a batch run: its pre-command rows are stale.
        val commandInFlight = batchControls.batchRunning || batchControls.quickRunning != null
        // The ticker invalidates old reads; use the actual clock when a newer
        // observation arrives between ticks so it is not mistaken for a future read.
        val snapshotNow = System.currentTimeMillis()
        val localStale = inventory.localFrame.stale || LocalMutationFence.revision.blocksMutations() || commandInFlight
        val local = if (inventory.localRunning || inventory.localConfirmed) EnvironmentSnapshots.local(
            inventory.localFrame.copy(stale = localStale), inventory.localConfirmed,
            locked = !localPrivacy.mayShow, observedAtEpochMillis = inventory.localObservedAt)
        else EnvironmentTransferSnapshot(EnvironmentSnapshots.LOCAL,
            if (localPrivacy.mayShow) EnvironmentAvailability.OFFLINE else EnvironmentAvailability.LOCKED,
            false, null, emptyList())
        add(local)
        if (server != null && serverId != null) {
            add(EnvironmentSnapshots.server(serverId, server.transfers, connected = true,
                stale = server.stale || commandInFlight,
                locked = serverPrivacy?.mayShow != true, fullView = server.fullView,
                observedAtEpochMillis = server.observedAtEpochMillis, nowEpochMillis = snapshotNow)
            )
        }
        savedProfiles.filter { EnvironmentId(it.id) != serverId }.forEach { profile ->
            val id = EnvironmentId(profile.id)
            val listing = activeSavedScopes[id]?.let { witness ->
                listings[id]?.takeIf { it.sourceAliasScope == witness }
            }
            val observed = listing?.observedAtEpochMillis
            val locked = savedPrivacy[id]?.mayShow == false
            add(EnvironmentSnapshots.server(id, listing?.transfers.orEmpty(), connected = observed != null,
                stale = listing?.let { savedListingIsStale(it, snapshotNow) } == true,
                locked = locked, fullView = true, observedAtEpochMillis = observed, nowEpochMillis = snapshotNow)
            )
        }
        addAll(protocolSources.sources)
    }
    }
    val liveReaders = liveProgressReaders(server?.takeIf { serverPrivacy?.mayShow == true }, serverId,
        savedProfiles.filter { activeSavedScopes[EnvironmentId(it.id)] == it.aliasScope && it.aliasScope != null },
        protocolProfiles.filter { it.environment in protocolAllowed })
    val rawSources = rememberListedSources(rememberLiveProgress(observedSources, liveReaders, refreshMode) { id ->
        if (id == serverId) server?.refresh?.invoke()
        else if (protocolSources.listings.containsKey(id)) protocolSources.reload(id)
        else loadSavedServers(loadable.filter { it.id == id.value })
    })
    // Resolve labels only from explicitly authorized owner scopes. An account
    // or privacy change makes a previous alias map unusable immediately, even
    // before the new asynchronous read has finished.
    val aliasScopes = buildMap<EnvironmentId, String> {
        if (localPrivacy.mayShow) put(EnvironmentSnapshots.LOCAL, TransferCollectionStore.LOCAL_ENGINE_SCOPE)
        if (serverId != null && server != null && serverPrivacy?.mayShow == true) {
            put(serverId, server.aliasScope)
        }
        // Transmission/qBittorrent/Deluge: only while this exact profile's privacy gate allows it.
        protocolProfiles.forEach { profile ->
            if (profile.environment in protocolAllowed) put(profile.environment, profile.aliasScope)
        }
        savedProfiles.forEach { profile ->
            val scope = profile.aliasScope ?: return@forEach
            val id = EnvironmentId(profile.id)
            if (id != serverId && savedPrivacy[id]?.mayShow == true &&
                activeSavedScopes[id] == scope &&
                EnvironmentSnapshots.serverIdOfAliasScope(scope) == id) {
                put(id, scope)
            }
        }
    }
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
    // ONE eligibility rule for Details' Start/Stop review and a row's quick Start/Stop.
    fun lifecycleEligible(key: UnifiedTransferKey, readCurrent: Boolean): Boolean {
        val isServer = key.environment == serverId
        return CombinedLifecycleEligibility.eligible(CombinedLifecycleEligibility.Facts(
            readCurrent = readCurrent,
            completeLiveInventory = sourcesByEnvironment[key.environment]?.canClaimCompleteLiveInventory == true,
            isLocal = key.environment == EnvironmentSnapshots.LOCAL,
            localPrivacyMayShow = localPrivacy.mayShow,
            localRunning = inventory.localRunning,
            isAuthenticatedServer = isServer,
            serverLifecyclePresent = server?.lifecycle != null,
            verifiedServerOwner = isServer && verifiedCombinedLifecycleOwner(server, serverId) != null,
            serverPrivacyMayShow = serverPrivacy?.mayShow == true,
            serverStale = server?.stale,
            infoHash = key.infoHash))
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
    CloseRemovedDetails(focusedKey) { savedDetailTarget = null }
    var protocolActionActivity by rememberRecoveryStripItem(focusedKey, privacyVisibilityRevision)
    var batchRecoveryActivity by rememberRecoveryStripItem(batchIdentity, privacyVisibilityRevision)
    val naming = rememberAutoNaming()
    val activityItems = combinedTransferActivity(appActivity, addActivityByEnvironment, addReveal, onReviewAdd,
        aliasScopes.keys, labels, rowLabels, listRefresh, sources, sourcesByEnvironment, batchControls,
        localPrivacy.mayShow, listOfNotNull(naming.report, recoveryActivity, batchRecoveryActivity, protocolActionActivity))


    // Quick Start/Stop for one expanded row uses the SAME canonical command path as batch
    // tools (exact key, per-environment gate, readback, no blind retry) and reports truthfully.
    fun typedCommandsReady(key: UnifiedTransferKey): Boolean {
        val source = sourcesByEnvironment[key.environment]
        return source?.availability == EnvironmentAvailability.LIVE && source.canClaimCompleteLiveInventory &&
            typedLifecycleProfiles(protocolProfiles, protocolAllowed, setOf(key.environment),
                protocolSources.registration).singleOrNull()?.let(protocolOwnerCurrent) == true
    }
    // Tile colour only: whether this row's own client can currently take a command.
    fun commandsReady(key: UnifiedTransferKey): Boolean = typedCommandsReady(key) ||
        lifecycleEligible(key, sourcesByEnvironment[key.environment]?.availability == EnvironmentAvailability.LIVE)
    fun quickBlock(row: UnifiedTransferObservation): String? {
        val key = row.key
        val live = sourcesByEnvironment[key.environment]?.availability == EnvironmentAvailability.LIVE
        return when {
            row.started == null -> tr("combined_transfers_screen.this_transfers_running_state_is_not_known",
                "This transfer's running state is not known yet. Refresh before changing it.")
            lifecycleEligible(key, live) || typedCommandsReady(key) -> null
            key.environment != EnvironmentSnapshots.LOCAL && key.environment != serverId ->
                tr("combined_transfers_screen.connect_to_this_remote_client_in_connections",
                    "Connect to this remote client in Connections to control its transfers.")
            key.environment == EnvironmentSnapshots.LOCAL && !inventory.localRunning ->
                tr("combined_transfers_screen.open_transfers_on_this_device_to_start",
                    "Open transfers on this device to start the local client.")
            else -> tr("combined_transfers_screen.this_transfer_list_is_out_of_date",
                "This transfer list is out of date. Refresh or reconnect before making changes.")
        }
    }
    // One exact transfer's Start or Stop, the same in its list row and in Details.
    val quickStartStop: @Composable (UnifiedTransferObservation, Modifier, Boolean) -> Unit = { row, cell, compact ->
        val key = row.key
        val known = row.started
        val typed = typedLifecycleProfiles(protocolProfiles, protocolAllowed, setOf(key.environment),
            protocolSources.registration)
        val running = batchControls.quickRunning == key && !batchControls.quickRecheck
        val label = if (known == true) tr("common.stop", "Stop") else tr("common.start", "Start")
        ActionTile(if (running) (if (known == true) tr("common.stopping", "Stopping…") else tr("combined_transfers_screen.starting", "Starting…")) else label,
            if (known == true) ChunksColors.Purple else ChunksColors.Green, onClick = {
            val start = known != true
            batchControls.quickRunning = key
            batchControls.quickResults = batchControls.quickResults - key
            val snapshot = sources
            val owner = batchIdentity
            val lifecycle = server?.lifecycle
            val capturedServer = server
            val targetServer = serverId
            ProtocolOperationReceipts.install(context)
            val typedReceipts = ProtocolOperationReceipts.owner
            batchScope.launch {
                if (latestBatchIdentity.value != owner) return@launch
                try {
                    val queueResults = mutableListOf<String>()
                    val report = describeCombinedBatchSafely({ rowLabels[it] ?: labels[it] ?: it.value }) {
                        runCombinedLifecycle(setOf(key), start, snapshot, lifecycle, targetServer,
                            serverSource = capturedServer,
                            localStart = capacityDialog.startHandler(context, setOf(key), queueResults) {
                                latestBatchIdentity.value == owner
                            },
                            reviewStillCurrent = { latestBatchIdentity.value == owner },
                            typed = combinedTypedLifecycle(typed, snapshot, typedReceipts, {
                                latestBatchIdentity.value == owner && protocolOwnerCurrent(it)
                            }, protocolSources.registration))
                    }
                    if (latestBatchIdentity.value == owner) batchControls.quickResults = batchControls.quickResults + (key to (report + queueResults))
                } finally {
                    if (latestBatchIdentity.value == owner) typed.forEach { protocolSources.reload(it.environment) }
                    if (latestBatchIdentity.value == owner) batchControls.quickRunning = null
                }
            }
        }, enabled = quickBlock(row) == null && batchControls.quickRunning == null && !batchControls.batchRunning &&
            TransferRemovals.run(key)?.phase != RemovalPhase.RUNNING,
            modifier = cell.semantics {
                contentDescription = "$label ${row.displayName}"
            }, icon = if (known == true) R.drawable.chunks_glyph_stop else R.drawable.chunks_glyph_play,
            stacked = compact, compact = compact, identity = tr("common.start_stop", "Start/Stop"))
    }
    if (focusedKey != null) {
        // The same observed source collection is the only detail authority.
        // Saved servers remain read-only here, even when credentials enabled a
        // manual listing. Never switch sign-in context or reuse a matching hash.
        val details = UnifiedTransferDetails.resolve(
            focusedKey, sources,
            if (focusedKey.environment == EnvironmentSnapshots.LOCAL)
                EnvironmentCapabilities.local() else detailProbes.capabilitySnapshot,
            System.currentTimeMillis()
        )
        val verifiedOwner = verifiedCombinedLifecycleOwner(server, serverId)
        // An Android picker temporarily backgrounds this Activity. The privacy
        // read deliberately hides Details controls while its new epoch loads.
        // Keep the in-flight chooser at the exact route above those controls.
        val mappingProfile = protocolProfiles.singleOrNull {
            it.environment == focusedKey.environment && it.operations != null &&
                it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT
        }
        val mappingOwner: Any? = mappingProfile?.identityWitness
            ?: verifiedOwner.takeIf { focusedKey.environment == serverId }
        val mappingFolderPicker = mappingOwner?.let { owner ->
            val admitted = privacyEvidence?.let {
                if (mappingProfile != null) focusedKey.environment in protocolAllowed else serverPrivacy?.mayShow == true
            }
            key(focusedKey, owner, policyRevision) { rememberRemotePathFolderPicker(admitted) }
        }
        val runDocumentPicker = if (mappingProfile != null && focusedKey.identity.v2 != null)
            key(focusedKey, mappingProfile.identityWitness, policyRevision) {
                rememberRunDocumentPicker(privacyEvidence?.let { focusedKey.environment in protocolAllowed })
            } else null
        val readOnlyProbe = server?.lifecycle?.probe?.takeIf {
            focusedKey.environment == serverId &&
                verifiedOwner != null &&
                serverPrivacy?.mayShow == true &&
                details.readState == TransferDetailReadState.CURRENT
        }
        val stallProbe = server?.lifecycle?.inspectStall?.takeIf {
            focusedKey.environment == serverId &&
                verifiedOwner != null &&
                serverPrivacy?.mayShow == true && !server.stale &&
                details.readState == TransferDetailReadState.CURRENT
        }
        // Reuse the existing exact-account rTorrent Remove control inside
        // canonical Details. It owns separate destructive approval, session
        // readback, uncertain-write latch and non-force ruTorrent data cleanup.
        // This only moves presentation: no new mutation/executor/RPC authority.
        val activeRemoteForRemoval = server?.authenticatedSession as? RTorrentRemote
        val exactRemoteRow = authenticatedExactRemovalRow(focusedKey, server, serverId)
        val canShowExactRemoval = exactRemoteRow != null &&
            serverPrivacy?.mayShow == true && verifiedOwner != null
        val localSource = remember(inventory.localRunning) { LocalEngineHolder.current() }
        val localMoveSession = localSource != null && localPrivacy.mayShow
        val localMoveReadable = localMoveSession &&
            sourcesByEnvironment[EnvironmentSnapshots.LOCAL]?.canClaimCompleteLiveInventory == true
        val localQueueRegistration = if (localMoveSession && focusedKey.environment == EnvironmentSnapshots.LOCAL) {
            inventory.localFrame.entries.singleOrNull {
                it.infoHash.equals(focusedKey.identity.legacyLocator(), ignoreCase = true) &&
                    it.verifiedV2Identity == focusedKey.identity.takeIf { id -> id.v2 != null }
            }
                ?.takeIf { it.metadataKnown && !it.identityUnresolved && it.nativeReviewToken.isNotBlank() }?.nativeReviewToken
        } else null
        val serverMoveSession = focusedKey.environment == serverId && verifiedOwner != null && serverPrivacy?.mayShow == true
        val serverMoveReadable = serverMoveSession &&
            sourcesByEnvironment[focusedKey.environment]?.canClaimCompleteLiveInventory == true
        val moveReceipt = if (focusedKey.infoHash.matches(V1_TRANSFER_HASH))
            ProtocolOperationReceipts.owner.receipt(
                ProtocolOperationReceiptOwner.Key(focusedKey.environment.value, focusedKey.infoHash.lowercase(java.util.Locale.ROOT))
            ) else null
        val renameScope = aliasScopes[focusedKey.environment]?.takeUnless { details.observation?.localIdentityUnresolved == true }
        // Copy/Move uses the shared job-only port, including the device's own
        // engine. The explicit Copy action checks the destination independently.
        val localClientOperations: () -> io.github.gamesbyian.chunks.rpc.ClientOperations = remember(context) {
            { io.github.gamesbyian.chunks.rpc.ClientOperations(LocalTorrentClient.forApp(context)) }
        }
        // As a Move TARGET the device may start its engine: tapping "Copy job to
        // This device" is as explicit as Add. A running engine's list must be live.
        val localTargetOperations: () -> io.github.gamesbyian.chunks.rpc.ClientOperations = remember(context) {
            { io.github.gamesbyian.chunks.rpc.ClientOperations(
                LocalTorrentClient.forApp(context, startForExplicitUse = true)) }
        }
        val localMoveConnection = if (localPrivacy.mayShow)
            ProtocolMoveTarget(EnvironmentSnapshots.LOCAL.value, tr("common.this_device_2", "This device"),
                aliasScopes[EnvironmentSnapshots.LOCAL], ownerCurrent = { latestDetailScope.value.localMayShow },
                createOperations = localTargetOperations) else null
        val localMoveTarget = localMoveConnection?.takeUnless { inventory.localRunning && inventory.localFrame.stale }
        val rtorrentMoveConnection = (server?.authenticatedSession as? RTorrentRemote)?.takeIf {
            serverId != null && serverPrivacy?.mayShow == true && it.addAccountScope() == server?.aliasScope
        }?.let { remote ->
            ProtocolMoveTarget(requireNotNull(serverId).value,
                labels[serverId]?.withoutRemotePrefix() ?: "rTorrent", aliasScopes[serverId],
                connectionWitness = remote, ownerCurrent = {
                    latestDetailScope.value.server?.authenticatedSession === remote &&
                        latestDetailScope.value.serverId == serverId && latestDetailScope.value.serverMayShow
                }) {
                io.github.gamesbyian.chunks.rpc.ClientOperations(
                    io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote))
            }
        }
        val rtorrentMoveTarget = rtorrentMoveConnection?.takeIf { server?.stale == false }
        // Metadata-late Smart Routing Ask: an advisory Move suggestion once the
        // job's real name is known. Read-only; never moves anything by itself.
        val routingPolicy by androidx.compose.runtime.produceState<
            io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore.Policy?>(null, context) {
            value = withContext(Dispatchers.IO) {
                (runCatching { io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore(context).read() }.getOrNull()
                    as? io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore.Read.Ready)?.policy
            }
        }
        // A Transfers filter does not change which destination was authenticated.
        val routingSnapshots = sources.associateBy { it.environment }
        fun moveSuggestionFor(targets: List<ProtocolMoveTarget>, fileNames: List<String> = emptyList()): Pair<String, String>? =
            io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion.moveSuggestion(
                routingPolicy, details.observation?.originalName, details.observation?.metadataPending,
                focusedKey.environment.value,
                targets.map { target ->
                    // Catalog snapshots already fence old reads by exact profile,
                    // authenticated identity, privacy and freshness.
                    io.github.gamesbyian.chunks.model.SmartRoutingPreview.Destination(
                        target.id, label = target.label,
                        live = routingSnapshots[EnvironmentId(target.id)]
                            ?.canClaimCompleteLiveInventory == true,
                        acceptsAdd = true, placeKnown = true
                    )
                },
                fileNames, sizeBytes = details.observation?.sizeBytes
            )?.let { it.environmentId to it.basis }
        val protocolMoveTargets = availableMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent)
        val addOnlyTargets = addOnlyMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent)
        val moveConnections = (protocolMoveTargets + addOnlyTargets + listOfNotNull(localMoveConnection, rtorrentMoveConnection))
            .associate { it.id to it.connectionWitness }
        // Transmission / qBittorrent / Deluge: the exact typed profile's own
        // write-capable session, through the ONE shared operation workflow.
        val focusedProtocol = protocolProfiles.firstOrNull { it.environment == focusedKey.environment }
            ?.takeIf { it.operations != null && it.environment in protocolAllowed }
        val copyOwner = combinedDetailCopyOwner(details, latestDetailScope, localSource,
            verifiedOwner.takeIf { focusedKey.environment == serverId }, focusedProtocol,
            focusedProtocol?.let { protocolPrivacyScopes[it.environment] }
                ?: serverPrivacyScope.takeIf { focusedKey.environment == serverId },
            protocolOwnerCurrent)
        val focusedProtocolListing = focusedProtocol?.let { profile ->
            protocolSources.listings[profile.environment]?.takeIf { it.witness == profile.identityWitness }
        }
        val biglyRead = protocolProfiles.singleOrNull { it.environment == focusedKey.environment &&
            it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT &&
            it.environment in protocolAllowed && protocolOwnerCurrent(it) }
        val protocolOperations: (@Composable () -> Unit)? = if (biglyRead != null) ({
            val listing = protocolSources.listings[biglyRead.environment]
            val reports = listing?.biglyReports
            val biglyTargets = (protocolMoveTargets + addOnlyTargets).filter { it.id != biglyRead.id } +
                listOfNotNull(rtorrentMoveTarget, localMoveTarget)
            if (reports != null && listing.witness == biglyRead.identityWitness) {
                val fresh = !listing.loading && !listing.failed && details.readState == TransferDetailReadState.CURRENT
                val job = reports.snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == focusedKey.infoHash }
                if (job?.reportedDirectory != null && fresh) InSection(DetailsSection.DIAGNOSTICS) { BiglyRegistrationReports(reports, job, biglyRead.aliasScope) {
                    protocolOwnerCurrent(biglyRead)
                } }
                if (job?.catalogIdentity?.v1 != null && job.reportedDirectory != null && reports.snapshot.instance != null) InSection(DetailsSection.COPY) {
                    BiglyToLocalCopyControl(focusedKey.infoHash, biglyRead, details, { BiglyBtLifecycleClient(reports, job) }) {
                        protocolOwnerCurrent(biglyRead)
                    }
                }
                if (job != null && (reports.snapshot.permitsRunControl(job) || reports.snapshot.permitsSelection(job))) {
                    var reviewed by remember(biglyRead.identityWitness, reports.snapshot.instance, job.nativeId,
                        job.registeredAt, focusedKey, job.reportedDirectory, TransferPrivacyPolicyStore.revision,
                        TransferPrivacyRuntime.lifecycleRevision) { mutableStateOf(false) }
                    if (!reviewed) OnDetailsDashboard {
                        Text(tr("combined_transfers_screen.biglybt_read_only_transfer_start_can_allocate",
                            "BiglyBT · Read-only transfer. Start can allocate files and contact peers. Stop can leave partial files."))
                        OutlinedButton(onClick = { reviewed = true }, enabled = fresh,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("combined_transfers_screen.review_biglybt_controls",
                                "Review BiglyBT controls")) }
                    } else {
                        OnDetailsDashboard {
                            Text(tr("combined_transfers_screen.where_available_files_offers_priority_changes_and",
                                "Where available, Files offers priority changes and Skip for files without reported bytes while " +
                                "stopped. Start may allocate files and contact peers. A complete seed can upload to peers. BiglyBT " +
                                "may keep a started job waiting, and can start a waiting one when this one stops."))
                        }
                        val factory = remember(reports, job) {
                            { io.github.gamesbyian.chunks.rpc.ClientOperations(BiglyBtLifecycleClient(reports, job)) }
                        }
                        ProtocolClientOperationsPanel(hash = focusedKey.infoHash, clientLabel = biglyRead.label,
                            sourceClientId = biglyRead.id, sourceGeneration = biglyRead.identityWitness,
                            observedStarted = details.observation?.started, current = fresh,
                            createOperations = factory, onChanged = { protocolSources.reload(biglyRead.environment) },
                            moveTargets = biglyTargets, moveConnections = moveConnections,
                            sourceAliasScope = aliasScopes[focusedKey.environment],
                            isOwnerCurrent = { protocolOwnerCurrent(biglyRead) }, removeHosted = true,
                            onRefreshList = { protocolSources.reload(biglyRead.environment) },
                            listRefreshing = listing.loading, listRefreshFailed = listing.failed)
                    }
                } else if (job?.catalogIdentity?.v1 != null && job.reportedDirectory != null && reports.snapshot.instance != null) {
                    // Restart, file checks, trackers and stall watches do not depend on the rest of the queue.
                    OnDetailsDashboard { Text(tr("combined_transfers_screen.biglybt_start_stop_and_file_changes_are",
                        "BiglyBT · Start, Stop and file changes are not available for this job while BiglyBT forces, checks or does " +
                        "not fully report it.")) }
                    val factory = remember(reports, job) {
                        { io.github.gamesbyian.chunks.rpc.ClientOperations(BiglyBtLifecycleClient(reports, job)) }
                    }
                    ProtocolClientOperationsPanel(hash = focusedKey.infoHash, clientLabel = biglyRead.label,
                        sourceClientId = biglyRead.id, sourceGeneration = biglyRead.identityWitness,
                        observedStarted = details.observation?.started, current = fresh,
                        createOperations = factory, onChanged = { protocolSources.reload(biglyRead.environment) },
                        moveTargets = biglyTargets, moveConnections = moveConnections,
                        sourceAliasScope = aliasScopes[focusedKey.environment],
                        isOwnerCurrent = { protocolOwnerCurrent(biglyRead) }, removeHosted = true,
                        onRefreshList = { protocolSources.reload(biglyRead.environment) },
                        listRefreshing = listing.loading, listRefreshFailed = listing.failed)
                } else OnDetailsDashboard { Text(tr("combined_transfers_screen.biglybt_read_only_transfer_biglybt_did_not",
                    "BiglyBT · Read-only transfer. BiglyBT did not fully report this job.")) }
            }
        }) else ariaDetailsControls(focusedKey,
            protocolProfiles, protocolAllowed, protocolSources, protocolOwnerCurrent,
            details.observation?.started, details.readState == TransferDetailReadState.CURRENT) ?: focusedProtocol?.let { profile ->
            controls@{
                val registration = details.observation?.qbittorrentRegistration
                if (focusedKey.identity.v2 != null && profile.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT) {
                    if (registration != null && registration.identity == focusedKey.identity &&
                        details.readState == TransferDetailReadState.CURRENT &&
                        focusedProtocolListing?.snapshot?.canClaimCompleteLiveInventory == true) {
                        QBittorrentRegistrationPanel(profile, registration, details.observation?.started,
                            waiting = details.observation?.let { it.waitingToDownload || it.waitingToSeed } == true,
                            metadataPending = details.observation?.metadataPending == true,
                            documentPicker = runDocumentPicker,
                            lookupActive = details.observation?.qbittorrentLookupActive == true,
                            refresh = { protocolSources.reload(profile.environment) },
                            copyOwner = copyOwner, folderPicker = mappingFolderPicker,
                            others = protocolMoveTargets.filter { it.id != profile.id } + listOfNotNull(rtorrentMoveTarget)) {
                            latestDetailScope.value.focus == focusedKey && protocolOwnerCurrent(profile) &&
                                latestProtocolListings.value[profile.environment]?.let {
                                    val snapshot = it.snapshot
                                    it.witness == profile.identityWitness && !it.loading && !it.failed &&
                                        snapshot?.canClaimCompleteLiveInventory == true &&
                                        snapshot.transfers.singleOrNull { row -> row.key == focusedKey }
                                            ?.qbittorrentRegistration == registration
                                } == true
                        }
                        InSection(DetailsSection.COPY) {
                            FullIdentityJobMove(profile.id, profile.label, aliasScopes[profile.environment], registration.identity,
                                { profile.operations?.invoke()?.client as? io.github.gamesbyian.chunks.rpc.FullIdentityJobPort },
                                protocolMoveTargets + listOfNotNull(localMoveTarget), current = true,
                                onChanged = { protocolSources.reload(profile.environment) }) {
                                protocolOwnerCurrent(profile)
                            }
                        }
                        InSection(DetailsSection.SPEED) {
                            ProtocolSeedingExplanation(registration.identity.storedIdentity(), profile.label, profile.id) {
                                val client = profile.operations?.invoke()?.client
                                    as? io.github.gamesbyian.chunks.rpc.QBittorrentClient ?: return@ProtocolSeedingExplanation null
                                loadReportedSeedingFacts(context, profile.id, registration, client)
                            }
                        }
                        InSection(DetailsSection.FILES) {
                            FullIdentityFinishInOrder(profile.id, profile.label, registration,
                                { profile.operations?.invoke()?.client
                                    as? io.github.gamesbyian.chunks.rpc.QBittorrentClient },
                                details.readState == TransferDetailReadState.CURRENT,
                                { protocolSources.reload(profile.environment) }) { protocolOwnerCurrent(profile) }
                        }
                        FullIdentityJobRemove(profile.id, profile.label, registration.identity,
                            { profile.operations?.invoke()?.client as? io.github.gamesbyian.chunks.rpc.FullIdentityJobPort },
                            current = true, onChanged = { protocolSources.reload(profile.environment) }, removeHosted = true) {
                            protocolOwnerCurrent(profile)
                        }
                    }
                    return@controls
                }
                // Read progress regardless of identity witness, so a read in
                // flight is never shown as an idle refresh control.
                val rawProtocolListing = protocolSources.listings[profile.environment]
                val protocolTargets = protocolMoveTargets.filter { it.id != profile.id } +
                    listOfNotNull(rtorrentMoveTarget, localMoveTarget)
                ProtocolClientOperationsPanel(
                    hash = focusedKey.infoHash,
                    clientLabel = profile.label,
                    removeHosted = true,
                    sourceClientId = profile.id,
                    transferName = details.observation?.originalName,
                    observedStarted = details.observation?.started,
                    waitingForDownload = details.observation?.waitingToDownload == true,
                    waitingToSeed = details.observation?.waitingToSeed == true,
                    unfinished = details.observation?.progressPpm?.let { it < 1_000_000 } == true,
                    current = details.readState == TransferDetailReadState.CURRENT &&
                        focusedProtocolListing?.snapshot?.canClaimCompleteLiveInventory == true &&
                        focusedKey.infoHash.matches(V1_TRANSFER_HASH),
                    createOperations = requireNotNull(profile.operations),
                    onChanged = { protocolSources.reload(profile.environment) },
                    // Only where a fresh list can make these controls current again:
                    // an out-of-date, offline, failed or still-loading read. Never for
                    // a job that a complete list no longer shows, a locked client or
                    // an inventory the client cannot report completely.
                    onRefreshList = if (focusedKey.infoHash.matches(V1_TRANSFER_HASH) &&
                        (details.readState == TransferDetailReadState.STALE ||
                            details.readState == TransferDetailReadState.OFFLINE ||
                            rawProtocolListing?.failed == true || rawProtocolListing?.loading == true))
                        ({ protocolSources.reload(profile.environment) }) else null,
                    listRefreshing = rawProtocolListing?.loading == true,
                    listRefreshFailed = rawProtocolListing?.failed == true,
                    reviewedQueueReadPending = {
                        latestDetailScope.value.focus == focusedKey && protocolOwnerCurrent(profile) &&
                            CombinedProtocolRefreshPolicy.hasPendingReadOf(latestProtocolListings.value[profile.environment],
                                profile.identityWitness, focusedKey, System.currentTimeMillis())
                    },
                    moveTargets = protocolTargets + addOnlyTargets,
                    moveConnections = moveConnections,
                    suggestedTarget = moveSuggestionFor(protocolTargets),
                    routingMetadataPending = details.observation?.metadataPending,
                    suggestForFiles = { names -> moveSuggestionFor(protocolTargets, names) },
                    sourceAliasScope = aliasScopes[focusedKey.environment],
                    sourceGeneration = profile.identityWitness,
                    canReconcile = focusedProtocolListing?.snapshot?.canClaimCompleteLiveInventory == true,
                    observedDownloadDirectory = details.observation?.reportedSaveFolder,
                    isOwnerCurrent = { protocolOwnerCurrent(profile) },
                    remoteFolderPicker = mappingFolderPicker,
                    copyOwner = copyOwner,
                    recoveryActivity = { recoveryActivity = it },
                    operationActivity = { protocolActionActivity = it }
                )
                if (focusedKey.infoHash.matches(V1_TRANSFER_HASH)) {
                    val createOperations = requireNotNull(profile.operations)
                    InSection(DetailsSection.COPY) {
                        ClientToLocalCopyControl(focusedKey.infoHash, profile, details, { createOperations().client }) {
                            protocolOwnerCurrent(profile)
                        }
                        LocalToClientFillControl(focusedKey.infoHash, profile, details, { createOperations().client }) {
                            protocolOwnerCurrent(profile)
                        }
                        ServerToServerFillControl(focusedKey.identity, profile.label, profile.host, profile.identityWitness,
                            current = details.readState == TransferDetailReadState.CURRENT,
                            complete = details.observation?.progressPpm == 1_000_000,
                            others = protocolTargets.filter { it.id != EnvironmentSnapshots.LOCAL.value },
                            createClient = { createOperations().client }) { protocolOwnerCurrent(profile) }
                    }
                    InSection(DetailsSection.SPEED) {
                        ProtocolSeedingExplanation(focusedKey.infoHash, profile.label, profile.id) {
                            loadProtocolSeedingFacts(context, profile.id, focusedKey.infoHash, createOperations().client)
                        }
                    }
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
        UnifiedTransferDetailPanel(
            detail = details,
            connection = (protocolMoveTargets + listOfNotNull(rtorrentMoveConnection)).firstOrNull { it.id == focusedKey.environment.value }
                ?: biglyRead?.let { profile -> biglyReadConnection(profile, protocolSources, focusedKey.infoHash) { protocolOwnerCurrent(profile) } },
            privateOwnerScope = renameScope,
            naming = if (renameScope == null || details.observation?.aliasOwner != focusedKey) null else ({ transfer ->
                val media by io.github.gamesbyian.chunks.media.rememberTransferMedia(
                    io.github.gamesbyian.chunks.media.MediaTransferKey.of(transfer.key), transfer.originalName)
                TransferNaming(
                    originalName = transfer.originalName, hash = rowKeyText(transfer.key),
                    alias = transfer.displayName.takeIf { it != transfer.originalName },
                    onSave = { value ->
                        // Chunks display alias for this exact owner scope + hash only.
                        runCatching { TransferAliasStore(context).save(renameScope, transfer.key.storedIdentity(), value) }
                            .getOrDefault(false)
                    },
                    identifiedSuggestions = identifiedMediaNameSuggestions(media.assignment, transfer.originalName))
            }),
            environmentLabel = if (focusedKey.environment == EnvironmentSnapshots.LOCAL) tr("common.local", "Local")
                else savedProfiles.firstOrNull { it.id == focusedKey.environment.value }?.shortLabel
                    ?: rowLabels[focusedKey.environment]?.withoutRemotePrefix() ?: tr("common.remote_client", "Remote client"),
            environmentHue = hueFor(focusedKey.environment),
            exactEnvironmentLabel = labels[focusedKey.environment]?.withoutRemotePrefix(),
            onBack = { savedDetailTarget = null },
            removal = { transfer, cell -> HostedRemoveControl(removalHost, transfer, cell, compact = true) },
            removing = removalChoosing(focusedKey, removalHost.asking(focusedKey)),
            // Local and rTorrent use the list's own command. Other clients bring theirs, with their queue review.
            startStop = if (focusedKey.environment == EnvironmentSnapshots.LOCAL || focusedKey.environment == serverId)
                ({ transfer, cell -> quickStartStop(transfer, cell, true) }) else null,
            startStopResult = listOfNotNull(details.observation?.takeIf { details.readState == TransferDetailReadState.CURRENT &&
                (focusedKey.environment == EnvironmentSnapshots.LOCAL || focusedKey.environment == serverId) }?.let(::quickBlock)) +
                batchControls.quickResults[focusedKey].orEmpty(),
            // A Remove's outcome is retained after its job leaves the list (incomplete or
            // uncertain deletions must stay visible), so Details keeps showing it.
            localOperations = if (focusedKey.environment == EnvironmentSnapshots.LOCAL &&
                localPrivacy?.mayShow != false &&
                (details.readState == TransferDetailReadState.CURRENT || (moveReceipt != null && localMoveSession) ||
                    localQueueRegistration != null ||
                    LocalDetailsRuns.outcomes[focusedKey.storedIdentity()] != null)) ({
                val current = details.readState == TransferDetailReadState.CURRENT
                DetailsColumn {
                    if (focusedKey.identity.v2 != null && localSource != null && localQueueRegistration != null) {
                        InSection(DetailsSection.PRIORITY) {
                            LocalVerifiedQueueOrder(focusedKey, localQueueRegistration, localSource,
                                details.observation, copyOwner, current && !inventory.localFrame.stale && localMoveReadable)
                        }
                    }
                    if (localSource != null && copyOwner != null) {
                        LocalStartReceiptReview(focusedKey, details.observation?.localRegistration, localSource,
                            copyOwner, current && !inventory.localFrame.stale)
                    }
                    if (current && details.observation?.started == true && details.observation.metadataPending == false)
                        LocalRunningRecheck()
                    if (current && !inventory.localFrame.stale && details.observation?.started == false && localSource != null) {
                        val row = requireNotNull(details.observation)
                        val token = row.localRegistration
                        val place = row.reportedSaveFolder
                        if (!token.isNullOrBlank() && !place.isNullOrBlank() && row.key == focusedKey) {
                            localRecheckOwner(row)?.let { recheckOwner ->
                                LocalStoppedRecheckControl(recheckOwner) {
                                    if (LocalEngineHolder.current() !== localSource) null else localSource.recheckDetail(row)
                                }
                            }
                            val owner = io.github.gamesbyian.chunks.engine.LocalFolderOwner(focusedKey.identity, token, place)
                            val locator = focusedKey.identity.legacyLocator()
                            androidx.compose.runtime.key(localSource, focusedKey, token) {
                                val history = remember(context) {
                                    io.github.gamesbyian.chunks.engine.LocalFolderHistory { context.noBackupFilesDir }
                                }
                                InSection(DetailsSection.STORAGE) {
                                    SettingsCard {
                                    LocalFolderHistoryReview(history, owner, localSource)
                                    LocalPendingReattachmentRecovery(owner) {
                                        if (LocalEngineHolder.current() === localSource) EngineLocalDetailsPort(localSource) else null
                                    }
                                    LocalRenamedFileReview(locator, copyOwner, owner) {
                                        if (LocalEngineHolder.current() === localSource) EngineLocalDetailsPort(localSource) else null
                                    }
                                    LocalFileRename(locator, owner) {
                                        if (LocalEngineHolder.current() === localSource) EngineLocalDetailsPort(localSource) else null
                                    }
                                    LocalMovedFolderRecovery(locator, find = { roots, cancelled ->
                                        if (LocalEngineHolder.current() !== localSource) null
                                        else localSource.findFolder(locator, roots, cancelled, owner)
                                    }, rebind = { candidate ->
                                        if (LocalEngineHolder.current() !== localSource) null
                                        else history.switch(candidate, copied = false) {
                                            localSource.rebindMovedFolder(locator, candidate)
                                        }
                                    })
                                    LocalPayloadRelocation(locator, copy = { to, cancelled, progress ->
                                        if (LocalEngineHolder.current() !== localSource) null
                                        else history.copy(owner, to) {
                                            localSource.copyReviewedPayload(locator, to, cancelled, progress, owner)
                                        }
                                    }, switch = { made ->
                                        if (LocalEngineHolder.current() !== localSource) null
                                        else history.switch(made.candidate, copied = true) { localSource.switchToCopy(made) }
                                    }, removeOriginals = { made ->
                                        if (LocalEngineHolder.current() !== localSource) null
                                        else history.remove(made) { localSource.removeOriginalFiles(made) }
                                    })
                                    }
                                }
                            }
                        }
                    }
                    if (current && !inventory.localFrame.stale && details.observation?.started == false) {
                        InSection(DetailsSection.STORAGE) {
                            LocalForeignPartialStartRecovery(focusedKey.identity.legacyLocator(), copyOwner, details.observation)
                        }
                    }
                    // Full Details parity with server jobs: files & priorities and Remove.
                    LocalDetailsOperations(focusedKey.infoHash, current = current, stale = inventory.localFrame.stale,
                        outcomeKey = focusedKey.storedIdentity(), removeHosted = true,
                        copyOwner = copyOwner, reviewedRegistration = details.observation)
                    // Job-only Copy/Move to another connected client through the same
                    // shared receipt; Local lifecycle/files/Remove above stay authoritative.
                    val outbound = protocolMoveTargets + listOfNotNull(rtorrentMoveTarget)
                    // A queue command temporarily invalidates inventory. Keep its exact-session
                    // host and registration-scoped result across that refresh, even after settlement.
                    if (focusedKey.identity.v2 != null && localMoveSession) InSection(DetailsSection.COPY) { FullIdentityJobMove(
                        EnvironmentSnapshots.LOCAL.value, tr("common.this_device", "this device"),
                        aliasScopes[EnvironmentSnapshots.LOCAL], focusedKey.identity,
                        { localClientOperations().client as? io.github.gamesbyian.chunks.rpc.FullIdentityJobPort },
                        outbound, current = current && localMoveReadable, onChanged = {}) {
                        latestDetailScope.value.focus == focusedKey && latestDetailScope.value.localMayShow &&
                            LocalEngineHolder.current() === localSource
                    } }
                    val unfinishedMove = rememberUnfinishedClientMove(EnvironmentSnapshots.LOCAL.value, focusedKey.infoHash)
                    val legacyQueueRegistration = localQueueRegistration.takeIf { focusedKey.identity.v2 == null }
                    if (legacyQueueRegistration != null || (localMoveSession && moveReceipt != null) ||
                        (localMoveReadable && current && ((outbound + addOnlyTargets).isNotEmpty() || unfinishedMove))) {
                        ProtocolClientOperationsPanel(
                            hash = focusedKey.infoHash,
                            clientLabel = tr("common.this_device", "this device"),
                            sourceClientId = EnvironmentSnapshots.LOCAL.value,
                            observedStarted = details.observation?.started,
                            current = current && localMoveReadable && focusedKey.infoHash.matches(V1_TRANSFER_HASH),
                            createOperations = localClientOperations,
                            onChanged = {},
                            moveTargets = outbound + addOnlyTargets,
                            moveConnections = moveConnections,
                            moveOnly = true,
                            operationActivity = { protocolActionActivity = it },
                            localQueueGeneration = legacyQueueRegistration,
                            routingRegistration = details.observation?.let { row ->
                                val token = row.localRegistration
                                val place = row.reportedSaveFolder
                                if (token != null && place != null && row.key == focusedKey && focusedKey.identity.v2 == null)
                                    io.github.gamesbyian.chunks.rpc.LocalJobRegistration(token, place) else null
                            },
                            suggestedTarget = moveSuggestionFor(outbound),
                            routingMetadataPending = details.observation?.metadataPending,
                            suggestForFiles = { names -> moveSuggestionFor(outbound, names) },
                            sourceAliasScope = aliasScopes[focusedKey.environment],
                            sourceGeneration = EnvironmentSnapshots.LOCAL.value,
                            canReconcile = localMoveReadable,
                            isOwnerCurrent = {
                                latestDetailScope.value.focus == focusedKey && latestDetailScope.value.localMayShow &&
                                    LocalEngineHolder.current() === localSource
                            }
                        )
                    }
                }
            }) else null,
            exactServerOperations = if (canShowExactRemoval ||
                (serverMoveSession && moveReceipt != null)) ({
                val owner = requireNotNull(server)
                val mutation = requireNotNull(owner.lifecycle)
                val boundRemote = requireNotNull(activeRemoteForRemoval)
                val boundRow = exactRemoteRow
                val operationsStale = owner.stale ||
                    details.readState != TransferDetailReadState.CURRENT ||
                    sourcesByEnvironment[focusedKey.environment]
                        ?.canClaimCompleteLiveInventory != true
                DetailsColumn {
                    if (canShowExactRemoval && boundRow != null) {
                        RemoteHashRecheckControl(
                            remote = boundRemote, transfer = boundRow,
                            aliasScope = owner.aliasScope,
                            snapshotStale = operationsStale, mainView = owner.fullView,
                            onMutationStarted = mutation.begin, onSettled = mutation.settled
                        )
                        // The SAME exact authenticated adapter and lease. File
                        // reads are explicit, bounded and privacy-gated; the
                        // already-reviewed existing priority/ordering components
                        // independently verify every consequential write.
                        CanonicalRemoteFilesControls(
                            remote = boundRemote, transfer = boundRow,
                            aliasScope = owner.aliasScope,
                            snapshotStale = operationsStale,
                            mainView = owner.fullView,
                            snapshotRevision = owner.snapshotRevision,
                            onMutationStarted = mutation.begin,
                            onSettled = mutation.settled,
                            recoveryActivity = { recoveryActivity = it },
                            recoveryOwnerCurrent = {
                                val live = latestDetailScope.value
                                live.focus == focusedKey && live.serverMayShow && live.serverId == focusedKey.environment &&
                                    verifiedCombinedLifecycleOwner(live.server, live.serverId) === boundRemote
                            },
                            retainDuringRefresh = details.readState == TransferDetailReadState.CURRENT ||
                                details.readState == TransferDetailReadState.STALE,
                            files = serverId?.let { RemoteFilesOwner(it.value,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent", copyOwner) }
                        )
                        // F08.07: the same exact adapter and lease, one read-only peer read on request.
                        val peerClient = remember(boundRemote) {
                            io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(boundRemote)
                        }
                        InSection(DetailsSection.PEERS) {
                            RemotePeerChecks(boundRow.hash,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                                current = !operationsStale, client = peerClient, copyOwner = copyOwner)
                            RemoteDetailsPeers(boundRow.hash,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                                current = !operationsStale, client = peerClient)
                        }
                        InSection(DetailsSection.COPY) {
                            LocalToClientFillControl(boundRow.hash,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                                generation = boundRemote, current = !operationsStale,
                                complete = boundRow.completedBytes == boundRow.sizeBytes, createClient = { peerClient },
                                isOwnerCurrent = { copyOwner?.current() == true }) { boundRemote.peerSource(boundRow.hash) }
                            ServerToServerFillControl(focusedKey.identity,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent", host = null,
                                generation = boundRemote, current = !operationsStale,
                                complete = boundRow.completedBytes == boundRow.sizeBytes, others = protocolMoveTargets,
                                createClient = { peerClient }) { copyOwner?.current() == true }
                        }
                        InSection(DetailsSection.PEERS) {
                            // F08.12: the same adapter, one read-only tracker read on request.
                            RemoteTrackerStatusCheck(boundRow.hash,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                                current = !operationsStale, client = peerClient, copyOwner = copyOwner)
                        }
                        RemoteDetailsSources(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            serverId?.value, current = !operationsStale, client = peerClient,
                            ownerCurrent = { copyOwner?.current() == true })
                        InSection(DetailsSection.PEERS) {
                            RemoteAnnounceControl(boundRow.hash,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                                focusedKey.environment.value, current = !operationsStale, client = peerClient,
                                ownerCurrent = { copyOwner?.current() == true })
                        }
                        InSection(DetailsSection.DIAGNOSTICS) {
                            RemoteStallControl(boundRow.hash,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                                focusedKey.environment.value, running = boundRow.started && boundRow.completedBytes < boundRow.sizeBytes,
                                current = !operationsStale, client = peerClient,
                                ownerCurrent = { copyOwner?.current() == true },
                                saved = { RTorrentStallClient.saved(it, focusedKey.environment.value) })
                        }
                        InSection(DetailsSection.PEERS) {
                            // F08.11: rTorrent's list read has no swarm counts; one read-only read on request.
                            RemoteSwarmHealthCheck(boundRow.hash,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                                current = !operationsStale, client = peerClient, copyOwner = copyOwner)
                        }
                        if (!operationsStale && copyOwner != null) {
                            RTorrentPieceMapPanel(boundRemote, boundRow.hash, boundRow.started) { copyOwner.current() }
                        }
                        InSection(DetailsSection.STORAGE) {
                            // F03.24: the same adapter; the original torrent only through the read-only ruTorrent source export.
                            RemoteFilesOnThisDevice(boundRow.hash,
                                labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                                clientId = requireNotNull(serverId).value, current = !operationsStale, client = peerClient,
                                metainfo = { boundRemote.readOriginalMetainfo(it) },
                                copyOwner = copyOwner, folderPicker = requireNotNull(mappingFolderPicker))
                        }
                        InSection(DetailsSection.SHARE) {
                            if (!operationsStale) key(serverId, boundRemote, boundRow.hash) {
                                MetainfoReviewSection(
                                    infoHash = boundRow.hash, read = { boundRemote.readOriginalMetainfo(boundRow.hash) },
                                    enabled = true, reviewTag = ChunksSemantics.DETAILS_RTORRENT_METAINFO_REVIEW,
                                    shareTag = null, explainFailure = null, copyOwner = copyOwner,
                                    unavailableMessage = tr("combined_transfers_screen.the_connected_rutorrent_source_plugin_did_not",
                                        "The connected ruTorrent Source plugin did not provide a complete .torrent definition for " +
                                        "this transfer.")
                                )
                            }
                            TransferMagnetShareSection(boundRow.hash, boundRow.name, isPrivate = null,
                                enabled = !operationsStale, tag = "chunks.details.rtorrent.share")
                        }
                    }
                    // Use the exact same Copy/Move receipt controller as the
                    // other protocols. Existing rTorrent lifecycle/Remove/Files
                    // controls remain authoritative and are never duplicated.
                    val unfinishedMove = rememberUnfinishedClientMove(requireNotNull(serverId).value, focusedKey.infoHash)
                    val connectedTargets = protocolMoveTargets.filter { it.id != requireNotNull(serverId).value } +
                        listOfNotNull(localMoveTarget)
                    if ((((connectedTargets + addOnlyTargets).isNotEmpty() || unfinishedMove) && !operationsStale) ||
                        (moveReceipt != null && serverMoveSession)) {
                        ProtocolClientOperationsPanel(
                            hash = focusedKey.infoHash,
                            clientLabel = labels[requireNotNull(serverId)]?.withoutRemotePrefix() ?: "rTorrent",
                            sourceClientId = serverId.value,
                            observedStarted = details.observation?.started,
                            current = details.readState == TransferDetailReadState.CURRENT &&
                                !operationsStale && focusedKey.infoHash.matches(V1_TRANSFER_HASH),
                            // Stable per bound session: a new adapter per recomposition
                            // would re-read the server session on every list refresh.
                            createOperations = remember(boundRemote) {
                                {
                                    io.github.gamesbyian.chunks.rpc.ClientOperations(
                                        io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(boundRemote))
                                }
                            },
                            onChanged = owner.refresh,
                            moveTargets = connectedTargets + addOnlyTargets,
                            moveConnections = moveConnections,
                            moveOnly = true,
                            operationActivity = { protocolActionActivity = it },
                            suggestedTarget = moveSuggestionFor(connectedTargets),
                            routingMetadataPending = details.observation?.metadataPending,
                            suggestForFiles = { names -> moveSuggestionFor(connectedTargets, names) },
                            sourceAliasScope = aliasScopes[focusedKey.environment],
                            sourceGeneration = boundRemote.commandGeneration,
                            canReconcile = serverMoveReadable,
                            isOwnerCurrent = {
                                latestDetailScope.value.focus == focusedKey && latestDetailScope.value.serverId == serverId &&
                                    latestDetailScope.value.serverMayShow &&
                                    verifiedCombinedLifecycleOwner(latestDetailScope.value.server, serverId) === boundRemote
                            }
                        )
                    }
                    // rTorrent has no native seeding limits; its global throttles still cap uploads.
                    val seedingEnvironment = io.github.gamesbyian.chunks.seeding.RemoteSeeding.environmentOf(boundRemote)
                    if (seedingEnvironment != null && focusedKey.infoHash.matches(V1_TRANSFER_HASH)) {
                        InSection(DetailsSection.SPEED) {
                            ProtocolSeedingExplanation(focusedKey.infoHash,
                                labels[requireNotNull(serverId)]?.withoutRemotePrefix() ?: "rTorrent", seedingEnvironment) {
                                loadSeedingFacts(context, seedingEnvironment, focusedKey.infoHash,
                                    io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(boundRemote), limitsSupported = false)
                            }
                        }
                    }
                }
            }) else protocolOperations,
            onOpenOwningList = openFor(focusedKey),
            copyOwner = copyOwner,
            onCheckCapabilities = readOnlyProbe?.let { probe ->
                { detailProbes.requestCapabilities(probeBinding, probe) }
            },
            capabilityCheckInProgress = detailProbes.capabilityInProgress,
            capabilityCheckError = detailProbes.capabilityError,
            onInspectStall = stallProbe?.let { inspect ->
                { detailProbes.requestStall(probeBinding, inspect) }
            },
            stallCheckInProgress = detailProbes.stallInProgress,
            stallReport = detailProbes.stallReport,
            stallCheckError = detailProbes.stallError,
            similar = { transfer ->
                SimilarTransfersHost(transfer.key, { sources },
                    environmentLabel = { labels[it] },
                    environmentColor = { id -> hueFor(id)?.let { it.displayColor } ?: ChunksColors.Outline },
                    onOpen = { key -> savedDetailTarget = arrayListOf(key.environment.value, key.storedIdentity()) })
            }
        )
        }
        ActivityStrip(activityItems)
        if (showNavigationFooter) AuthenticatedTransfersFooter(
            optionsOpen = null,
            onTransfers = { savedDetailTarget = null },
            onAdd = onAddToLocal ?: onOpenLocal,
            onOptions = { savedDetailTarget = null; disclosures.showingViewOptions = true },
            onConnections = onConnections,
            activeDestination = FooterDestination.TRANSFERS
        )
        }
    } else {
    // The same measured Transfers / Add / Options footer as the local device and
    // rTorrent lists. Each action only moves within this view: Add leads to
    // the explicit destination choices, never to an inferred environment.
    val textSelection = remember(batchIdentity, query.scope, query.filter, query.search) { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(textSelection.value) { textSelection.value = false }
    // Presentation only. Leaving the list closes the revealed row.
    val swipedRow = remember(batchIdentity) { SwipedRow() }
    fun openRowReview(row: UnifiedTransferObservation, review: TransferRowReview) {
        if (review == TransferRowReview.REMOVE) {
            // Asks beside the card, in the place of its swipe actions, so the list keeps its place.
            TransferRemovals.dismiss(row.key)
            swipedRow.value = rowKeyText(row.key)
            removalHost.ask(row.key, true)
            return
        }
        if (review == TransferRowReview.MOVE) TransferRowReviewRequest.open(row.key, review)
        DetailsShortcut.open(row.key, if (review == TransferRowReview.MOVE) DetailsSection.COPY else DetailsSection.SHARE)
        savedDetailTarget = arrayListOf(row.key.environment.value, row.key.storedIdentity())
    }
    val showTransferRow: @Composable (UnifiedTransferObservation) -> Unit = { row ->
        val source = sourcesByEnvironment[row.key.environment]
        if (textSelection.value) {
            val reviewedQuery = query
            val profile = protocolProfiles.singleOrNull { it.environment == row.key.environment }
            CombinedInventoryTextRow(row, rowLabels[row.key.environment].orEmpty(), source,
                session = latestDetailScope, protocol = profile, protocolCurrent = protocolOwnerCurrent,
                selectionCurrent = {
                    textSelection.value && query == reviewedQuery &&
                        latestBatchIdentity.value == batchIdentity &&
                        TransferPrivacyPolicyStore.revision == policyRevision &&
                        TransferPrivacyRuntime.lifecycleRevision == privacyRevision &&
                        TransferPrivacyRuntime.visibilityRevision == privacyVisibilityRevision
                })
        } else TransferRowSwipe(rowKeyText(row.key), row.displayName, swipedRow,
            enabled = !batchControls.selecting && !batchControls.findingFiles,
            available = commandsReady(row.key), removal = SwipeRemoval(removalHost, row),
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
                    savedDetailTarget = arrayListOf(row.key.environment.value, row.key.storedIdentity())
                },
                expanded = rowKeyText(row.key) in expandedRows,
                onToggleExpanded = if (batchControls.selecting || batchControls.findingFiles) null else ({
                    val id = rowKeyText(row.key)
                    expandedRows = if (id in expandedRows) expandedRows - id else expandedRows + id
                }),
                actions = Modifier.transferRowActions(!batchControls.selecting && !batchControls.findingFiles) { openRowReview(row, it) },
                controls = if (batchControls.selecting || batchControls.findingFiles) null else ({ expanded ->
                    TransferRowControls(row, expanded, fresh = source?.canClaimCompleteLiveInventory == true,
                        connected = commandsReady(row.key),
                        recheck = rowRecheck(row, commandsReady(row.key),
                            running = batchControls.quickRunning == row.key && batchControls.quickRecheck,
                            busy = batchControls.quickRunning != null || batchControls.batchRunning ||
                                TransferRemovals.run(row.key)?.phase == RemovalPhase.RUNNING),
                        onRecheck = {
                            val owner = batchIdentity
                            ProtocolOperationReceipts.install(context)
                            startRowRecheck(row, batchControls, batchScope, protocolProfiles, protocolAllowed, aliasScopes,
                                protocolOwnerCurrent, server, serverId, protocolSources) {
                                latestBatchIdentity.value == owner && TransferPrivacyPolicyStore.revision == policyRevision &&
                                    TransferPrivacyRuntime.lifecycleRevision == privacyRevision
                            }
                        },
                        notes = listOfNotNull(quickBlock(row)) + batchControls.quickResults[row.key].orEmpty(),
                        open = { section ->
                            DetailsShortcut.open(row.key, section)
                            savedDetailTarget = arrayListOf(row.key.environment.value, row.key.storedIdentity())
                        }) { cell -> quickStartStop(row, cell, true) }
                }),
                presentation = query.rowPresentation)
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
    Column(Modifier.fillMaxSize().dismissesSwipe(swipedRow)) {
    val activeListState = if (fileMode) fileListState else listState
    val showBackToTop = rememberReturnToTop(
        activeListState, result.transfers.isNotEmpty() && !firstRunVisible && !checkingFreshLocal, viewportHeightPx
    )
    ListRefreshBox(listRefresh, Modifier.weight(1f).chunkCanvas()) {
        LazyColumn(Modifier.fillMaxSize().testTag(ChunksSemantics.TRANSFERS_SCREEN).semantics { paneTitle = tr("common.transfers",
            "Transfers") }.padding(horizontal = ScreenInset)
                .onSizeChanged { viewportHeightPx.intValue = it.height },
            state = activeListState, contentPadding = PaddingValues(top = 8.dp, bottom = if (!highlight.room) LIST_END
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
            val available = labels.keys.toSet()
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .testTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // With up to three environments the individual chips fit; All
                // would duplicate their default selected state and waste width.
                if (shouldShowAllEnvironmentChip(labels.size)) FilterChip(
                    selected = query.scope == EnvironmentViewScope.All,
                    onClick = { update(query.copy(scope = EnvironmentViewScope.All)) },
                    label = { Text(tr("common.all", "All")) }, modifier = Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = tr("combined_transfers_screen.show_all_clients", "Show all clients") })
                labels.forEach { (id, label) ->
                    val visible = environmentVisible(query.scope, id)
                    // A locked/unobserved inventory must say ?, never invent 0.
                    val source = sources.firstOrNull { it.environment == id }
                    val availability = source?.availability
                    val unavailable = availability == EnvironmentAvailability.OFFLINE ||
                        availability == EnvironmentAvailability.LOCKED
                    val shortName = environmentToggleName(id, rowLabels[id] ?: label)
                    val count = environmentScopeCount(source)
                    FilterChip(selected = visible,
                        onClick = { update(query.copy(scope =
                            toggleEnvironmentVisibility(query.scope, id, available))) },
                        label = { Text("$shortName ($count)" + when (availability) {
                            EnvironmentAvailability.OFFLINE -> tr("combined_transfers_screen.offline", " · offline")
                            EnvironmentAvailability.LOCKED -> tr("combined_transfers_screen.locked", " · locked")
                            else -> ""
                        }, maxLines = 1) },
                        leadingIcon = {
                            // A dark (light theme: white) ring keeps every hue distinct on the selected fill.
                            if (visible) Box(Modifier.size(18.dp).background(ChunksColors.OnAccent,
                                androidx.compose.foundation.shape.CircleShape),
                                contentAlignment = Alignment.Center) { EnvironmentDot(hueFor(id)) }
                            else EnvironmentDot(hueFor(id))
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                            .testTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES + "." + id.value)
                            .semantics {
                            contentDescription = tr("combined_transfers_screen.currently_unavailable",
                                "{detail}, {detail2}{unavailable, select, yes {, currently unavailable} other {}}",
                                (if (visible) tr("combined_transfers_screen.showing", "Showing ") else tr("combined_transfers_screen.hidden", "Hidden: ")) +
                                label, (if (count == "?") tr("combined_transfers_screen.count_unknown", "count unknown") else tr("common.transfers_2", "{count} transfers", count)), unavailable)
                        })
                }
            }
            if (query.scope == EnvironmentViewScope.Only(emptySet())) Text(
                tr("combined_transfers_screen.choose_a_client_above_to_see_its", "Choose a client above to see its transfers."),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 4.dp))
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
                                latestBatchIdentity.value == batchIdentity && TransferPrivacyPolicyStore.revision == policyRevision &&
                                    TransferPrivacyRuntime.lifecycleRevision == privacyRevision &&
                                    TransferPrivacyRuntime.visibilityRevision == privacyVisibilityRevision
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
                        fileMode && latestBatchIdentity.value == batchIdentity &&
                            TransferPrivacyPolicyStore.revision == policyRevision &&
                            TransferPrivacyRuntime.lifecycleRevision == privacyRevision &&
                            TransferPrivacyRuntime.visibilityRevision == privacyVisibilityRevision
                    },
                    priorityRun = batchControls.filePriority, priorityScope = batchScope, priorityOwnerCurrent = { false },
                    onOpen = { key -> savedDetailTarget = arrayListOf(key.environment.value, key.storedIdentity()) },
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
                                    latestBatchIdentity.value == batchIdentity &&
                                    TransferPrivacyPolicyStore.revision == policyRevision &&
                                    TransferPrivacyRuntime.lifecycleRevision == privacyRevision &&
                                    TransferPrivacyRuntime.visibilityRevision == privacyVisibilityRevision
                            },
                            open = { key ->
                                batchControls.findingFiles = false
                                batchControls.fileSelection = emptySet()
                                savedDetailTarget = arrayListOf(key.environment.value, key.storedIdentity())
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
                            latestBatchIdentity.value == batchIdentity &&
                            TransferPrivacyPolicyStore.revision == policyRevision &&
                            TransferPrivacyRuntime.lifecycleRevision == privacyRevision &&
                            TransferPrivacyRuntime.visibilityRevision == privacyVisibilityRevision
                    },
                    priorityRun = batchControls.filePriority,
                    priorityScope = batchScope,
                    priorityOwnerCurrent = {
                        latestBatchIdentity.value == batchIdentity &&
                            TransferPrivacyPolicyStore.revision == policyRevision &&
                            TransferPrivacyRuntime.lifecycleRevision == privacyRevision
                    },
                    onOpen = { key ->
                        // Do not retain private search terms or selection when leaving the search task.
                        batchControls.findingFiles = false
                        batchControls.fileSelection = emptySet()
                        savedDetailTarget = arrayListOf(key.environment.value, key.storedIdentity())
                    }
                )
            }
        }
        if (disclosures.tool == TransferTool.NAMES && !textSelection.value) combinedNameReviews(
            result.sources.filter { it.environment != EnvironmentSnapshots.LOCAL && it.environment != serverId },
            aliasScopes, labels, nameReviews, batchScope, snapshotRevision = privacyVisibilityRevision.toLong()) {
            latestBatchIdentity.value == batchIdentity && TransferPrivacyPolicyStore.revision == policyRevision &&
                TransferPrivacyRuntime.lifecycleRevision == privacyRevision &&
                TransferPrivacyRuntime.visibilityRevision == privacyVisibilityRevision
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
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (disclosures.showingSourceStatus || result.sources.size > 1 || result.hasIncompleteOrStaleSource ||
                    listings.values.any { it.error != null || it.loading } ||
                    protocolSources.listings.values.any { it.failed || it.loading }) {
                    OutlinedButton(
                        onClick = { disclosures.showingSourceStatus = !disclosures.showingSourceStatus },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text(if (disclosures.showingSourceStatus) tr("combined_transfers_screen.hide_client_status", "Hide client status")
                        else tr("combined_transfers_screen.client_status_sources",
                            "Client status · {sourcesCount} sources",
                            result.sources.size)) }
                }
                // The first-fold count is recycled when the user scrolls down
                // to investigate a failed server. Keep ONE freshness warning
                // beside the exact-source rows without moving diagnostics up.
                if (disclosures.showingSourceStatus && result.hasIncompleteOrStaleSource) {
                    Text(tr("combined_transfers_screen.some_clients_are_offline_or_out_of",
                        "Some clients are offline or out of date. Saved transfer lists may have changed. Check each client's status " +
                        "below."),
                        style = MaterialTheme.typography.bodySmall, color = ChunksColors.Yellow)
                }
                if (disclosures.showingSourceStatus) result.sources.forEach { source ->
                    val listing = activeSavedScopes[source.environment]?.let { witness ->
                        listings[source.environment]?.takeIf { it.sourceAliasScope == witness }
                    }
                    val protocolProfile = protocolProfiles.firstOrNull {
                        it.environment == source.environment
                    }
                    val protocolListing = protocolProfile?.let { profile ->
                        protocolSources.listings[source.environment]
                            ?.takeIf { it.witness == profile.identityWitness }
                    }
                    val status = when {
                        source.environment in invalidSavedProfiles ->
                            tr("combined_transfers_screen.saved_account_identity_could_not_be_verified",
                                "Saved account identity could not be verified; reconnect this profile")
                        privacyEvidence == null ->
                            tr("combined_transfers_screen.privacy_policy_not_yet_verified_transfers_hidden",
                                "Privacy policy not yet verified; transfers hidden")
                        protocolListing?.loading == true -> tr("combined_transfers_screen.loading_read_only_list",
                            "Loading read-only list…")
                        protocolListing?.failed == true && protocolListing.snapshot == null ->
                            tr("combined_transfers_screen.could_not_load_this_client_read_only", "Could not load this client (read-only)")
                        protocolListing?.failed == true ->
                            tr("combined_transfers_screen.refresh_failed_showing_last_read_only_list",
                                "Refresh failed; showing last read-only list")
                        listing?.loading == true -> tr("combined_transfers_screen.loading_list", "Loading list…")
                        listing?.error != null && listing.observedAtEpochMillis == null ->
                            tr("combined_transfers_screen.could_not_load", "Could not load ({error})", listing.error)
                        listing?.error != null ->
                            tr("combined_transfers_screen.refresh_failed_showing_last_list",
                                "Refresh failed ({error}), showing last list",
                                listing.error)
                        else -> availabilityText(source)
                    }
                    Text(tr("combined_transfers_screen.transfers",
                        "{labels}: {status} · {transfersCount} transfers",
                        labels[source.environment].orEmpty(), status, source.transfers.size), style = MaterialTheme.typography.bodySmall)
                    refreshMode?.let { mode ->
                        val clock = SystemClock.elapsedRealtime()
                        protocolListing?.takeIf { it.failed }?.let {
                            mode.retryText(it.failures, it.lastAttemptAt, clock, it.signInRefused)
                        } ?: listing?.takeIf { it.error != null }?.let {
                            mode.retryText(it.failures, it.lastAttemptAt, clock, it.signInRefused)
                        }
                    }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (source.environment != EnvironmentSnapshots.LOCAL &&
                        source.availability != EnvironmentAvailability.LOCKED) {
                        source.observedAtEpochMillis?.let { at ->
                            val time = remember(at) {
                                java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                                    java.text.DateFormat.SHORT).format(java.util.Date(at))
                            }
                            Text(tr("combined_transfers_screen.last_refreshed", "Last refreshed {time}", time), style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.exactValues { time(tr("combined_transfers_screen.last_refreshed_2", "Last refreshed"), at) })
                        }
                    }
                    if (protocolProfile != null && source.environment in protocolAllowed) {
                        val label = labels[source.environment].orEmpty()
                        OutlinedButton(
                            onClick = { protocolSources.reload(source.environment) },
                            enabled = protocolListing?.loading != true,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                                contentDescription = tr("combined_transfers_screen.refresh_transfers_on_read_only",
                                    "Refresh transfers on {label}; read only",
                                    label)
                            }
                        ) { Text(if (protocolListing?.loading == true) tr("combined_transfers_screen.loading_transfers",
                            "Loading {label} transfers…",
                            label)
                            else tr("combined_transfers_screen.refresh_transfers", "Refresh {label} transfers", label)) }
                    }
                    loadable.firstOrNull { it.id == source.environment.value }?.let { profile ->
                        val label = labels[source.environment].orEmpty()
                        val verb = if (listing?.observedAtEpochMillis == null) tr("combined_transfers_screen.load", "Load") else tr("common.refresh", "Refresh")
                        OutlinedButton(
                            onClick = { loadSavedServers(listOf(profile)) },
                            enabled = listing?.loading != true,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                                contentDescription = tr("combined_transfers_screen.transfers_on_read_only",
                                    "{verb} transfers on {label}; read only",
                                    verb, label)
                                stateDescription = if (listing?.loading == true) tr("combined_transfers_screen.loading", "Loading") else tr("common.ready", "Ready")
                            }
                        ) { Text(if (listing?.loading == true) tr("combined_transfers_screen.loading_transfers",
                            "Loading {label} transfers…",
                            label)
                            else tr("combined_transfers_screen.transfers_2", "{verb} {label} transfers", verb, label)) }
                    }
                }
                if (loadable.isNotEmpty()) OutlinedButton(enabled = listings.none { (id, listing) ->
                    listing.loading && activeSavedScopes[id] == listing.sourceAliasScope
                },
                    onClick = {
                        loadSavedServers(loadable)
                    }, modifier = Modifier.heightIn(min = 48.dp)) {
                    // Reads already happen automatically; this is an immediate
                    // read-only refresh, never a sign-in or command.
                    Text(tr("combined_transfers_screen.refresh_other_saved_remote_clients", "Refresh other saved remote clients"))
                }
                if (result.missingSelectedEnvironments.isNotEmpty()) Text(
                    tr("combined_transfers_screen.no_longer_set_up_choose_all_or",
                        "{missingSelectedEnvironmentsCount} no longer set up. Choose All or reselect clients.",
                        (result.missingSelectedEnvironments.size.let { n -> if (n == 1) tr("combined_transfers_screen.1_selected_client_is",
                        "1 selected client is") else tr("combined_transfers_screen.selected_clients_are",
                        "{n} selected clients are",
                        n) })), style = MaterialTheme.typography.bodySmall,
                    color = ChunksColors.Yellow)
            }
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
    if ((!fileMode && batchControls.selecting && batchControls.offersActions) || clientMove.working) SelectionDock { key(batchIdentity) {
        var more by rememberSaveable { mutableStateOf(false) }
        if (batchControls.selecting) CombinedBatchSection(
            selected = batchControls.selected,
            more = more, onMore = { more = !more },
            visible = result.transfers.map { it.key }.toSet(),
            labels = labels,
            running = batchControls.batchRunning || batchControls.quickRunning != null,
            result = batchControls.batchResult,
            rows = { sources.flatMap { it.transfers } },
            onRemove = { reviewed ->
                batchControls.batchRunning = true
                batchControls.batchResult = emptyList()
                val owner = batchIdentity
                val chosenProfiles = typedLifecycleProfiles(protocolProfiles, protocolAllowed,
                    reviewed.mapTo(mutableSetOf()) { it.key.environment }, protocolSources.registration)
                val targets = typedRemoveTargets(chosenProfiles, labels, { protocolOwnerCurrent(it) },
                    protocolSources.registration) + localRemoveTarget(context) +
                    rtorrentRemoveTarget({ latestDetailScope.value.server }, serverId, "rTorrent")
                batchScope.launch {
                    if (latestBatchIdentity.value != owner) return@launch
                    try {
                        val lines = removeSelectedJobs(context, reviewed, targets) {
                            latestBatchIdentity.value == owner
                        }
                        if (latestBatchIdentity.value == owner) batchControls.batchResult = lines
                    } finally {
                        if (latestBatchIdentity.value == owner) {
                            batchControls.selected = emptySet()
                            batchControls.batchRunning = false
                            chosenProfiles.forEach { protocolSources.reload(it.environment) }
                        }
                    }
                }
            },
            onClear = { batchControls.selected = emptySet() },
            onRun = { start ->
                batchControls.batchRunning = true
                batchControls.batchResult = emptyList()
                val chosen = batchControls.selected
                val snapshot = sources
                val owner = batchIdentity
                val lifecycle = server?.lifecycle
                val capturedServer = server
                val targetServer = serverId
                val chosenProfiles = typedLifecycleProfiles(protocolProfiles, protocolAllowed,
                    chosen.mapTo(mutableSetOf()) { it.environment }, protocolSources.registration)
                ProtocolOperationReceipts.install(context)
                val typedReceipts = ProtocolOperationReceipts.owner
                batchScope.launch {
                    // Dispatch may be queued behind a server/account switch.
                    if (latestBatchIdentity.value != owner) return@launch
                    var unconfirmedLocalStops = 0
                    try {
                        val queueResults = mutableListOf<String>()
                        val report = describeCombinedBatchSafely({ labels[it] ?: it.value }) {
                            runCombinedLifecycle(chosen, start, snapshot, lifecycle, targetServer,
                                serverSource = capturedServer,
                                localStart = capacityDialog.startHandler(context, chosen, queueResults) {
                                    latestBatchIdentity.value == owner
                                },
                                reviewStillCurrent = { latestBatchIdentity.value == owner },
                                onLocalStopCheckpointUnconfirmed = { unconfirmedLocalStops++ },
                                typed = combinedTypedLifecycle(chosenProfiles, snapshot, typedReceipts, {
                                    latestBatchIdentity.value == owner && protocolOwnerCurrent(it)
                                }, protocolSources.registration))
                        }
                        // A late completion is evidence about the OLD owner only.
                        if (latestBatchIdentity.value == owner) {
                            val warning = io.github.gamesbyian.chunks.model.LocalStoppedCheckpointBudget
                                .warning(unconfirmedLocalStops)
                            batchControls.batchResult = report + queueResults + listOfNotNull(warning.trim().takeIf { it.isNotEmpty() })
                        }
                    } finally {
                        if (latestBatchIdentity.value == owner) {
                            batchControls.selected = emptySet()
                            batchControls.batchRunning = false
                            chosenProfiles.forEach { protocolSources.reload(it.environment) }
                        }
                    }
                }
            }
        )
        if (more && serverPrivacy?.mayShow == true) CombinedSelectionRecoveryAction(
            server, serverId, batchControls.selected, result.transfers, !batchControls.batchRunning,
            batchRecoveryActivity, { batchRecoveryActivity = it }
        ) { expectedServer ->
            val live = latestDetailScope.value
            latestBatchIdentity.value == batchIdentity && live.serverMayShow &&
                verifiedCombinedLifecycleOwner(live.server, live.serverId) === expectedServer
        }
        if (more && batchControls.selected.size in 2..8) CombinedTransmissionSelectionRecovery(
            protocolProfiles, protocolAllowed, sourcesByEnvironment, batchControls.selected, result.transfers,
            !batchControls.batchRunning, batchRecoveryActivity, { batchRecoveryActivity = it },
            onChanged = { protocolSources.reload(it) }
        ) { profile -> latestBatchIdentity.value == batchIdentity && protocolOwnerCurrent(profile) }
        if ((more && batchControls.selected.isNotEmpty()) || clientMove.working)
            CombinedClientBatchTools(protocolSources, clientMove, batchControls, sources, protocolProfiles, protocolAllowed, aliasScopes,
                protocolOwnerCurrent, server.takeIf { serverPrivacy?.mayShow == true && !it.staleOrMissing() }, serverId,
                localPrivacy.mayShow && !(inventory.localRunning && inventory.localFrame.stale), labels, batchScope, onChanged = { touched ->
                    protocolProfiles.filter { it.id in touched }.forEach { protocolSources.reload(it.environment) }
                    if (serverId?.value in touched) server?.refresh?.invoke()
                }) {
                latestBatchIdentity.value == batchIdentity &&
                    TransferPrivacyPolicyStore.revision == policyRevision &&
                    TransferPrivacyRuntime.lifecycleRevision == privacyRevision &&
                    TransferPrivacyRuntime.visibilityRevision == privacyVisibilityRevision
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
        savedDetailTarget = arrayListOf(key.environment.value, key.storedIdentity())
    }
    } // measured footer + viewport
    }
}

@Composable
private fun CombinedSelectionRecoveryAction(
    source: CombinedServerSource?,
    environment: EnvironmentId?,
    selection: Set<UnifiedTransferKey>,
    visible: List<UnifiedTransferObservation>,
    enabled: Boolean,
    activity: StripItem?,
    publish: (StripItem?) -> Unit,
    current: (RTorrentRemote) -> Boolean
) {
    if (selection.size !in 2..8 || source == null || environment == null || !source.fullView) return
    val owner = verifiedCombinedLifecycleOwner(source, environment) ?: return
    val lease = source.lifecycle ?: return
    val eligible = visible.asSequence().filter { it.key.environment == environment && it.key in selection }
        .mapNotNull { authenticatedExactRemovalRow(it.key, source, environment) }
        .filter { !it.started && it.metadataPending != true }.sortedBy { it.hash }.toList()
    SelectedRemoteRecovery(owner, eligible, selection, environment.value, lease, enabled && !source.stale,
        activity, publish) { current(owner) }
}

@Composable
private fun CombinedTransmissionSelectionRecovery(
    profiles: List<CombinedReadOnlyProtocolProfile>, allowed: Set<EnvironmentId>,
    sources: Map<EnvironmentId, EnvironmentTransferSnapshot>, selection: Set<UnifiedTransferKey>,
    visible: List<UnifiedTransferObservation>, enabled: Boolean, activity: StripItem?, publish: (StripItem?) -> Unit,
    onChanged: (EnvironmentId) -> Unit, ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean
) {
    val environment = selection.first().environment
    if (environment !in allowed || selection.any { it.environment != environment }) return
    val profile = profiles.singleOrNull {
        it.environment == environment && it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.TRANSMISSION &&
            it.operations != null
    } ?: return
    val rows = visible.mapNotNull { observation ->
        val key = observation.key
        if (key !in selection || key.identity.v2 != null || !key.infoHash.matches(V1_TRANSFER_HASH) ||
            observation.started != false || observation.metadataPending == true) return@mapNotNull null
        val path = observation.reportedSaveFolder ?: return@mapNotNull null
        val bytes = observation.sizeBytes ?: return@mapNotNull null
        RemoteTransfer(key.infoHash, observation.originalName, bytes, observation.completedPayloadBytes ?: 0L, false, path)
    }.sortedBy { it.hash }
    SelectedTransmissionRecovery(profile, rows, selection,
        enabled && sources[environment]?.canClaimCompleteLiveInventory == true && ownerCurrent(profile),
        activity, publish, { onChanged(environment) }) { ownerCurrent(profile) }
}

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
    batchIdentity: CombinedBatchViewIdentity,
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

private fun availableMoveTargets(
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
private fun addOnlyMoveTargets(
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
private fun biglyReadConnection(profile: CombinedReadOnlyProtocolProfile, sources: CombinedProtocolSources, hash: String,
                                ownerCurrent: () -> Boolean): ProtocolMoveTarget? {
    val reports = sources.listings[profile.environment]?.takeIf { it.witness == profile.identityWitness }?.biglyReports ?: return null
    val job = reports.snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == hash } ?: return null
    return ProtocolMoveTarget(profile.id, profile.label, connectionWitness = profile.identityWitness, ownerCurrent = ownerCurrent) {
        io.github.gamesbyian.chunks.rpc.ClientOperations(BiglyBtLifecycleClient(reports, job))
    }
}

private fun CombinedServerSource?.staleOrMissing() = this == null || stale

/** Queue priority for the selected jobs, one reviewed change per client. */
@Composable
private fun CombinedBatchQueueControls(
    controls: CombinedBatchViewControls, sources: List<EnvironmentTransferSnapshot>,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    protocolSources: CombinedProtocolSources, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    localUsable: Boolean, labels: Map<EnvironmentId, String>, scope: kotlinx.coroutines.CoroutineScope,
    current: () -> Boolean
) {
    if (!controls.selecting) return
    val context = LocalContext.current.applicationContext
    CombinedBatchQueuePriority(sources.flatMap { it.transfers }.filter { it.key in controls.selected },
        enabled = !controls.batchRunning && controls.quickRunning == null,
        targets = {
            ProtocolOperationReceipts.install(context)
            batchQueueTargets(protocolProfiles, protocolAllowed, labels, protocolSources.registration, protocolOwnerCurrent,
                if (localUsable) LocalTorrentClient.forApp(context) else null)
        }, labels = labels, scope = scope, current = current, onRunning = { controls.batchRunning = it },
        onDone = { lines, touched ->
            controls.batchResult = lines
            protocolProfiles.filter { it.environment in touched }.forEach { protocolSources.reload(it.environment) }
        })
}

/** What a selection offers besides Start, Stop and Remove, in one place so the screen itself stays small. */
@Composable
private fun CombinedClientBatchTools(
    protocolSources: CombinedProtocolSources,
    state: ClientBatchMoveState, controls: CombinedBatchViewControls, sources: List<EnvironmentTransferSnapshot>,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    aliasScopes: Map<EnvironmentId, String>, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    server: CombinedServerSource?, serverId: EnvironmentId?, localUsable: Boolean,
    labels: Map<EnvironmentId, String>, scope: kotlinx.coroutines.CoroutineScope,
    onChanged: (Set<String>) -> Unit, current: () -> Boolean
) {
    CombinedBatchQueueControls(controls, sources, protocolProfiles, protocolAllowed, protocolSources,
        protocolOwnerCurrent, localUsable && LocalEngineHolder.current() != null, labels, scope, current)
    CombinedClientBatchMove(state, controls, sources, protocolProfiles, protocolAllowed, aliasScopes,
        protocolOwnerCurrent, server, serverId, localUsable, labels, scope, onChanged, current)
}

/** The signed-in rTorrent as a connection, only while it is the account this list shows. */
private fun rTorrentConnection(server: CombinedServerSource?, serverId: EnvironmentId?, aliasScopes: Map<EnvironmentId, String>):
    ProtocolMoveTarget? {
    val remote = (server?.authenticatedSession as? RTorrentRemote)?.takeIf { it.addAccountScope() == server.aliasScope }
    return if (remote == null || serverId == null) null else ProtocolMoveTarget(serverId.value, "rTorrent", aliasScopes[serverId],
        connectionWitness = remote) {
        io.github.gamesbyian.chunks.rpc.ClientOperations(io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote))
    }
}

/**
 * Checks one transfer's files from its card. On this device that is the check Details runs, with its shared result; on
 * a remote client it is the batch file check for this one transfer. One request, never repeated.
 */
private fun startRowRecheck(
    row: UnifiedTransferObservation, controls: CombinedBatchViewControls, scope: kotlinx.coroutines.CoroutineScope,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    aliasScopes: Map<EnvironmentId, String>, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    server: CombinedServerSource?, serverId: EnvironmentId?, protocolSources: CombinedProtocolSources, current: () -> Boolean
) {
    if (controls.quickRunning != null || controls.batchRunning || !current()) return
    if (row.key.environment == EnvironmentSnapshots.LOCAL) {
        val engine = LocalEngineHolder.current() ?: return
        localRecheckOwner(row)?.let { owner ->
            LocalDetailsRuns.recheck(owner) { if (LocalEngineHolder.current() !== engine) null else engine.recheckDetail(row) }
        }
        return
    }
    val connections = (availableMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent) +
        listOfNotNull(rTorrentConnection(server, serverId, aliasScopes))).associateBy { it.id }
    controls.quickRunning = row.key
    controls.quickRecheck = true
    controls.quickResults = controls.quickResults - row.key
    scope.launch {
        try {
            val lines = BatchRequests.checkOne(row, connections, current)
            if (current()) controls.quickResults = controls.quickResults + (row.key to lines)
        } finally {
            controls.quickRunning = null
            controls.quickRecheck = false
            if (row.key.environment == serverId) server?.refresh?.invoke()
            else protocolSources.reload(row.key.environment)
        }
    }
}

/** Batch Copy/Move over every connected client that Details could use for one job. */
@Composable
private fun CombinedClientBatchMove(
    state: ClientBatchMoveState, controls: CombinedBatchViewControls, sources: List<EnvironmentTransferSnapshot>,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    aliasScopes: Map<EnvironmentId, String>, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    server: CombinedServerSource?, serverId: EnvironmentId?, localUsable: Boolean,
    labels: Map<EnvironmentId, String>, scope: kotlinx.coroutines.CoroutineScope,
    onChanged: (Set<String>) -> Unit, current: () -> Boolean
) {
    val context = LocalContext.current.applicationContext
    val connections = availableMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent) +
        addOnlyMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent) + listOfNotNull(
        rTorrentConnection(server, serverId, aliasScopes),
        if (!localUsable) null else ProtocolMoveTarget(EnvironmentSnapshots.LOCAL.value, tr("common.this_device_2", "This device"),
            aliasScopes[EnvironmentSnapshots.LOCAL]) {
            io.github.gamesbyian.chunks.rpc.ClientOperations(LocalTorrentClient.forApp(context, startForExplicitUse = true))
        })
    // The same names as the rest of the list, which tell two accounts with one label apart.
        .map { it.copy(label = labels[EnvironmentId(it.id)]?.withoutRemotePrefix() ?: it.label) }
    // Like Start and Stop, the whole selection counts, including rows the current view hides.
    val jobs = if (!controls.selecting) emptyList() else sources.flatMap { it.transfers }.filter { it.key in controls.selected }
        .map { ClientBatchJob(it.key, it.displayName, it.started == true) }
    ClientBatchMovePanel(state, jobs, connections, enabled = !controls.batchRunning && controls.quickRunning == null,
        current = current, scope = scope, onRunning = { controls.batchRunning = it }, onChanged = onChanged, read = {
            if (it.id != EnvironmentSnapshots.LOCAL.value) it.createOperations()
            else io.github.gamesbyian.chunks.rpc.ClientOperations(LocalTorrentClient.forApp(context))
        })
    val remotes = connections.filter { it.id != EnvironmentSnapshots.LOCAL.value && !it.addOnly }
    val chosen = if (!controls.selecting) emptyList() else sources.flatMap { it.transfers }.filter { it.key in controls.selected }
    val places = chosen.mapTo(mutableSetOf()) { it.key.environment }
    if (remotes.any { EnvironmentId(it.id) in places }) CombinedBatchRequests(
        chosen.filter { row -> remotes.any { it.id == row.key.environment.value } },
        enabled = !controls.batchRunning && controls.quickRunning == null, connections = { remotes }, scope = scope,
        current = current, onRunning = { controls.batchRunning = it }, onDone = { lines, touched ->
            controls.batchResult = lines
            onChanged(touched)
        })
    if (remotes.any { EnvironmentId(it.id) in places }) CombinedBatchLabels(chosen,
        known = sources.filter { it.environment in places }.flatMap { it.transfers }.flatMap { it.clientLabels.orEmpty() }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key },
        offersCategory = protocolProfiles.any {
            it.environment in places && it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT
        }, enabled = !controls.batchRunning && controls.quickRunning == null, connections = { remotes }, scope = scope,
        current = current, onRunning = { controls.batchRunning = it }, onDone = { lines, touched ->
            controls.batchResult = lines
            onChanged(touched)
        })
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
    if (!visible || server == null || server.staleOrMissing() || !server.fullView) return null
    return ProtocolReceiptCheckSource(requireNotNull(serverId).value, "rTorrent",
        server.transfers.mapTo(mutableSetOf()) { it.hash.lowercase(java.util.Locale.ROOT) },
        { io.github.gamesbyian.chunks.rpc.ClientOperations(io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote)) },
        { verifiedCombinedLifecycleOwner(latest(), serverId) === remote })
}

/** This transient registration is never an Add, Move or automation destination. */
private fun ariaDetailsControls(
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

private class CombinedLocalInventory {
    var localFrame by mutableStateOf(LocalInventoryFrame<LocalTransferStatus>(emptyList(), stale = false))
    var localConfirmed by mutableStateOf(false)
    var localRunning by mutableStateOf(LocalEngineHolder.current() != null)
    var localObservedAt by mutableStateOf<Long?>(null)
    var detailsRequested by mutableStateOf(LocalInventoryDetailDemand())
        private set
    val untouched get() = !localRunning && !localConfirmed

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
