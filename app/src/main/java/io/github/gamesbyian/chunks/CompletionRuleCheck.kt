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

internal fun completionRuleCheck(rules: List<LocalCompletionWatches.ActiveReview>,
                                 sample: DeviceTransferConditions): String = rules.joinToString("\n\n") { review ->
    val checks = review.rule.checks(sample, review.selectedBytes)
    val result = when (review.rule.evaluate(checks)) {
        true -> "would pass"
        false -> "would be blocked"
        null -> "unknown, would be blocked"
    }
    val facts = review.rule.conditionReport(checks).drop(1)
    val group = if (checks.isEmpty()) "No extra conditions" else review.rule.match.label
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
        }) { Text(if (reading) "Checking device conditions…" else "Test all active rules") }
        report?.let {
            Text("At last test, assuming selected files finish verification. No notifications or deliveries sent.")
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedButton(onClick = { report = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Dismiss test results")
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
                        report = "Active rule\n" + describe(active) + "\n\nProposed changes\n" + describe(draft)
                    }
                } finally { reading = false }
            }
        }
    }) { Text(if (reading) "Checking conditions…" else "Compare with active rule") }
    report?.let {
        Text("Same device reading for both rules. No changes applied or notifications sent.")
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
