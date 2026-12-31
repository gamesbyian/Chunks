package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.seeding.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

private class RuleFallback {
    var same = 0
    var changed = 0
    var unmatched = 0
    var unknown = 0
}

/** Recheck only the winner's jobs without that rule. Never consult or create assignments. */
internal fun savedRuleCoverage(
    env: SeedingEnvironment, rules: List<SeedingRule>, snapshot: SeedingDryRunSnapshot
): List<String> {
    require(env.previewOnly)
    val wins = mutableMapOf<String, Int>()
    val fallbacks = mutableMapOf<String, RuleFallback>()
    var missingTrackers = 0
    var unknown = 0
    var unmatched = 0
    var conflicts = 0
    val default = SeedingPolicy()
    for (job in snapshot.transfers) {
        val facts = TransferFacts(env.id, job.trackerUrls, job.isPrivate)
        val result = SeedingRuleEngine.resolve(facts, rules, default)
        when (result.source) {
            SeedingResolution.Source.PENDING -> {
                unknown++
                if (job.trackerUrls == null) missingTrackers++
            }
            SeedingResolution.Source.DEFAULT -> unmatched++
            SeedingResolution.Source.RULE -> {
                val id = requireNotNull(result.ruleId)
                wins[id] = wins.getOrDefault(id, 0) + 1
                if (result.conflicts.isNotEmpty()) conflicts++
                // A lower rule may need a private flag that was irrelevant to the winner.
                val next = SeedingRuleEngine.resolve(facts, rules.filterNot { it.id == id }, default)
                val fallback = fallbacks.getOrPut(id) { RuleFallback() }
                when (next.source) {
                    SeedingResolution.Source.PENDING -> fallback.unknown++
                    SeedingResolution.Source.DEFAULT -> fallback.unmatched++
                    SeedingResolution.Source.RULE ->
                        if (next.policy == result.policy) fallback.same++ else fallback.changed++
                    SeedingResolution.Source.OVERRIDE -> error(tr("saved_rule_preview.preview_has_no_assignments",
                        "Preview has no assignments"))
                }
            }
            SeedingResolution.Source.OVERRIDE -> error(tr("saved_rule_preview.preview_has_no_assignments", "Preview has no assignments"))
        }
    }
    return buildList {
        add(tr("saved_rule_preview.checked_of_transfers_first_matches_in_saved",
            "Checked {transfersCount} of {listed} transfers · First matches in saved order",
            snapshot.transfers.size, snapshot.listed))
        rules.forEachIndexed { index, rule ->
            if (rule.appliesTo(env.id)) add("${index + 1}. ${rule.name} · ${wins[rule.id] ?: 0}")
        }
        add(tr("saved_rule_preview.no_match_unknown", "No match · {unmatched} · Unknown · {unknown}", unmatched, unknown))
        if (unknown > 0) add(tr("saved_rule_preview.missing_tracker_information_missing_private_flag",
            "Missing tracker information · {missingTrackers} · Missing private flag · {unknown}",
            missingTrackers, unknown - missingTrackers))
        add(tr("saved_rule_preview.transfers_also_matching_different_limits",
            "Transfers also matching different limits · {conflicts}",
            conflicts))
        if (fallbacks.isNotEmpty()) {
            add(tr("saved_rule_preview.if_you_removed_one_rule_at_a",
                "If you removed one rule at a time, its first matches would change as follows"))
            rules.forEachIndexed { index, rule ->
                fallbacks[rule.id]?.let {
                    add(tr("saved_rule_preview.without_rule_another_rule_with_the_same",
                        "Without rule {index} · Another rule with the same limits · {same} · Different limits · {changed} · No match " +
                        "· {unmatched} · Unknown · {unknown}",
                        index + 1, it.same, it.changed, it.unmatched, it.unknown))
                }
            }
        }
        add(tr("saved_rule_preview.preview_only_no_limits_were_applied", "Preview only. No limits were applied."))
    }
}

@Composable
internal fun SavedRulePreview(env: SeedingEnvironment, rules: List<SeedingRule>, source: SeedingDryRunSource) {
    if (!env.previewOnly || rules.none { it.appliesTo(env.id) }) return
    if (!source.checkable(env.id)) {
        Text(tr("saved_rule_preview.connect_to_to_check_saved_rules", "Connect to {envLabel} to check saved rules.", env.label))
        return
    }
    key(env, rules, source, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.visibilityRevision) {
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var report by remember { mutableStateOf("") }
        OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (busy) return@OutlinedButton
            busy = true
            report = ""
            scope.launch {
                try {
                    report = when (val read = source.read(env.id)) {
                        is SeedingDryRunRead.Unavailable -> read.message
                        is SeedingDryRunRead.Ready -> withContext(Dispatchers.Default) {
                            savedRuleCoverage(env, rules, read.snapshot).joinToString("\n")
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    report = tr("saved_rule_preview.could_not_check_current_transfers_nothing_was",
                        "Could not check current transfers. Nothing was changed.")
                } finally {
                    busy = false
                }
            }
        }) { Text(if (busy) tr("common.checking_saved_rules", "Checking saved rules…") else tr("saved_rule_preview.check_saved_rules_on",
            "Check saved rules on {envLabel}",
            env.label)) }
        if (report.isNotEmpty()) Text(report, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
