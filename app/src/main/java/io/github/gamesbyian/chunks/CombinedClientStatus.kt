package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.combined.CombinedAccess
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.UnifiedTransferQueryResult

/** One toggle per client, always above the list: no panel, Apply or Hide step. Each changes only its own client. */
@Composable
internal fun CombinedEnvironmentToggles(
    labels: Map<EnvironmentId, String>, rowLabels: Map<EnvironmentId, String>, sources: List<EnvironmentTransferSnapshot>,
    scope: EnvironmentViewScope, hueFor: (EnvironmentId) -> EnvironmentHue?,
    onChange: ((EnvironmentViewScope) -> EnvironmentViewScope) -> Unit
) {
    val available = labels.keys.toSet()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
        .testTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // With up to three environments the individual chips fit; All
        // would duplicate their default selected state and waste width.
        if (shouldShowAllEnvironmentChip(labels.size)) FilterChip(
            selected = scope == EnvironmentViewScope.All,
            onClick = { onChange { EnvironmentViewScope.All } },
            label = { Text(tr("common.all", "All")) }, modifier = Modifier.heightIn(min = 48.dp)
                .semantics { contentDescription = tr("combined_transfers_screen.show_all_clients", "Show all clients") })
        labels.forEach { (id, label) ->
            val visible = environmentVisible(scope, id)
            // A locked/unobserved inventory must say ?, never invent 0.
            val source = sources.firstOrNull { it.environment == id }
            val availability = source?.availability
            val unavailable = availability == EnvironmentAvailability.OFFLINE ||
                availability == EnvironmentAvailability.LOCKED
            val shortName = environmentToggleName(id, rowLabels[id] ?: label)
            val count = environmentScopeCount(source)
            FilterChip(selected = visible,
                onClick = { onChange { toggleEnvironmentVisibility(it, id, available) } },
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
    if (scope == EnvironmentViewScope.Only(emptySet())) Text(
        tr("combined_transfers_screen.choose_a_client_above_to_see_its", "Choose a client above to see its transfers."),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(top = 4.dp))
}

/** What each client last answered, and its own read-only refresh. Sits after the rows, so that it never delays them. */
@Composable
internal fun CombinedSourceStatus(
    result: UnifiedTransferQueryResult, labels: Map<EnvironmentId, String>, disclosures: CombinedBrowseDisclosures,
    access: CombinedAccess, listings: Map<EnvironmentId, SavedServerListing>, protocolSources: CombinedProtocolSources,
    refreshMode: RemoteInventoryRefresh?, evidencePending: Boolean, onLoad: (List<CombinedSavedProfile>) -> Unit
) {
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
            val listing = access.activeSaved[source.environment]?.let { witness ->
                listings[source.environment]?.takeIf { it.sourceAliasScope == witness }
            }
            val protocolProfile = access.protocolProfiles.firstOrNull {
                it.environment == source.environment
            }
            val protocolListing = protocolProfile?.let { profile ->
                protocolSources.listings[source.environment]
                    ?.takeIf { it.witness == profile.identityWitness }
            }
            val status = when {
                source.environment in access.invalidSaved ->
                    tr("combined_transfers_screen.saved_account_identity_could_not_be_verified",
                        "Saved account identity could not be verified; reconnect this profile")
                evidencePending ->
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
            if (protocolProfile != null && source.environment in access.protocolVisible) {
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
            access.loadable.firstOrNull { it.id == source.environment.value }?.let { profile ->
                val label = labels[source.environment].orEmpty()
                val verb = if (listing?.observedAtEpochMillis == null) tr("combined_transfers_screen.load", "Load") else tr("common.refresh", "Refresh")
                OutlinedButton(
                    onClick = { onLoad(listOf(profile)) },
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
        if (access.loadable.isNotEmpty()) OutlinedButton(enabled = listings.none { (id, listing) ->
            listing.loading && access.activeSaved[id] == listing.sourceAliasScope
        },
            onClick = {
                onLoad(access.loadable)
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
