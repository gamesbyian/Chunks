package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Advisory only. Never imply a live inventory proves Add capability or a writable Place. */
internal fun inventoryRoute(policy: SmartRoutingPolicyStore.Policy, row: UnifiedTransferObservation,
                            available: Map<String, String>): String {
    if (!policy.enabled) return tr("routing_inventory_preview.routing_disabled", "Routing disabled")
    if (policy.leaveInPlace) return tr("routing_inventory_preview.leave_in_place_by_policy", "Leave in place by policy")
    if (row.key.environment.value !in available) return tr("routing_inventory_preview.source_inventory_unavailable",
        "Source inventory unavailable")
    if (row.metadataPending != false || row.localIdentityUnresolved) return tr("routing_inventory_preview.metadata_unconfirmed",
        "Metadata unconfirmed")
    val title = row.originalName
    if (title.isBlank() || title.length > 2048 || title.any(Char::isISOControl)) return tr("routing_inventory_preview.original_name_unavailable",
        "Original name unavailable")
    val evidence = SmartRoutingPreview.Evidence(title, sizeBytes = row.sizeBytes?.takeIf { it >= 0 },
        displayName = row.displayName.takeIf { it != title && runCatching { TransferDisplayNames.validateAlias(it) }.getOrNull() == it })
    val observation = SmartRoutingPreview.Observation(evidence)
    val (match, missing) = observation.select(policy.ruleOrder)
    val (winner, rule) = match ?: return if (missing.isEmpty()) tr("common.no_matching_rule", "No matching rule")
        else tr("common.missing", "Missing {missing}", missing.joinToString { it.name.lowercase() })
    val reason = rule.kind?.let {
        SmartRoutingAddSuggestion.kindLabel(it) + " · ${observation.classification.confidence}%"
    } ?: tr("common.matching_conditions", "Matching conditions")
    val destination = when (val label = available[rule.targetEnvironmentId]) {
        null -> tr("common.destination_unavailable", "Destination unavailable")
        else -> if (rule.targetEnvironmentId == row.key.environment.value) tr("routing_inventory_preview.already_here", "Already here")
            else tr("routing_inventory_preview.review_job_copy_to", "Review job copy to {label}", label)
    }
    return "Rule ${winner + 1} · $reason · $destination"
}

@Composable
internal fun RoutingInventoryPreview(selected: Set<UnifiedTransferKey>, visible: List<UnifiedTransferObservation>,
                                     sources: Map<EnvironmentId, EnvironmentTransferSnapshot>,
                                     labels: Map<EnvironmentId, String>) {
    val app = LocalContext.current.applicationContext
    var open by remember { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button) { Text(if (open) tr("routing_inventory_preview.close_routing_preview", "Close routing preview") else tr("routing_inventory_preview.preview_smart_routing",
        "Preview Smart Routing")) }
    if (!open) return
    val saved by produceState<SmartRoutingPolicyStore.Read?>(null, app) {
        value = withContext(Dispatchers.IO) { SmartRoutingPolicyStore(app).read() }
    }
    val policy = (saved as? SmartRoutingPolicyStore.Read.Ready)?.policy
    if (policy == null) {
        Text(if (saved == null) tr("common.reading_rules", "Reading rules…") else tr("routing_inventory_preview.cannot_read_routing_rules",
            "Cannot read routing rules."))
        return
    }
    val rows = remember(selected, visible) {
        if (selected.isEmpty()) visible else visible.filter { it.key in selected }
    }
    if (rows.isEmpty() || (selected.isNotEmpty() && rows.size != selected.size)) {
        Text(tr("routing_inventory_preview.no_complete_visible_selection_review_the_current",
            "No complete visible selection. Review the current filters."))
        return
    }
    val available = remember(sources, labels) {
        buildMap {
            for ((id, source) in sources) {
                if (source.canClaimCompleteLiveInventory) labels[id]?.let { put(id.value, it) }
            }
        }
    }
    var offset by remember(selected) { mutableIntStateOf(0) }
    val start = offset.coerceAtMost((rows.lastIndex / 8) * 8)
    val end = minOf(start + 8, rows.size)
    Text(tr("routing_inventory_preview.filtered_transfers_of",
        "{isEmpty, select, yes {Filtered transfers} other {Selected transfers}} · {start}–{end} of {rowsCount}",
        selected.isEmpty(), start + 1, end, rows.size))
    Text(tr("routing_inventory_preview.preview_uses_reported_names_available_aliases_and",
        "Preview uses reported names, available aliases and sizes. No file lists, trackers or fallback. Open Details to verify the " +
        "client and folder. Copying a job can download data again. No jobs or files change here."))
    for (row in rows.subList(start, end)) {
        if (row.key.environment.value !in available) Text(tr("routing_inventory_preview.source_inventory_unavailable",
            "Source inventory unavailable"))
        else key(row.key) {
            val reason = remember(policy, row.key, row.displayName, row.originalName, row.sizeBytes,
                row.metadataPending, row.localIdentityUnresolved, available) { inventoryRoute(policy, row, available) }
            Text("${available[row.key.environment.value]} · ${row.displayName}\n${row.key.storedIdentity()}\n$reason")
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (start > 0) OutlinedButton({ offset = start - 8 }, place) { Text(tr("routing_inventory_preview.previous_routing_results",
            "Previous routing results")) }
        if (end < rows.size) OutlinedButton({ offset = end }, place) { Text(tr("routing_inventory_preview.next_routing_results",
            "Next routing results")) }
    }
}
