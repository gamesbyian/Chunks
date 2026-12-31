package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.ClockMinute
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun CompletionScenario(rule: Rule, enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { open = !open }, enabled = enabled, modifier = button) {
        Text(if (open) tr("completion_scenario.close_simulation", "Close simulation") else tr("completion_scenario.try_different_device_conditions", "Try different device conditions"))
    }
    if (!open) return
    Text(tr("completion_scenario.simulate_the_moment_chunks_observes_the_event",
        "Simulate the moment Chunks observes the event. These values are temporary. No action will run."))
    var sample by remember { mutableStateOf(DeviceTransferConditions(null, null, null, null)) }
    var battery by remember { mutableStateOf("") }
    if (rule.requireCharging) ScenarioValue(tr("common.charging", "Charging"), sample.charging, enabled) {
        sample = sample.copy(charging = it)
    }
    if (rule.requireWifi) ScenarioValue("Wi-Fi", sample.wifi, enabled) {
        sample = sample.copy(wifi = it)
    }
    if (rule.requireUnmetered) ScenarioValue(tr("common.unmetered", "Unmetered"), sample.unmetered, enabled) {
        sample = sample.copy(unmetered = it)
    }
    val percent = battery.toIntOrNull()?.takeIf { it in 0..100 }
    if (rule.minimumBatteryPercent != null) {
        val invalid = battery.isNotEmpty() && percent == null
        OutlinedTextField(battery, { if (it.all { digit -> digit in '0'..'9' }) battery = it },
            label = { Text(tr("completion_scenario.simulated_battery_percent", "Simulated battery percent")) }, isError = invalid,
            supportingText = { Text(tr("completion_scenario.enter_0_to_100_or_leave_blank", "Enter 0 to 100 or leave blank for unknown.")) },
            enabled = enabled, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        if (invalid) return
    }
    var size by remember { mutableStateOf("") }
    val bytes = size.toLongOrNull()?.takeIf { it >= 0 }
    if (rule.minimumSelectedMiB != null || rule.maximumSelectedMiB != null) {
        val invalid = size.isNotEmpty() && bytes == null
        OutlinedTextField(size, { if (it.all { c -> c in '0'..'9' }) size = it },
            label = { Text(tr("completion_scenario.simulated_selected_bytes", "Simulated selected bytes")) }, isError = invalid,
            supportingText = { Text(tr("completion_scenario.one_mib_is_1048576_bytes_leave_blank",
                "One MiB is 1048576 bytes. Leave blank for unknown.")) },
            enabled = enabled, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        if (invalid) return
    }
    var clock by remember { mutableStateOf("") }
    val time = ClockMinute.localTime(clock)
    if (rule.hours != null) {
        val invalid = clock.isNotEmpty() && time == null
        OutlinedTextField(clock, { clock = it.take(6) }, enabled = enabled, singleLine = true, isError = invalid,
            label = { Text(tr("completion_scenario.simulated_utc_time", "Simulated UTC time")) }, supportingText = { Text(tr("completion_scenario.use_hh_mm_or_leave_blank_for",
                "Use HH:mm or leave blank for unknown.")) })
        if (invalid) return
    }
    val result = rule.evaluate(rule.checks(sample.copy(batteryPercent = percent, utcTime = time), bytes))
    Text(when (result) {
        true -> tr("completion_scenario.simulation_conditions_would_allow_the_rule", "Simulation · Conditions would allow the rule.")
        false -> tr("completion_scenario.simulation_conditions_would_block_the_rule", "Simulation · Conditions would block the rule.")
        null -> tr("completion_scenario.simulation_conditions_are_unknown_the_rule_would",
            "Simulation · Conditions are unknown. The rule would stay blocked.")
    }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun ScenarioValue(label: String, value: Boolean?, enabled: Boolean, choose: (Boolean?) -> Unit) {
    FlowRow {
        for ((choice, name) in listOf(true to "yes", false to "no", null to "unknown")) {
            FilterChip(selected = choice == value, onClick = { choose(choice) }, enabled = enabled,
                label = { Text("$label · $name") }, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
}
