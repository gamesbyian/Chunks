package io.github.gamesbyian.chunks.combined

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.CombinedProtocolSources
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.CombinedSavedProfile
import io.github.gamesbyian.chunks.CombinedServerSource
import io.github.gamesbyian.chunks.ListRefresh
import io.github.gamesbyian.chunks.RemoteInventoryRefresh
import io.github.gamesbyian.chunks.SavedServerListing
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.pollRemoteInventory
import io.github.gamesbyian.chunks.rememberListRefresh
import kotlinx.coroutines.CoroutineScope

/** The saved accounts' lists while the all-clients list is on screen. Reads only: see [SavedServerReader]. */
internal class CombinedInventoryReads(private val reader: SavedServerReader, val refresh: ListRefresh,
                                      private val requested: MutableState<String?>) {
    val listings: Map<EnvironmentId, SavedServerListing> get() = reader.listings
    fun load(profiles: List<CombinedSavedProfile>) = reader.load(profiles)
    /** One read of a saved account the person opened from Connections, once its own lock allows it. */
    fun request(profileId: String) { requested.value = profileId }
}

/**
 * Owns when remote lists are read and how long what they returned is kept: kept lists on return, lists retired with their
 * account or lock, the timer, the person's refresh, and one list asked for by name. Every read goes through the one
 * fenced reader, which checks the exact account and lock itself when the answer arrives. Nothing here signs in.
 *
 * [server] is the signed-in server only while its rows may be shown; [serverLoading] is true even while they may not.
 */
@Composable
internal fun rememberCombinedInventoryReads(
    /** Held by the caller to outlive the screen; null keeps the lists for this visit. */
    listings: MutableState<Map<EnvironmentId, SavedServerListing>>?,
    access: CombinedAccess, view: EnvironmentViewScope, evidencePending: Boolean, verifiedSaved: Map<EnvironmentId, String>,
    server: CombinedServerSource?, serverLoading: Boolean, protocolProfiles: List<CombinedReadOnlyProtocolProfile>,
    protocolSources: CombinedProtocolSources, mode: RemoteInventoryRefresh?, scope: CoroutineScope, onSettled: () -> Unit
): CombinedInventoryReads {
    val active = access.activeSaved
    val loadable = access.loadable
    val holder = listings ?: remember { mutableStateOf<Map<EnvironmentId, SavedServerListing>>(emptyMap()) }
    val currentActive = rememberUpdatedState(active)
    val settled = rememberUpdatedState(onSettled)
    val reader = remember(holder) { SavedServerReader(holder, { currentActive.value }, scope, onSettled = { settled.value() }) }
    LaunchedEffect(reader) { reader.retainAfterReturn() }
    // Privacy evidence is re-read asynchronously on every (re)entry. Until it
    // arrives nothing saved is shown (sources require the active scopes), but a
    // retained listing for an unchanged, verifiable profile is not discarded.
    LaunchedEffect(active, evidencePending) { reader.retire(evidencePending, verifiedSaved) }
    // An explicit refresh reads every client this view may show, at once and in place of any older read.
    // The device list is already read every second. Filters, sorting and position are not touched.
    val refresh = rememberListRefresh(
        reading = serverLoading || reader.listings.values.any { it.loading } ||
            protocolSources.listings.values.any { it.loading },
        failed = reader.listings.values.count { it.error != null } + protocolSources.listings.values.count { it.failed } +
            // An accepted read clears stale; one that failed leaves it set.
            (if (server?.stale == true) 1 else 0)) {
        server?.refresh?.invoke()
        reader.load(loadable, replace = true)
        access.protocolVisible.forEach(protocolSources.reload)
    }
    // Restore every other saved profile's read-only inventory without a tap.
    // The loader re-checks exact identity and privacy itself, and drops any
    // response whose account scope changed while it was in flight.
    val currentLoadable = rememberUpdatedState(loadable)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val protocolIdentities = protocolProfiles.mapNotNull { profile ->
        profile.identityWitness.takeIf { profile.environment in access.protocolVisible }?.let { profile.environment to it }
    }.toMap()
    // A newly verified identity is due immediately. Existing accounts keep their attempt deadlines.
    LaunchedEffect(lifecycle, mode, active, protocolIdentities) {
        if (mode?.periodMillis == null) return@LaunchedEffect
        lifecycle.pollRemoteInventory { now ->
            protocolSources.refreshDue(now)
            val due = reader.due(currentLoadable.value, now, mode)
            if (due.isNotEmpty()) reader.load(due)
        }
    }
    // Changing scope, forgetting the profile, or a live authenticated session
    // all retire the request without any RPC mutation or cross-account fallback.
    val requested = remember { mutableStateOf<String?>(null) }
    LaunchedEffect(requested.value, active, view, access.savedProfiles, access.serverId) {
        val id = requested.value ?: return@LaunchedEffect
        if (access.serverId?.value == id || access.savedProfiles.none { it.id == id } ||
            view != EnvironmentViewScope.Only(setOf(EnvironmentId(id)))) {
            requested.value = null
            return@LaunchedEffect
        }
        val selected = loadable.singleOrNull { it.id == id } ?: return@LaunchedEffect
        requested.value = null
        reader.load(listOf(selected))
    }
    return remember(reader, refresh) { CombinedInventoryReads(reader, refresh, requested) }
}
