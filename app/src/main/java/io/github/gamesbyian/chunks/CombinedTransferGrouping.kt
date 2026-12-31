package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.l10n.tr

internal fun combinedGroupingLabel(query: UnifiedTransferQuery, byType: Boolean = false) = when {
    byType -> tr("common.by_type", "By type")
    query.groupByStatus -> tr("common.by_status", "By status")
    query.groupByEnvironment -> tr("common.by_client", "By client")
    else -> tr("common.together", "Together")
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

internal fun combinedStatusGroups(result: UnifiedTransferQueryResult): Map<String, List<UnifiedTransferObservation>> {
    val currentSources = result.sources.filter { it.canClaimCompleteLiveInventory }.map { it.environment }.toSet()
    val locked = result.sources.filter { it.availability == EnvironmentAvailability.LOCKED }.map { it.environment }.toSet()
    return result.transfers.filterNot { it.key.environment in locked }.groupBy { row ->
        when {
            row.key.environment !in currentSources -> tr("combined_transfer_grouping.status_needs_refresh", "Status needs refresh")
            row.hasError -> tr("common.needs_attention", "Needs attention")
            else -> combinedReportedRowState(row, fresh = true)
        }
    }.toSortedMap()
}

/** The keys of [combinedGroupedTransferRows], in the order it lists them. */
internal fun combinedRowKeys(query: UnifiedTransferQuery, result: UnifiedTransferQueryResult,
    types: Map<io.github.gamesbyian.chunks.model.UnifiedTransferKey, io.github.gamesbyian.chunks.media.MediaTypeGroup>? = null
): List<String> {
    fun keys(rows: List<UnifiedTransferObservation>) = rows.map { combinedRowKey(it.key) }
    return when {
        types != null -> combinedTypeGroups(result, types).flatMap { (type, rows) ->
            listOf("type-header-$type").filter { type.isNotEmpty() } + keys(rows) }
        query.groupByStatus -> combinedStatusGroups(result).flatMap { (status, rows) -> listOf("status-header-$status") + keys(rows) }
        query.groupByEnvironment -> result.groups.flatMap { listOf("header-" + it.source.environment.value) + keys(it.transfers) }
        else -> keys(result.transfers)
    }
}

internal fun LazyListScope.combinedGroupedTransferRows(
    query: UnifiedTransferQuery, result: UnifiedTransferQueryResult, labels: Map<EnvironmentId, String>,
    hueFor: (EnvironmentId) -> EnvironmentHue?, show: @Composable (UnifiedTransferObservation) -> Unit,
    /** Non-null groups the rows by browsing type instead of the query's grouping. */
    types: Map<io.github.gamesbyian.chunks.model.UnifiedTransferKey, io.github.gamesbyian.chunks.media.MediaTypeGroup>? = null
) {
    fun entries(rows: List<UnifiedTransferObservation>) {
        items(rows, key = { combinedRowKey(it.key) }) { show(it) }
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
        Text(tr("combined_transfer_grouping.shown", "{name} · {count} shown", name, count), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
    }
}
