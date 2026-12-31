package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Connected rTorrent primary navigation. At 320dp / 200% text, neither action
 * may be compressed to a fixed-height two-button row with clipped labels.
 * The callbacks preserve the owning server screen's existing Add/Refresh gates.
 */
@Composable
internal fun RemoteTransfersPrimaryActions(
    loading: Boolean,
    stale: Boolean,
    onAdd: () -> Unit,
    onRefresh: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // A 412dp local has 376dp after the transfer list's 18dp side
        // gutters. That space fits two normal-text actions; the former 380dp
        // cutoff stacked them and spent an unnecessary extra 52dp row.
        // Narrower than that, two equal halves still fit; large text stacks them.
        val narrow = maxWidth < 340.dp || LocalDensity.current.fontScale >= 1.5f
        if (narrow) {
            ResponsiveActionGroup(maxColumns = 2) { place ->
                Button(onClick = onAdd, enabled = !loading && !stale, modifier = place) { Text(tr("remote_transfers_primary_actions.add_torrent",
                    "+ Add torrent")) }
                OutlinedButton(onClick = onRefresh, enabled = !loading, modifier = place) {
                    Text(if (loading) tr("common.refreshing", "Refreshing…") else tr("common.refresh", "Refresh"))
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAdd, enabled = !loading && !stale,
                    modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                    Text(tr("remote_transfers_primary_actions.add_torrent", "+ Add torrent"))
                }
                OutlinedButton(onClick = onRefresh, enabled = !loading,
                    modifier = Modifier.heightIn(min = 52.dp)) {
                    Text(if (loading) tr("common.refreshing", "Refreshing…") else tr("common.refresh", "Refresh"))
                }
            }
        }
    }
}

/**
 * Wide layouts show the transfer count beside the sort action; compact
 * layouts combine both into one labelled button to avoid another full-height
 * row at 320dp/200% text. Sorting is read-only UI state, not a server command.
 */
@Composable
internal fun RemoteTransfersSortSummary(
    count: Int,
    sortLabel: String,
    onCycleSort: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 380.dp || LocalDensity.current.fontScale >= 1.5f
        if (stacked) {
            // A separate count heading costs a whole row on the smallest screens.
            // Combine the read-only count and the existing sort action into one
            // full-width, wrapping, accessible control. No list state is changed.
            OutlinedButton(
                onClick = onCycleSort,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                    contentDescription = tr("remote_transfers_primary_actions.transfers_shown_sort_by_change_sort",
                        "{count} transfers shown. Sort by {sortLabel}. Change sort",
                        count, sortLabel)
                }
            ) {
                Text(tr("remote_transfers_primary_actions.shown_sort", "{count} shown · Sort: {sortLabel}", count, sortLabel))
            }
        } else {
            Row(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(tr("remote_transfers_primary_actions.shown", "{count} shown", count), style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = onCycleSort, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tr("remote_transfers_primary_actions.sort", "Sort: {sortLabel}", sortLabel))
                }
            }
        }
    }
}
