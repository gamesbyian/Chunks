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
import io.github.gamesbyian.chunks.l10n.tr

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
    val kind = category.kind?.let { SmartRoutingAddSuggestion.kindLabel(it) } ?: tr("common.unknown_2", "Unknown")
    return buildString {
        appendLine(tr("file_routing_review.rule_priority",
            "Rule {index} · priority {priority} · {available}",
            index + 1, rule.priority, (available[rule.targetEnvironmentId] ?: tr("common.destination_unavailable", "Destination unavailable"))))
        appendLine(tr("file_routing_review.observed_files",
            "Observed · {kind} · {confidence}% · {fileNamesCount} files",
            kind, category.confidence, input.fileNames.size))
        rule.kind?.let { appendLine(tr("file_routing_review.requires_at_least",
            "Requires {value} · at least {minimumConfidence}%",
            SmartRoutingAddSuggestion.kindLabel(it), rule.minimumConfidence)) }
        for (condition in rule.conditions) {
            val field = SmartRoutingConditionInput.from(condition)
            val single = observation.conditions(listOf(condition))
            val verdict = when {
                single.status == RoutingRuleStatus.MATCHED -> tr("file_routing_review.matches", "Matches")
                single.missing.isNotEmpty() -> tr("file_routing_review.missing_evidence", "Missing evidence")
                else -> tr("file_routing_review.does_not_match", "Does not match")
            }
            appendLine((field?.first?.label ?: tr("file_routing_review.media_category", "Media category")) + " · " + verdict)
        }
        append(when {
            outcome.status == RoutingRuleStatus.MATCHED -> tr("file_routing_review.matches_this_rule", "Matches this rule")
            outcome.missing.isNotEmpty() -> tr("common.missing", "Missing {missing}", outcome.missing.joinToString { it.name.lowercase() })
            rule.kind != null && rule.kind == category.kind && category.confidence < rule.minimumConfidence -> tr("file_routing_review.below_required_confidence",
                "Below required confidence")
            else -> tr("file_routing_review.does_not_match_this_rule", "Does not match this rule")
        })
    }
}

@Composable
internal fun FileRoutingReview(result: SelectedFileSearch.Result, row: UnifiedTransferObservation,
                               available: Map<String, String>, current: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    var reviewing by remember(result.identity, row.key) { mutableStateOf(false) }
    OutlinedButton({ reviewing = !reviewing }, Modifier.heightIn(min = 48.dp)) {
        Text(if (reviewing) tr("file_routing_review.close_rule_comparison", "Close rule comparison") else tr("file_routing_review.test_routing_with_reported_files",
            "Test routing with reported files"))
    }
    if (!reviewing || !current()) return
    val input = remember(result.identity, row.originalName, row.displayName, row.metadataPending,
        row.localIdentityUnresolved, row.sizeBytes) { routingFiles(result, row) }
    if (input == null) {
        Text(tr("file_routing_review.use_one_transfer_with_confirmed_metadata_and",
            "Use one transfer with confirmed metadata and all 1–2,000 reported files. Clear the query and search with only minimum " +
            "bytes set to 0."))
        return
    }
    val saved by produceState<SmartRoutingPolicyStore.Read?>(null) {
        value = withContext(Dispatchers.IO) { SmartRoutingPolicyStore(context).read() }
    }
    val ready = saved as? SmartRoutingPolicyStore.Read.Ready
    if (ready == null || ready.policy.rules.isEmpty()) {
        Text(when {
            saved == null -> tr("file_routing_review.reading_routing_rules", "Reading routing rules…")
            ready == null -> tr("file_routing_review.could_not_read_routing_rules", "Could not read routing rules.")
            else -> tr("file_routing_review.no_saved_routing_rules", "No saved routing rules.")
        })
        return
    }
    val policy = ready.policy
    Text(tr("file_routing_review.saved_revision",
        "Saved revision {revision} · {displayName} · {storedIdentity}",
        ready.revision, row.displayName, row.key.storedIdentity()))
    Text(tr("file_routing_review.tests_the_reported_list_only_no_tracker",
        "Tests the reported list only. No tracker data, fallback, destination check or job changes. Padding or omitted files can " +
        "change the result."))
    if (!policy.enabled || policy.leaveInPlace) Text(tr("file_routing_review.rules_are_shown_for_testing_only_automatic",
        "Rules are shown for testing only. Automatic routing is off for this review."))
    key(result.identity, input, ready.revision, available) {
        var index by remember { mutableIntStateOf(0) }
        val winner by produceState<String?>(null) {
            value = withContext(Dispatchers.Default) {
                val match = SmartRoutingPreview.Observation(input).select(policy.ruleOrder).match
                if (match == null) tr("common.no_matching_rule", "No matching rule") else tr("file_routing_review.first_qualifying_rule",
                    "First qualifying rule · {index} · {available}",
                    match.index + 1, (available[match.value.targetEnvironmentId] ?: tr("common.destination_unavailable", "Destination unavailable")))
            }
        }
        Text(winner ?: tr("file_routing_review.comparing_rules", "Comparing rules…"))
        val shown = index
        key(shown) {
            val report by produceState<String?>(null) {
                value = withContext(Dispatchers.Default) { fileRuleReport(policy, input, shown, available) }
            }
            if (current()) Text(report ?: tr("file_routing_review.checking_rule", "Checking rule…"))
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            if (shown > 0) OutlinedButton({ index = shown - 1 }, modifier = place) { Text(tr("file_routing_review.previous_rule",
                "Previous rule")) }
            if (shown < policy.rules.lastIndex) OutlinedButton({ index = shown + 1 }, modifier = place) { Text(tr("file_routing_review.next_rule",
                "Next rule")) }
        }
    }
}
