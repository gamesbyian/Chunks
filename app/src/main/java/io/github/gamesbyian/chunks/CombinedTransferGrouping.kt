package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.model.UnifiedTransferQueryResult

internal fun combinedGroupingLabel(query: UnifiedTransferQuery, byType: Boolean = false) = when {
    byType -> "By type"
    query.groupByStatus -> "By status"
    query.groupByEnvironment -> "By client"
    else -> "Together"
}

@Composable
internal fun CombinedGroupingControls(query: UnifiedTransferQuery, update: (UnifiedTransferQuery) -> Unit,
                                      byType: Boolean = false, onByType: ((Boolean) -> Unit)? = null) {
    GroupingSwitch("Group by client", query.groupByEnvironment && !byType) { enabled ->
        if (enabled) onByType?.invoke(false)
        update(query.copy(groupByEnvironment = enabled, groupByStatus = !enabled && query.groupByStatus))
    }
    GroupingSwitch("Group by transfer status", query.groupByStatus && !byType) { enabled ->
        if (enabled) onByType?.invoke(false)
        update(query.copy(groupByStatus = enabled, groupByEnvironment = !enabled && query.groupByEnvironment))
    }
    // Session-only: the type comes from local media identity, so it is not part of a saved or shared view.
    // It takes precedence while on and leaves the saved client/status grouping as it was.
    if (onByType != null) GroupingSwitch("Group by type (this session)", byType) { enabled -> onByType(enabled) }
}

/**
 * Rows by browsing type in a fixed order. Rows without a type (adult, or an unresolved row) follow last under
 * a blank heading ("") with no count, so no section ever counts adult transfers.
 */
internal fun combinedTypeGroups(
    result: UnifiedTransferQueryResult, types: Map<io.github.gamesbyian.chunks.model.UnifiedTransferKey, io.github.gamesbyian.chunks.media.MediaTypeGroup>
): List<Pair<String, List<UnifiedTransferObservation>>> {
    val locked = result.sources.filter { it.availability == EnvironmentAvailability.LOCKED }.map { it.environment }.toSet()
    val byGroup = result.transfers.filterNot { it.key.environment in locked }.groupBy { types[it.key] }
    return io.github.gamesbyian.chunks.media.MediaTypeGroup.entries.mapNotNull { g -> byGroup[g]?.let { g.label to it } } +
        listOfNotNull(byGroup[null]?.let { "" to it })
}

@Composable
private fun GroupingSwitch(title: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = change,
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = title })
    }
}

internal fun combinedStatusGroups(result: UnifiedTransferQueryResult): Map<String, List<UnifiedTransferObservation>> {
    val currentSources = result.sources.filter { it.canClaimCompleteLiveInventory }.map { it.environment }.toSet()
    val locked = result.sources.filter { it.availability == EnvironmentAvailability.LOCKED }.map { it.environment }.toSet()
    return result.transfers.filterNot { it.key.environment in locked }.groupBy { row ->
        when {
            row.key.environment !in currentSources -> "Status needs refresh"
            row.hasError -> "Needs attention"
            else -> combinedReportedRowState(row, fresh = true)
        }
    }.toSortedMap()
}

internal fun LazyListScope.combinedGroupedTransferRows(
    query: UnifiedTransferQuery, result: UnifiedTransferQueryResult, labels: Map<EnvironmentId, String>,
    hueFor: (EnvironmentId) -> EnvironmentHue?, show: @Composable (UnifiedTransferObservation) -> Unit,
    /** Non-null groups the rows by browsing type instead of the query's grouping. */
    types: Map<io.github.gamesbyian.chunks.model.UnifiedTransferKey, io.github.gamesbyian.chunks.media.MediaTypeGroup>? = null
) {
    fun entries(rows: List<UnifiedTransferObservation>) {
        items(rows, key = { "row-" + it.key.environment.value + it.key.infoHash }) { show(it) }
    }
    when {
        types != null -> combinedTypeGroups(result, types).forEach { (type, rows) ->
            if (type.isNotEmpty()) item(key = "type-header-$type") { TransferGroupHeading(type, rows.size) }
            entries(rows)
        }
        query.groupByStatus -> combinedStatusGroups(result).forEach { (status, rows) ->
            item(key = "status-header-$status") { TransferGroupHeading(status, rows.size) }
            entries(rows)
        }
        query.groupByEnvironment -> result.groups.forEach { group ->
            val environment = group.source.environment
            item(key = "header-" + environment.value) {
                TransferGroupHeading(labels[environment].orEmpty(), group.transfers.size) {
                    EnvironmentDot(hueFor(environment))
                }
            }
            entries(group.transfers)
        }
        else -> entries(result.transfers)
    }
}

@Composable
private fun TransferGroupHeading(name: String, count: Int, leading: @Composable () -> Unit = {}) {
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        leading()
        Text("$name · $count shown", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
    }
}
