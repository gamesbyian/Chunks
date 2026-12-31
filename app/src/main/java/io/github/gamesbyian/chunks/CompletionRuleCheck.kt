package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal fun completionRuleCheck(rules: List<LocalCompletionWatches.ActiveReview>,
                                 sample: DeviceTransferConditions): String = rules.joinToString("\n\n") { review ->
    val checks = review.rule.checks(sample, review.selectedBytes)
    val result = when (review.rule.evaluate(checks)) {
        true -> tr("completion_rule_check.would_pass", "would pass")
        false -> tr("completion_rule_check.would_be_blocked", "would be blocked")
        null -> tr("completion_rule_check.unknown_would_be_blocked", "unknown, would be blocked")
    }
    val facts = review.rule.conditionReport(checks).drop(1)
    val group = if (checks.isEmpty()) tr("common.no_extra_conditions", "No extra conditions") else review.rule.match.label
    (listOf("Rule ${review.id} · $result", group) + facts).joinToString("\n")
}

@Composable
internal fun CompletionRuleCheck(active: List<LocalCompletionWatches.Entry>) {
    if (active.isEmpty()) return
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val watches = LocalCompletionNotices.watches
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    key(active, policy, TransferPrivacyRuntime.visibilityRevision) {
        val scope = rememberCoroutineScope()
        var report by remember { mutableStateOf<String?>(null) }
        var reading by remember { mutableStateOf(false) }
        fun current() = lifecycle.currentState == Lifecycle.State.RESUMED &&
            TransferPrivacyRuntime.lifecycleRevision == foreground && TransferPrivacyPolicyStore.revision == policy &&
            LocalCompletionNotices.activityVisible(context) &&
            watches.centre.value.filter { it.outcome == LocalCompletionWatches.Outcome.WATCHING } == active
        OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (reading || !current()) return@OutlinedButton
            val rules = active.map { watches.reviewRule(it.id) ?: return@OutlinedButton }
            reading = true
            report = null
            scope.launch {
                try {
                    val snapshot = withContext(Dispatchers.IO) { DeviceTransferConditions.read(context) }
                    if (current()) report = completionRuleCheck(rules, snapshot)
                } finally { reading = false }
            }
        }) { Text(if (reading) tr("completion_rule_check.checking_device_conditions", "Checking device conditions…") else tr("completion_rule_check.test_all_active_rules", "Test all active rules")) }
        report?.let {
            Text(tr("completion_rule_check.at_last_test_assuming_selected_files_finish",
                "At last test, assuming selected files finish verification. No notifications or deliveries sent."))
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedButton(onClick = { report = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("completion_rule_check.dismiss_test_results", "Dismiss test results"))
            }
        }
    }
}

@Composable
internal fun CompareCompletionDraft(active: LocalCompletionWatches.Rule, draft: LocalCompletionWatches.Rule, selectedBytes: Long?) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var report by remember(active, draft, selectedBytes, policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf<String?>(null) }
    fun current() = lifecycle.currentState == Lifecycle.State.RESUMED &&
        policy == TransferPrivacyPolicyStore.revision && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        LocalCompletionNotices.activityVisible(context)
    OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (!reading && current()) {
            reading = true
            report = null
            scope.launch {
                try {
                    val sample = withContext(Dispatchers.IO) { DeviceTransferConditions.read(context) }
                    if (current()) {
                        fun describe(rule: LocalCompletionWatches.Rule) =
                            rule.conditionReport(rule.checks(sample, selectedBytes)).joinToString("\n")
                        report = tr("completion_rule_check.active_rule_proposed_changes",
                            "Active rule\n{active}\n\nProposed changes\n{draft}",
                            describe(active), describe(draft))
                    }
                } finally { reading = false }
            }
        }
    }) { Text(if (reading) tr("completion_rule_check.checking_conditions", "Checking conditions…") else tr("completion_rule_check.compare_with_active_rule", "Compare with active rule")) }
    report?.let {
        Text(tr("completion_rule_check.same_device_reading_for_both_rules_no",
            "Same device reading for both rules. No changes applied or notifications sent."))
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
