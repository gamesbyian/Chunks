package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalSpeedPolicySettings() {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var calendarOpen by remember { mutableStateOf(false) }
    var networkOpen by remember { mutableStateOf(false) }
    val observing = calendarOpen || networkOpen
    var status by remember(observing) { mutableStateOf<LocalSpeedStatus?>(null) }
    val showNetwork by rememberUpdatedState(networkOpen)

    fun read(): LocalSpeedStatus = LocalEngineHolder.readSpeedStatus(context, showNetwork)

    LaunchedEffect(context, lifecycle, observing, networkOpen) {
        if (!observing) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                status = withContext(Dispatchers.IO) { read() }
                delay(2000)
            }
        }
    }
    SpeedPolicyToggle(tr("local_speed_calendar_settings.speed_calendar", "Speed calendar…"), tr("local_speed_calendar_settings.hide_speed_calendar", "Hide speed calendar"), calendarOpen) { calendarOpen = !calendarOpen }
    if (calendarOpen) LocalSpeedCalendarEditor(status, ::read) { status = it }
    SpeedPolicyToggle(tr("local_speed_calendar_settings.limits_by_network", "Limits by network…"), tr("local_speed_calendar_settings.hide_limits_by_network", "Hide limits by network"), networkOpen) { networkOpen = !networkOpen }
    if (networkOpen) LocalNetworkSpeedEditor(status, ::read) { status = it }
}

@Composable
private fun SpeedPolicyToggle(open: String, hide: String, expanded: Boolean, toggle: () -> Unit) {
    OutlinedButton(onClick = toggle, modifier = Modifier.heightIn(min = 48.dp).semantics {
        stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
    }) { Text(if (expanded) hide else open) }
}

@Composable
private fun LocalSpeedCalendarEditor(status: LocalSpeedStatus?, read: () -> LocalSpeedStatus,
                                     observed: (LocalSpeedStatus) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    if (status == null) {
        Text(tr("local_speed_calendar_settings.reading_speed_calendar", "Reading speed calendar…"))
        return
    }
    fun save(proposed: LocalSpeedCalendarState) {
        if (saving) return
        saving = true
        feedback = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val confirmed = LocalEngineHolder.saveSpeedCalendar(context, status.calendar, proposed)
                    confirmed to read()
                }
                observed(result.second)
                feedback = if (result.first) tr("local_speed_calendar_settings.speed_calendar_saved", "Speed calendar saved.") else
                    tr("local_speed_calendar_settings.the_speed_calendar_could_not_be_confirmed",
                        "The speed calendar could not be confirmed. Review the current settings before trying again.")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                feedback = tr("local_speed_calendar_settings.the_speed_calendar_outcome_is_uncertain_review",
                    "The speed calendar outcome is uncertain. Review the current settings before trying again.")
            } finally { saving = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("local_speed_calendar_settings.applies_to_downloads_and_uploads_on_this",
            "Applies to downloads and uploads on this device. Chunks checks the calendar while the Local transfer service runs."),
            style = MaterialTheme.typography.bodySmall)
        val state = status.calendar
        if (state == null) {
            Text(tr("local_speed_calendar_settings.the_stored_speed_calendar_is_unreadable", "The stored speed calendar is unreadable."))
            OutlinedButton(onClick = { save(LocalSpeedCalendarState()) }, enabled = !saving,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_speed_calendar_settings.clear_unreadable_calendar_and_use_normal_limits",
                    "Clear unreadable calendar and use normal limits")) }
        } else {
            LocalSpeedWindowControls(status, state, saving, ::save)
            if (state.calendar != null) ReviewedLocalSpeedCalendar(state, saving)
            LocalSpeedCalendarFields(state.calendar, saving) { save(LocalSpeedCalendarState(it)) }
        }
        feedback?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun ReviewedLocalSpeedCalendar(state: LocalSpeedCalendarState, saving: Boolean) {
    val context = LocalContext.current.applicationContext
    var open by remember(state) { mutableStateOf(false) }
    val observedText = remember(state) { localSpeedCalendarText(state) }
    OutlinedButton(onClick = { open = true }, enabled = !saving,
        modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("local_speed_calendar_settings.review_saved_speed_calendar", "Review saved speed calendar"))
    }
    if (open) {
        val clipboard = rememberInformationClipboard(state, sensitive = true) {
            open && !saving && LocalSpeedCalendarStore.shared(context).read() == state
        }
        ReviewableAlertDialog(
            onDismissRequest = { open = false },
            title = { Text(tr("local_speed_calendar_settings.saved_speed_calendar", "Saved speed calendar")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectableInformation(clipboard) { Text(observedText) }
                }
            },
            confirmButton = { TextButton(onClick = { clipboard.copy(observedText) }) { Text(tr("local_speed_calendar_settings.copy_calendar",
                "Copy calendar")) } },
            dismissButton = { TextButton(onClick = { open = false }) { Text(tr("common.done", "Done")) } }
        )
    }
}

