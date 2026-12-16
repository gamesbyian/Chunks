package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalCompletionWatches.ActiveReview
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule

private fun Rule.settingsSummary(): String {
    val checks = checks(DeviceTransferConditions(null, null, null, null))
    val group = if (checks.isEmpty()) "No extra conditions"
        else match.label + " · " + checks.joinToString { it.label }
    return group + if (offerHandoff) " · Offer delivery review" else " · Notify only"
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
    AlertDialog(onDismissRequest = cancel, title = { Text("Apply rule settings") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("From rule ${source.id} · ${source.rule.name}")
            Text(source.rule.settingsSummary())
            Text(if (source.rule.onError) "Apply conditions to error rules only. Each rule keeps its name, download and selected files."
                else "Keep each rule’s name, device download and selected files. Delivery review still needs separate approval. No message is sent now.")
            if (choices.isEmpty()) Text("No other active rule for this event has different settings.")
            if (reviewed != null) Text("Replace these settings immediately")
            for (target in reviewed ?: choices) {
                val label = "Rule ${target.id} · ${target.rule.name}"
                if (reviewed == null) FilterChip(target.id in selected, {
                    selected = if (target.id in selected) selected - target.id else selected + target.id
                }, { Text(label) }, modifier = button)
                else Text(label)
                Text("${target.selectedFiles} files · ${target.selectedBytes} bytes")
                Text("Current · " + target.rule.settingsSummary())
            }
            if (stale) Text("A rule changed or review expired. Nothing was applied. Open the list again.")
        }
    }, confirmButton = {
        if (reviewed == null) TextButton(enabled = selected.isNotEmpty(), modifier = button, onClick = {
            confirmation = choices.filter { it.id in selected }
        }) { Text("Review selected rules") }
        else TextButton(enabled = !stale, modifier = button, onClick = {
            if (!stale && confirmation === reviewed && current() && watches.copySettings(source, reviewed)) done()
            else stale = true
        }) { Text(if (reviewed.size == 1) "Apply to 1 rule" else "Apply to ${reviewed.size} rules") }
    }, dismissButton = {
        TextButton(modifier = button, onClick = cancel) { Text("Cancel") }
    })
}
