package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalCompletionWatches.ActiveReview
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import io.github.gamesbyian.chunks.l10n.tr

private fun Rule.settingsSummary(): String {
    val checks = checks(DeviceTransferConditions(null, null, null, null))
    val group = if (checks.isEmpty()) tr("common.no_extra_conditions", "No extra conditions")
        else match.label + " · " + checks.joinToString { it.label }
    return group + if (offerHandoff) tr("copy_completion_settings.offer_delivery_review", " · Offer delivery review") else tr("copy_completion_settings.notify_only", " · Notify only")
}

@Composable
internal fun CopyCompletionSettings(
    source: ActiveReview, choices: List<ActiveReview>, current: () -> Boolean,
    cancel: () -> Unit, done: () -> Unit, watches: LocalCompletionWatches = LocalCompletionNotices.watches
) {
    var selected by remember(source, choices) { mutableStateOf(setOf<Long>()) }
    var confirmation by remember(source, choices) { mutableStateOf<List<ActiveReview>?>(null) }
    var stale by remember(source, choices) { mutableStateOf(false) }
    val reviewed = confirmation
    val button = Modifier.heightIn(min = 48.dp)
    ReviewableAlertDialog(onDismissRequest = cancel, title = { Text(tr("copy_completion_settings.apply_rule_settings",
        "Apply rule settings")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(tr("copy_completion_settings.from_rule", "From rule {id} · {ruleName}", source.id, LocalCompletionWatches.Rule.shownName(source.rule.name)))
            Text(source.rule.settingsSummary())
            Text(if (source.rule.onError) tr("copy_completion_settings.apply_conditions_to_error_rules_only_each",
                "Apply conditions to error rules only. Each rule keeps its name, download and selected files.")
                else tr("copy_completion_settings.keep_each_rules_name_device_download_and",
                    "Keep each rule’s name, device download and selected files. Delivery review still needs separate approval. No " +
                    "message is sent now."))
            if (choices.isEmpty()) Text(tr("copy_completion_settings.no_other_active_rule_for_this_event",
                "No other active rule for this event has different settings."))
            if (reviewed != null) Text(tr("copy_completion_settings.replace_these_settings_immediately",
                "Replace these settings immediately"))
            for (target in reviewed ?: choices) {
                val label = tr("copy_completion_settings.rule", "Rule {id} · {ruleName}", target.id, LocalCompletionWatches.Rule.shownName(target.rule.name))
                if (reviewed == null) FilterChip(target.id in selected, {
                    selected = if (target.id in selected) selected - target.id else selected + target.id
                }, { Text(label) }, modifier = button)
                else Text(label)
                Text(tr("copy_completion_settings.files_bytes",
                    "{selectedFiles} files · {selectedBytes} bytes",
                    target.selectedFiles, target.selectedBytes))
                Text(tr("copy_completion_settings.current", "Current · {settingsSummary}", target.rule.settingsSummary()))
            }
            if (stale) Text(tr("copy_completion_settings.a_rule_changed_or_review_expired_nothing",
                "A rule changed or review expired. Nothing was applied. Open the list again."))
        }
    }, confirmButton = {
        if (reviewed == null) TextButton(enabled = selected.isNotEmpty(), modifier = button, onClick = {
            confirmation = choices.filter { it.id in selected }
        }) { Text(tr("copy_completion_settings.review_selected_rules", "Review selected rules")) }
        else TextButton(enabled = !stale, modifier = button, onClick = {
            if (!stale && confirmation === reviewed && current() && watches.copySettings(source, reviewed)) done()
            else stale = true
        }) { Text(if (reviewed.size == 1) tr("copy_completion_settings.apply_to_1_rule", "Apply to 1 rule") else tr("copy_completion_settings.apply_to_rules",
            "Apply to {reviewedCount} rules",
            reviewed.size)) }
    }, dismissButton = {
        TextButton(modifier = button, onClick = cancel) { Text(tr("common.cancel", "Cancel")) }
    })
}
