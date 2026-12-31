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

/** Advisory only. Never imply a live inventory proves Add capability or a writable Place. */
internal fun inventoryRoute(policy: SmartRoutingPolicyStore.Policy, row: UnifiedTransferObservation,
                            available: Map<String, String>): String {
    if (!policy.enabled) return "Routing disabled"
    if (policy.leaveInPlace) return "Leave in place by policy"
    if (row.key.environment.value !in available) return "Source inventory unavailable"
    if (row.metadataPending != false || row.localIdentityUnresolved) return "Metadata unconfirmed"
    val title = row.originalName
    if (title.isBlank() || title.length > 2048 || title.any(Char::isISOControl)) return "Original name unavailable"
    val evidence = SmartRoutingPreview.Evidence(title, sizeBytes = row.sizeBytes?.takeIf { it >= 0 },
        displayName = row.displayName.takeIf { it != title && runCatching { TransferDisplayNames.validateAlias(it) }.getOrNull() == it })
    val observation = SmartRoutingPreview.Observation(evidence)
    val (match, missing) = observation.select(policy.ruleOrder)
    val (winner, rule) = match ?: return if (missing.isEmpty()) "No matching rule"
        else "Missing " + missing.joinToString { it.name.lowercase() }
    val reason = rule.kind?.let {
        SmartRoutingAddSuggestion.kindLabel(it) + " · ${observation.classification.confidence}%"
    } ?: "Matching conditions"
    val destination = when (val label = available[rule.targetEnvironmentId]) {
        null -> "Destination unavailable"
        else -> if (rule.targetEnvironmentId == row.key.environment.value) "Already here"
            else "Review job copy to $label"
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
    OutlinedButton({ open = !open }, button) { Text(if (open) "Close routing preview" else "Preview Smart Routing") }
    if (!open) return
    val saved by produceState<SmartRoutingPolicyStore.Read?>(null, app) {
        value = withContext(Dispatchers.IO) { SmartRoutingPolicyStore(app).read() }
    }
    val policy = (saved as? SmartRoutingPolicyStore.Read.Ready)?.policy
    if (policy == null) {
        Text(if (saved == null) "Reading rules…" else "Cannot read routing rules.")
        return
    }
    val rows = remember(selected, visible) {
        if (selected.isEmpty()) visible else visible.filter { it.key in selected }
    }
    if (rows.isEmpty() || (selected.isNotEmpty() && rows.size != selected.size)) {
        Text("No complete visible selection. Review the current filters.")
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
    Text((if (selected.isEmpty()) "Filtered transfers" else "Selected transfers") +
        " · ${start + 1}–$end of ${rows.size}")
    Text("Preview uses reported names, available aliases and sizes. No file lists, trackers or fallback. " +
        "Open Details to verify the client and folder. Copying a job can download data again. No jobs or files change here.")
    for (row in rows.subList(start, end)) {
        if (row.key.environment.value !in available) Text("Source inventory unavailable")
        else key(row.key) {
            val reason = remember(policy, row.key, row.displayName, row.originalName, row.sizeBytes,
                row.metadataPending, row.localIdentityUnresolved, available) { inventoryRoute(policy, row, available) }
            Text("${available[row.key.environment.value]} · ${row.displayName}\n${row.key.storedIdentity()}\n$reason")
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (start > 0) OutlinedButton({ offset = start - 8 }, place) { Text("Previous routing results") }
        if (end < rows.size) OutlinedButton({ offset = end }, place) { Text("Next routing results") }
    }
}
