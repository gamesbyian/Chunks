package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalTransferConditionOptions(modifier: Modifier = Modifier, visible: Boolean = true) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var saved by remember(context) { mutableStateOf<LocalTransferConditions?>(null) }
    val savedConditions = saved
    var attemptedRead by remember(context) { mutableStateOf(false) }
    var proposed by remember(context) { mutableStateOf<LocalTransferConditions?>(null) }
    val observedPolicy = savedConditions?.takeIf { it.enabled }
    val observe = observedPolicy != null || proposed?.activityWindow != null
    var observed by remember(context, observedPolicy, observe) {
        mutableStateOf<Pair<DeviceTransferConditions?, Instant>?>(null)
    }
    var message by remember(context) { mutableStateOf<String?>(null) }
    var saving by remember(context) { mutableStateOf(false) }
    LaunchedEffect(context, lifecycle, visible) {
        if (!visible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            saved = withContext(Dispatchers.IO) {
                try {
                    LocalTransferConditionStore(context).read()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    null
                }
            }
            attemptedRead = true
        }
    }
    LaunchedEffect(context, lifecycle, visible, observedPolicy, observe) {
        if (!visible || !observe) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val conditions = observedPolicy?.let { withContext(Dispatchers.IO) { it.observeDevice(context) } }
                observed = conditions to Instant.now()
                delay(3_000)
            }
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("common.transfer_conditions", "Transfer conditions"), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        SettingScopeNote(LOCAL_ENVIRONMENT_LABEL)
        Text(tr("local_transfer_condition_options.chunks_checks_these_requirements_before_starting_or",
            "Chunks checks these requirements before Starting or fetching new magnet metadata. While monitoring transfers, an unmet " +
            "requirement can also pause activity. Use Start when requirements are met."), style = MaterialTheme.typography.bodySmall)

        if (savedConditions == null) {
            Text(if (attemptedRead) tr("local_transfer_condition_options.transfer_conditions_are_unavailable",
                "Transfer conditions are unavailable.") else tr("local_transfer_condition_options.reading_transfer_conditions",
                "Reading transfer conditions…"))
        } else {
            var wifi by remember(savedConditions) { mutableStateOf(savedConditions.requireWifi) }
            var unmetered by remember(savedConditions) { mutableStateOf(savedConditions.requireUnmetered) }
            var charging by remember(savedConditions) { mutableStateOf(savedConditions.requireCharging) }
            var battery by remember(savedConditions) { mutableStateOf(savedConditions.minimumBatteryPercent?.toString().orEmpty()) }
            val configuredWindow = savedConditions.activityWindow
            var windowOn by remember(configuredWindow) { mutableStateOf(configuredWindow != null) }
            var days by remember(configuredWindow) { mutableStateOf(configuredWindow?.days ?: DayOfWeek.entries.toSet()) }
            var zone by remember(configuredWindow) { mutableStateOf(configuredWindow?.zone?.id ?: ZoneId.systemDefault().id) }
            var start by remember(configuredWindow) { mutableStateOf(configuredWindow?.start?.toString() ?: "18:00") }
            var end by remember(configuredWindow) { mutableStateOf(configuredWindow?.end?.toString() ?: "23:00") }
            val window = remember(windowOn, zone, days, start, end) {
                if (windowOn) runCatching {
                    LocalActivityWindow(ZoneId.of(zone.trim()), days, LocalTime.parse(start), LocalTime.parse(end))
                }.getOrNull() else null
            }
            val minimum = battery.toIntOrNull()?.takeIf { it in 1..100 }
            val batteryValid = battery.isBlank() || minimum != null
            val draftValid = batteryValid && (!windowOn || window != null)
            val draft = LocalTransferConditions(wifi, unmetered, charging, minimum, window)
            val editable = proposed == null && !saving
            val at = observed?.second
            val status = if (!savedConditions.enabled) tr("local_transfer_condition_options.automatic_pause_is_off",
                "Automatic pause is off.") else observed?.let { (conditions, instant) ->
                conditions?.let {
                    val unmet = savedConditions.unmet(it, instant)
                    if (unmet.isEmpty()) tr("local_transfer_condition_options.current_conditions_are_met", "Current conditions are met.") else tr("local_transfer_condition_options.waiting_for",
                        "Waiting for {unmet}.",
                        unmet.joinToString(", "))
                }
            }
            val confirmed = transferConditionValues(savedConditions)
            val copied = confirmed.ifEmpty { listOfNotNull(status) }
            if (copied.isNotEmpty()) {
                val revision = TransferPrivacyPolicyStore.revision
                val clipboard = rememberInformationClipboard(Triple(savedConditions, revision, copied), sensitive = true) {
                    !saving && proposed == null && saved == savedConditions && TransferPrivacyPolicyStore.revision == revision &&
                        runCatching { LocalTransferConditionStore(context).read() == savedConditions }.getOrDefault(false)
                }
                SelectableInformation(clipboard) {
                    Column {
                        status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        confirmed.forEach { Text(it) }
                    }
                }
                OutlinedButton(onClick = { clipboard.copy(copied.joinToString("\n")) }, enabled = !saving && proposed == null,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_transfer_condition_options.copy_saved_transfer_conditions",
                        "Copy saved transfer conditions")) }
            }
            if (configuredWindow != null && at != null) {
                val line = tr("local_transfer_condition_options.saved_schedule",
                    "Saved schedule {activityWindowBoundaryText}",
                    activityWindowBoundaryText(configuredWindow, at))
                val clipboard = rememberInformationClipboard(line, sensitive = true) {
                    saved == savedConditions && !saving && proposed == null &&
                        runCatching { LocalTransferConditionStore(context).read() == savedConditions }.getOrDefault(false) &&
                        "Saved schedule ${activityWindowBoundaryText(configuredWindow, Instant.now())}" == line
                }
                SelectableInformation(clipboard) { Text(line, style = MaterialTheme.typography.bodySmall) }
                OutlinedButton(onClick = { clipboard.copy(line) }, enabled = !saving && proposed == null,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_transfer_condition_options.copy_next_activity_change",
                        "Copy next activity change")) }
            }
            ConditionChoice(tr("common.require_wi_fi", "Require Wi-Fi"), wifi, editable) { wifi = it }
            ConditionChoice(tr("common.require_an_unmetered_connection", "Require an unmetered connection"), unmetered, editable) { unmetered = it }
            ConditionChoice(tr("common.require_charging", "Require charging"), charging, editable) { charging = it }
            OutlinedTextField(value = battery, onValueChange = { battery = it.take(3) },
                label = { Text(tr("common.minimum_battery_percent", "Minimum battery percent")) }, supportingText = { Text(tr("common.leave_blank_for_any_battery_level",
                    "Leave blank for any battery level.")) },
                isError = !batteryValid, enabled = editable, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            ConditionChoice(tr("local_transfer_condition_options.limit_activity_to_a_weekly_window", "Limit activity to a weekly window"), windowOn, editable) { windowOn = it }
            if (windowOn) {
                CalendarField(tr("local_transfer_condition_options.activity_time_zone", "Activity time zone"), zone, editable) { zone = it }
                CalendarWeekdays(days, editable) { days = it }
                CalendarField(tr("local_transfer_condition_options.activity_starts_hh_mm", "Activity starts (HH:mm)"), start, editable) { start = it }
                CalendarField(tr("local_transfer_condition_options.activity_ends_hh_mm", "Activity ends (HH:mm)"), end, editable) { end = it }
                Text(tr("local_transfer_condition_options.an_overnight_window_belongs_to_the_day",
                    "An overnight window belongs to the day it starts. Use Start when requirements are met."),
                    style = MaterialTheme.typography.bodySmall)
                if (window == null) Text(tr("local_transfer_condition_options.enter_a_time_zone_distinct_start_and",
                    "Enter a time zone, distinct start and end times, and at least one day."),
                    style = MaterialTheme.typography.bodySmall)
            }
            val review = proposed
            if (review == null) {
                OutlinedButton(onClick = { proposed = draft; message = null },
                    enabled = draftValid && draft != savedConditions && !saving,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_transfer_condition_options.review_transfer_conditions",
                        "Review transfer conditions")) }
            } else {
                Text(if (review.enabled)
                    tr("local_transfer_condition_options.apply_these_requirements_to_current_and_future",
                        "Apply these requirements to current and future activity on this device? Chunks checks them while monitoring " +
                        "transfers and pauses eligible jobs when a requirement is unmet.")
                    else tr("local_transfer_condition_options.turn_off_automatic_pause_for_these_conditions",
                        "Turn off automatic pause for these conditions?"),
                    style = MaterialTheme.typography.bodyMedium)
                transferConditionValues(review).forEach { value ->
                    Text(value, style = MaterialTheme.typography.bodySmall)
                }
                if (review.activityWindow != null && at != null) {
                    Text(tr("local_transfer_condition_options.if_applied_the_schedule",
                        "If applied, the schedule {activityWindowBoundaryText}",
                        activityWindowBoundaryText(review.activityWindow, at)),
                        style = MaterialTheme.typography.bodySmall)
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = {
                        if (saving) return@OutlinedButton
                        saving = true
                        scope.launch {
                            try {
                                val updated = withContext(Dispatchers.IO) {
                                    try {
                                        val store = LocalTransferConditionStore(context)
                                        store.save(savedConditions, review) to store.read()
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        null
                                    }
                                }
                                saved = updated?.second
                                message = if (updated?.first == true) tr("local_transfer_condition_options.transfer_conditions_saved",
                                    "Transfer conditions saved.")
                                    else tr("local_transfer_condition_options.the_change_could_not_be_confirmed_check",
                                        "The change could not be confirmed. Check the saved conditions.")
                                proposed = null
                            } finally {
                                saving = false
                            }
                        }
                    }, enabled = !saving, modifier = place) { Text(tr("local_transfer_condition_options.apply_transfer_conditions",
                        "Apply transfer conditions")) }
                    OutlinedButton(onClick = { proposed = null }, enabled = !saving,
                        modifier = place) { Text(tr("common.cancel", "Cancel")) }
                }
            }
        }
        message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

