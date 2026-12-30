package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.*
import io.github.gamesbyian.chunks.routing.RoutingRuleStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** No network authority. Never promote a filtered subset into evidence about every file. */
internal fun routingFiles(result: SelectedFileSearch.Result, row: UnifiedTransferObservation): SmartRoutingPreview.Evidence? {
    val scope = result.sources.singleOrNull() ?: return null
    if (scope.key != row.key || scope.coverage != SelectedFileSearch.Coverage.OBSERVED ||
        scope.examined !in 1..2000 || scope.examined != result.matches.size ||
        row.metadataPending != false || row.localIdentityUnresolved ||
        row.originalName.isBlank() || row.originalName.length > 2048 || row.originalName.any(Char::isISOControl)) return null
    if (result.matches.any { it.key != row.key } ||
        result.matches.distinctBy { it.index }.size != scope.examined) return null
    val alias = row.displayName.takeIf { it != row.originalName &&
        runCatching { TransferDisplayNames.validateAlias(it) }.getOrNull() == it }
    return SmartRoutingPreview.Evidence(row.originalName, result.matches.map { it.path },
        sizeBytes = row.sizeBytes?.takeIf { it >= 0 }, displayName = alias)
}

internal fun fileRuleReport(policy: SmartRoutingPolicyStore.Policy, input: SmartRoutingPreview.Evidence,
                            index: Int, available: Map<String, String>): String {
    val rules = policy.rules
    val rule = rules[index]
    val observation = SmartRoutingPreview.Observation(input)
    val outcome = observation.assess(rule)
    val category = observation.classification
    val kind = category.kind?.let { SmartRoutingAddSuggestion.kindLabel(it) } ?: "Unknown"
    return buildString {
        appendLine("Rule ${index + 1} · priority ${rule.priority} · " +
            (available[rule.targetEnvironmentId] ?: "Destination unavailable"))
        appendLine("Observed · $kind · ${category.confidence}% · ${input.fileNames.size} files")
        rule.kind?.let { appendLine("Requires ${SmartRoutingAddSuggestion.kindLabel(it)} · at least ${rule.minimumConfidence}%") }
        for (condition in rule.conditions) {
            val field = SmartRoutingConditionInput.from(condition)
            val single = observation.conditions(listOf(condition))
            val verdict = when {
                single.status == RoutingRuleStatus.MATCHED -> "Matches"
                single.missing.isNotEmpty() -> "Missing evidence"
                else -> "Does not match"
            }
            appendLine((field?.first?.label ?: "Media category") + " · " + verdict)
        }
        append(when {
            outcome.status == RoutingRuleStatus.MATCHED -> "Matches this rule"
            outcome.missing.isNotEmpty() -> "Missing " + outcome.missing.joinToString { it.name.lowercase() }
            rule.kind != null && rule.kind == category.kind && category.confidence < rule.minimumConfidence -> "Below required confidence"
            else -> "Does not match this rule"
        })
    }
}

@Composable
internal fun FileRoutingReview(result: SelectedFileSearch.Result, row: UnifiedTransferObservation,
                               available: Map<String, String>, current: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    var reviewing by remember(result.identity, row.key) { mutableStateOf(false) }
    OutlinedButton({ reviewing = !reviewing }, Modifier.heightIn(min = 48.dp)) {
        Text(if (reviewing) "Close rule comparison" else "Test routing with reported files")
    }
    if (!reviewing || !current()) return
    val input = remember(result.identity, row.originalName, row.displayName, row.metadataPending,
        row.localIdentityUnresolved, row.sizeBytes) { routingFiles(result, row) }
    if (input == null) {
        Text("Use one transfer with confirmed metadata and all 1–2,000 reported files. Clear the query and search with only minimum bytes set to 0.")
        return
    }
    val saved by produceState<SmartRoutingPolicyStore.Read?>(null) {
        value = withContext(Dispatchers.IO) { SmartRoutingPolicyStore(context).read() }
    }
    val ready = saved as? SmartRoutingPolicyStore.Read.Ready
    if (ready == null || ready.policy.rules.isEmpty()) {
        Text(when {
            saved == null -> "Reading routing rules…"
            ready == null -> "Could not read routing rules."
            else -> "No saved routing rules."
        })
        return
    }
    val policy = ready.policy
    Text("Saved revision ${ready.revision} · ${row.displayName} · ${row.key.storedIdentity()}")
    Text("Tests the reported list only. No tracker data, fallback, destination check or job changes. Padding or omitted files can change the result.")
    if (!policy.enabled || policy.leaveInPlace) Text("Rules are shown for testing only. Automatic routing is off for this review.")
    key(result.identity, input, ready.revision, available) {
        var index by remember { mutableIntStateOf(0) }
        val winner by produceState<String?>(null) {
            value = withContext(Dispatchers.Default) {
                val decision = SmartRoutingPreview.decide(input, policy.rules, emptyList())
                val i = policy.rules.indexOfFirst { it.id == decision.ruleId }
                if (i < 0) "No matching rule" else "First qualifying rule · ${i + 1} · " +
                    (available[policy.rules[i].targetEnvironmentId] ?: "Destination unavailable")
            }
        }
        Text(winner ?: "Comparing rules…")
        val shown = index
        key(shown) {
            val report by produceState<String?>(null) {
                value = withContext(Dispatchers.Default) { fileRuleReport(policy, input, shown, available) }
            }
            if (current()) Text(report ?: "Checking rule…")
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            if (shown > 0) OutlinedButton({ index = shown - 1 }, modifier = place) { Text("Previous rule") }
            if (shown < policy.rules.lastIndex) OutlinedButton({ index = shown + 1 }, modifier = place) { Text("Next rule") }
        }
    }
}