private fun localSpeedCalendarText(state: LocalSpeedCalendarState): String {
    val calendar = checkNotNull(state.calendar)
    fun rate(bytesPerSecond: Int) = if (bytesPerSecond == 0) tr("common.unlimited_2", "unlimited") else "$bytesPerSecond B/s"
    return buildString {
        appendLine(calendar.name)
        appendLine(if (calendar.enabled) tr("local_speed_calendar_settings.local_speed_calendar_enabled", "Local speed calendar enabled") else tr("local_speed_calendar_settings.local_speed_calendar_disabled",
            "Local speed calendar disabled"))
        appendLine(tr("local_speed_calendar_settings.time_zone", "Time zone {id}", calendar.zone.id))
        appendLine(tr("local_speed_calendar_settings.starts_on", "Starts on {days}", calendar.days.sorted().joinToString(", ") {
            it.getDisplayName(TextStyle.FULL, Locale.getDefault())
        }))
        appendLine(tr("local_speed_calendar_settings.window_to", "Window {start} to {end}", calendar.start, calendar.end))
        appendLine(tr("local_speed_calendar_settings.download_limit",
            "Download limit {downloadBytesPerSecond}",
            rate(calendar.limits.downloadBytesPerSecond)))
        append(tr("local_speed_calendar_settings.upload_limit",
            "Upload limit {uploadBytesPerSecond}",
            rate(calendar.limits.uploadBytesPerSecond)))
        state.overrideWindow?.let { append(tr("local_speed_calendar_settings.normal_limits_for_the_saved_window_to",
            "\nNormal limits for the saved window {start} to {end} UTC",
            it.start, it.end)) }
    }
}

@Composable
private fun LocalSpeedWindowControls(status: LocalSpeedStatus, state: LocalSpeedCalendarState,
    saving: Boolean, save: (LocalSpeedCalendarState) -> Unit) {
    val calendar = state.calendar ?: return
    val hours = "${calendar.start}–${calendar.end} (${calendar.zone.id})"
    val days = calendar.days.sortedBy { it.value }.joinToString(", ") { it.getDisplayName(TextStyle.FULL, Locale.getDefault()) }
    val heading = tr("local_speed_calendar_settings.saved_speed_calendar_2", "Saved speed calendar · {calendarName}", calendar.name)
    CopyableClientSettingValues(
        owner = state,
        displayed = listOf(heading, days, hours),
        complete = listOf(heading, if (calendar.enabled) tr("local_speed_calendar_settings.enabled", "Enabled") else tr("common.off", "Off"), days, hours) +
            localExactRateValues(tr("local_speed_calendar_settings.scheduled_local_speed_limits", "Scheduled Local speed limits"), calendar.limits),
        copyLabel = tr("local_speed_calendar_settings.copy_saved_speed_calendar", "Copy saved speed calendar"),
        current = { !saving }
    )
    val window = calendar.windowAt(status.now)
    val overrideActive = window != null && window == state.overrideWindow
    val desired = when {
        overrideActive -> tr("local_speed_calendar_settings.normal_limits_until_the_current_window_ends",
            "Normal limits until the current window ends.")
        window != null -> tr("local_speed_calendar_settings.scheduled_limits_for", "Scheduled limits for {calendarName}.", calendar.name)
        calendar.enabled -> tr("local_speed_calendar_settings.normal_limits_outside_the_window",
            "Normal limits outside the {calendarName} window.",
            calendar.name)
        else -> tr("local_speed_calendar_settings.normal_limits_while_the_calendar_is_off", "Normal limits while the calendar is off.")
    }
    Text(desired, style = MaterialTheme.typography.bodySmall)
    val effective = status.liveLimits
    Text(when {
        !status.hasLiveEngine -> tr("common.limits_take_effect_when_the_local_engine", "Limits take effect when the Local engine starts.")
        effective == null -> tr("common.the_local_engines_current_speed_limits_could",
            "The Local engine's current speed limits could not be read.")
        effective != status.expectedLimits -> tr("local_speed_calendar_settings.the_engine_has_not_confirmed_the_scheduled",
            "The engine has not confirmed the scheduled limits. {speedLimitSummary}",
            speedLimitSummary(effective))
        else -> speedLimitSummary(effective)
    }, style = MaterialTheme.typography.bodySmall)
    if (window != null) {
        val expiry = window.end.atZone(calendar.zone).format(DateTimeFormatter.ofPattern("EEE MMM d, HH:mm XXX"))
        Text(tr("local_speed_calendar_settings.this_window_ends", "This window ends {expiry}.", expiry), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { save(state.copy(overrideWindow = if (overrideActive) null else window)) },
            enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (overrideActive) tr("local_speed_calendar_settings.resume_scheduled_limits", "Resume scheduled limits") else tr("local_speed_calendar_settings.use_normal_limits_until_this_window_ends",
                "Use normal limits until this window ends"))
        }
    }
}

