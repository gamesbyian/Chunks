package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalCompletionTemplates.Template
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule

@Composable
internal fun CompletionTemplateEditor(original: Template?, imported: Rule?, saved: List<Template>, enabled: Boolean,
                                     cancel: () -> Unit, test: ((Rule) -> Unit)?, save: (Rule) -> Unit,
                                     active: Rule? = null, selection: LocalCompletionTemplates.Selection? = null,
                                     durable: Boolean = false, fileCount: Int? = null, renamed: Boolean = false) {
    val base = active ?: original?.rule ?: imported ?: Rule.DEFAULT
    var charging by remember { mutableStateOf(base.requireCharging) }
    var wifi by remember { mutableStateOf(base.requireWifi) }
    var unmetered by remember { mutableStateOf(base.requireUnmetered) }
    var group by remember { mutableStateOf(base.match) }
    var battery by remember { mutableStateOf(base.minimumBatteryPercent?.toString().orEmpty()) }
    var sizeText by remember { mutableStateOf(base.minimumSelectedMiB?.toString().orEmpty()) }
    var hoursText by remember { mutableStateOf(base.hours?.toString().orEmpty()) }
    val hours = CompletionHours.parse(hoursText)
    var upperText by remember { mutableStateOf(base.maximumSelectedMiB?.toString().orEmpty()) }
    val upper = upperText.minimumSelectionMiB()
    val size = sizeText.minimumSelectionMiB()
    var offer by remember { mutableStateOf(base.offerHandoff) }
    val level = battery.toIntOrNull()?.takeIf { it in 1..100 }
    val validBattery = battery.isEmpty() || level != null
    val valid = (hoursText.isEmpty() || hours != null) && validBattery && validSelectionRange(sizeText, upperText)
    val conditions = hours != null || charging || unmetered || wifi || level != null || size != null || upper != null
    val button = Modifier.heightIn(min = 48.dp)
    if (active != null) {
        if (durable) Text("Keep this download, event and selection across restarts. A paused notice stays paused. Changes apply immediately and leave saved templates unchanged.")
        else Text("Keep the same download, selected files and rule name. Applying changes replaces the active rule immediately.")
        Text("Choosing a template replaces only the settings in this preview.")
        LocalCompletionTemplatePicker(enabled = enabled, onError = base.onError, selection = selection, applyDraft = { preset ->
            charging = preset.requireCharging
            wifi = preset.requireWifi
            unmetered = preset.requireUnmetered
            group = preset.match
            hoursText = preset.hours?.toString().orEmpty()
            upperText = preset.maximumSelectedMiB?.toString().orEmpty()
            sizeText = preset.minimumSelectedMiB?.toString().orEmpty()
            battery = preset.minimumBatteryPercent?.toString().orEmpty()
            offer = fileCount == null && preset.offerHandoff
        })
    }
    else Text(if (original == null) "New download template" else "Editing this template leaves active rules unchanged.")
    FilterChip(charging, { charging = !charging }, { Text("Charging") }, modifier = button, enabled = enabled)
    FilterChip(wifi, { wifi = !wifi }, { Text("Wi-Fi") }, modifier = button, enabled = enabled)
    FilterChip(unmetered, { unmetered = !unmetered }, { Text("Unmetered connection") }, modifier = button, enabled = enabled)
    OutlinedTextField(battery, { if (it.all { digit -> digit in '0'..'9' }) battery = it },
        singleLine = true, enabled = enabled, isError = !validBattery,
        label = { Text("Minimum battery percent") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = { Text("Enter 1 to 100 or leave blank.") })
    CompletionHoursField(hoursText, enabled) { hoursText = it }
    SelectionSizeFields(sizeText, upperText, enabled, { sizeText = it }, { upperText = it })
    if (conditions) Rule.Match.entries.forEach { choice ->
        FilterChip(group == choice, { group = choice }, { Text(choice.label) }, modifier = button, enabled = enabled)
    }
    if (fileCount != null) Text("Notify once when at least $fileCount selected nonempty files verify. No delivery review.")
    else if (!base.onError) FilterChip(offer, { offer = !offer }, { Text("Offer delivery review") }, modifier = button, enabled = enabled)
    if (offer) Text("A separate confirmation is required to send to an app or webhook.")
    if (valid) {
        val rule = Rule(Rule.SUGGESTED_NAME, charging, unmetered, wifi,
            if (conditions) group else Rule.Match.ALL, level, offer, onError = base.onError, minimumSelectedMiB = size, maximumSelectedMiB = upper, hours = hours)
        Text(rule.templateDescription())
        if (test != null) OutlinedButton(onClick = { test(rule) }, enabled = enabled, modifier = button) { Text("Test these conditions") }
        if (conditions) CompletionScenario(rule, enabled)
        when {
            active != null && !renamed && active.copy(name = Rule.SUGGESTED_NAME) == rule -> Text("No changes yet.")
            active != null -> {
                CompareCompletionDraft(active, rule, selection?.bytes)
                OutlinedButton(onClick = { save(rule) }, enabled = enabled, modifier = button) {
                    Text(if (durable) "Apply across restarts" else "Apply to this active rule")
                }
            }
            original?.rule == rule -> Text("No changes yet.")
            saved.any { it.rule == rule } -> Text("These settings are already saved.")
            else -> OutlinedButton(onClick = { save(rule) }, enabled = enabled, modifier = button) {
                Text(if (original == null) "Save disabled template" else "Save template changes")
            }
        }
    }
    OutlinedButton(onClick = cancel, enabled = enabled, modifier = button) { Text("Cancel editing") }
}

internal fun String.minimumSelectionMiB() = toIntOrNull()?.takeIf { it > 0 }

internal fun validSelectionRange(low: String, high: String): Boolean {
    val minimum = if (low.isEmpty()) 1 else low.minimumSelectionMiB() ?: return false
    val maximum = if (high.isEmpty()) Int.MAX_VALUE else high.minimumSelectionMiB() ?: return false
    return minimum <= maximum
}

@Composable
internal fun SelectionSizeFields(low: String, high: String, enabled: Boolean,
                                 changeLow: (String) -> Unit, changeHigh: (String) -> Unit) {
    SelectionSizeField(low, "Minimum", enabled, changeLow)
    SelectionSizeField(high, "Maximum", enabled, changeHigh)
    if (!validSelectionRange(low, high)) Text("Use whole MiB. The maximum must be at least the minimum.")
    else if (low.isNotEmpty() && high.isNotEmpty()) Text("Both limits apply together as one condition, including both endpoints.")
}

@Composable
private fun SelectionSizeField(text: String, label: String, enabled: Boolean, change: (String) -> Unit) {
    val invalid = text.isNotEmpty() && text.minimumSelectionMiB() == null
    OutlinedTextField(text, { if (it.all { c -> c in '0'..'9' }) change(it) },
        singleLine = true, enabled = enabled, isError = invalid,
        label = { Text("$label selected size in MiB") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = { Text(if (invalid) "Enter 1 to 2147483647." else "Total of wanted files. Leave blank to omit this limit.") })
}