private fun transferConditionValues(conditions: LocalTransferConditions): List<String> = buildList {
    if (conditions.requireWifi) add(tr("local_transfer_condition_options.wi_fi_required", "Wi-Fi required"))
    if (conditions.requireUnmetered) add(tr("local_transfer_condition_options.unmetered_connection_required",
        "Unmetered connection required"))
    if (conditions.requireCharging) add(tr("local_transfer_condition_options.charging_required", "Charging required"))
    conditions.minimumBatteryPercent?.let { add(tr("local_transfer_condition_options.minimum_battery", "Minimum battery · {value}%", it)) }
    conditions.activityWindow?.let { window ->
        val days = window.days.sortedBy { it.value }.joinToString(", ") {
            it.getDisplayName(TextStyle.FULL, Locale.getDefault())
        }
        add(tr("local_transfer_condition_options.activity_window",
            "Activity window · {start}–{end} ({id})",
            window.start, window.end, window.zone.id))
        add(days)
    }
}

private fun activityWindowBoundaryText(window: LocalActivityWindow, now: Instant): String {
    val boundary = window.nextBoundary(now) ?: return tr("local_transfer_condition_options.has_no_change_in_the_next_two",
        "has no change in the next two weeks.")
    val at = boundary.at.atZone(window.zone).format(DateTimeFormatter.ofPattern("EEE, MMM d, uuuu HH:mm XXX"))
    return tr("local_transfer_condition_options.opens",
        "{opens, select, yes {opens} other {closes}} {at} ({id}).",
        boundary.opens, at, window.zone.id)
}

@Composable
private fun ConditionChoice(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        ChunksSwitch(identity = label, checked = checked, enabled = enabled, onCheckedChange = null)
    }
}