@Composable
private fun LocalSpeedCalendarFields(saved: LocalSpeedCalendar?, saving: Boolean, save: (LocalSpeedCalendar) -> Unit) {
    var enabled by remember(saved) { mutableStateOf(saved?.enabled ?: false) }
    var name by remember(saved) { mutableStateOf(saved?.name ?: tr("local_speed_calendar_settings.low_traffic", "Low traffic")) }
    var zone by remember(saved) { mutableStateOf(saved?.zone?.id ?: ZoneId.systemDefault().id) }
    var days by remember(saved) { mutableStateOf(saved?.days ?: DayOfWeek.values().toSet()) }
    var start by remember(saved) { mutableStateOf(saved?.start?.toString() ?: "18:00") }
    var end by remember(saved) { mutableStateOf(saved?.end?.toString() ?: "23:00") }
    var down by remember(saved) { mutableStateOf(saved?.limits?.downloadBytesPerSecond?.takeIf { it > 0 }?.div(1024)?.toString() ?: "") }
    var up by remember(saved) { mutableStateOf(saved?.limits?.uploadBytesPerSecond?.takeIf { it > 0 }?.div(1024)?.toString() ?: "") }
    val selected = remember(enabled, name, zone, days, start, end, down, up) {
        try {
            val limits = LocalRateLimits(parseSpeedLimit(down) ?: -1, parseSpeedLimit(up) ?: -1)
            LocalSpeedCalendar(enabled, name.trim(), ZoneId.of(zone.trim()), days,
                LocalTime.parse(start), LocalTime.parse(end), limits)
        } catch (_: RuntimeException) { null }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(enabled, enabled = !saving, role = Role.Checkbox, onValueChange = { enabled = it }),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("LocalSpeedCalendarSettings.1", checked = enabled, onCheckedChange = null, enabled = !saving)
        Text(tr("local_speed_calendar_settings.enable_this_schedule", "Enable this schedule"))
    }
    CalendarField(tr("local_speed_calendar_settings.profile_name", "Profile name"), name, !saving) { name = it }
    CalendarField(tr("local_speed_calendar_settings.time_zone_2", "Time zone"), zone, !saving) { zone = it }
    CalendarWeekdays(days, !saving) { days = it }
    CalendarField(tr("local_speed_calendar_settings.start_hh_mm", "Start (HH:mm)"), start, !saving) { start = it }
    CalendarField(tr("local_speed_calendar_settings.end_hh_mm", "End (HH:mm)"), end, !saving) { end = it }
    CalendarField(tr("local_speed_calendar_settings.scheduled_download_limit_kib_s", "Scheduled download limit (KiB/s)"), down, !saving) { down = it }
    CalendarField(tr("local_speed_calendar_settings.scheduled_upload_limit_kib_s", "Scheduled upload limit (KiB/s)"), up, !saving) { up = it }
    Text(tr("local_speed_calendar_settings.a_blank_rate_is_unlimited_set_at",
        "A blank rate is unlimited. Set at least one limit. An overnight window uses the day it starts."),
        style = MaterialTheme.typography.bodySmall)
    if (selected == null) Text(tr("local_speed_calendar_settings.enter_a_name_a_time_zone_distinct",
        "Enter a name, a time zone, distinct times, at least one day, and valid rates."),
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { selected?.let(save) }, enabled = !saving && selected != null && selected != saved,
        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_speed_calendar_settings.save_speed_calendar", "Save speed calendar")) }
}

@Composable
internal fun CalendarField(label: String, value: String, enabled: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = { if (it.length <= 80) onChange(it) },
        enabled = enabled, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun CalendarWeekdays(days: Set<DayOfWeek>, enabled: Boolean, onChange: (Set<DayOfWeek>) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        DayOfWeek.values().forEach { day ->
            FilterChip(selected = day in days, onClick = { onChange(if (day in days) days - day else days + day) },
                label = { Text(day.getDisplayName(TextStyle.SHORT, Locale.getDefault())) }, enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp))
        }
    }
}
