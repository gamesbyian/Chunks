package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.ClockMinute
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.DelugeScheduleEditor
import io.github.gamesbyian.chunks.rpc.DelugeScheduleField
import io.github.gamesbyian.chunks.rpc.DelugeScheduleTarget
import io.github.gamesbyian.chunks.rpc.DelugeWeekSchedule
import io.github.gamesbyian.chunks.rpc.DelugeWeekSchedule.Mode
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

private val dayNames by localized { listOf(tr("common.monday", "Monday"), tr("common.tuesday", "Tuesday"), tr("common.wednesday", "Wednesday"), tr("common.thursday", "Thursday"), tr("common.friday", "Friday"), tr("common.saturday", "Saturday"), tr("common.sunday", "Sunday")) }
private val touch = Modifier.heightIn(min = 48.dp)

private fun hour(value: Int) = if (value == 24) "24:00" else ClockMinute.format(value * 60)

/** "Monday–Friday · Slow 08:00–18:00 · Stopped 22:00–24:00", with days that read the same shown together. */
internal fun delugeScheduleLines(hours: List<List<Mode>>): List<String> {
    fun day(index: Int): String {
        val runs = mutableListOf<String>()
        var start = 0
        while (start < hours.size) {
            val mode = hours[start][index]
            var end = start
            while (end < hours.size && hours[end][index] == mode) end++
            if (mode != Mode.NORMAL)
                runs += mode.label + if (end - start == hours.size) tr("deluge_schedule_settings.all_day", " all day") else " ${hour(start)}–${hour(end)}"
            start = end
        }
        return if (runs.isEmpty()) tr("deluge_schedule_settings.normal_all_day", "Normal all day") else runs.joinToString(" · ")
    }
    val descriptions = dayNames.indices.map(::day)
    val lines = mutableListOf<String>()
    var from = 0
    while (from < dayNames.size) {
        val text = descriptions[from]
        var to = from
        while (to + 1 < dayNames.size && descriptions[to + 1] == text) to++
        lines += (if (from == 0 && to == dayNames.lastIndex) tr("deluge_schedule_settings.every_day", "Every day") else dayNames[from] + when (to - from) {
            0 -> ""
            1 -> ", ${dayNames[to]}"
            else -> "–${dayNames[to]}"
        }) + " · $text"
        from = to + 1
    }
    return lines
}

internal fun delugeSlowLines(slow: DelugeWeekSchedule.Slow): List<String> {
    fun rate(value: Double?) = if (value == null) tr("common.unlimited_2", "unlimited") else
        java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() + " KiB/s"
    fun count(value: Long?) = when { value == null -> tr("common.not_reported", "not reported"); value < 0 -> tr("common.unlimited_2", "unlimited"); else -> "$value" }
    return listOf(tr("deluge_schedule_settings.slow_hours_download_upload",
        "Slow hours · Download {down} · Upload {up}",
        rate(slow.down), rate(slow.up)),
        tr("deluge_schedule_settings.slow_hours_active_transfers_downloading_seeding",
            "Slow hours · Active transfers {active} · Downloading {downloading} · Seeding {seeding}",
            count(slow.active), count(slow.downloading), count(slow.seeding)))
}

private data class DelugeScheduleReading(val schedule: DelugeWeekSchedule, val currentMode: Mode?)

/** Deluge's bundled Scheduler plugin, read and changed one reviewed setting at a time. */
@Composable
internal fun DelugeScheduleSettings(label: String, editor: DelugeScheduleEditor, ownerCurrent: () -> Boolean) {
    val setting = remember(editor, label) {
        ReviewedClientSetting<DelugeScheduleReading, DelugeScheduleField, DelugeScheduleTarget>(
            title = tr("deluge_schedule_settings.deluge_weekly_schedule", "Deluge · Weekly schedule"), noun = tr("deluge_schedule_settings.weekly_schedule", "weekly schedule"),
            read = { editor.read()?.let { schedule ->
                DelugeScheduleReading(schedule, if (schedule.on) editor.now() else null)
            } },
            apply = { observation, field, target -> editor.apply(observation.schedule, field, target) },
            status = { if (it.schedule.on) tr("deluge_schedule_settings.schedule_confirmed_by_this_client",
                "Schedule confirmed by this client.") else tr("deluge_schedule_settings.the_schedule_is_off_deluge_has_it",
                "The schedule is off. Deluge has it as the Scheduler plugin.") },
            values = { observation, current ->
                DelugeScheduleValues(editor, observation.schedule, observation.currentMode, current)
            },
            actions = { observation, edit -> DelugeScheduleActions(observation.schedule.on, edit) },
            editor = { observation, field, cancel, apply ->
                DelugeScheduleEdit(label, observation.schedule, field, cancel, apply)
            })
    }
    ReviewedClientSection(editor, setting, ownerCurrent)
}

@Composable
private fun DelugeScheduleValues(owner: Any, schedule: DelugeWeekSchedule, now: Mode?, current: () -> Boolean) {
    val hours = schedule.hours ?: return
    Text(tr("deluge_schedule_settings.deluge_applies_this_itself_on_its_own",
        "Deluge applies this itself, on its own device's clock. Normal hours use the limits above. Slow hours use the slow limits " +
        "here. Stopped hours pause every transfer."), style = MaterialTheme.typography.bodySmall)
    CopyableClientSettingValues(owner, listOfNotNull(now?.let { tr("deluge_schedule_settings.this_hour", "This hour · {label}", it.label) }) + delugeScheduleLines(hours) +
        schedule.slow?.let(::delugeSlowLines).orEmpty(), tr("common.copy_schedule_settings", "Copy schedule settings"), current = current)
}

@Composable
private fun DelugeScheduleActions(on: Boolean, edit: (DelugeScheduleField) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    if (on) {
        OutlinedButton(onClick = { edit(DelugeScheduleField.HOURS) }, modifier = touch) { Text(tr("deluge_schedule_settings.change_scheduled_hours",
            "Change scheduled hours")) }
        OutlinedButton(onClick = { edit(DelugeScheduleField.SLOW_DOWN) }, modifier = touch) { Text(tr("deluge_schedule_settings.change_slow_download_limit",
            "Change slow download limit")) }
        OutlinedButton(onClick = { edit(DelugeScheduleField.SLOW_UP) }, modifier = touch) { Text(tr("deluge_schedule_settings.change_slow_upload_limit",
            "Change slow upload limit")) }
    }
    OutlinedButton(onClick = { edit(DelugeScheduleField.PLUGIN) }, modifier = touch) {
        Text(if (on) tr("deluge_schedule_settings.turn_weekly_schedule_off", "Turn weekly schedule off") else tr("deluge_schedule_settings.turn_weekly_schedule_on", "Turn weekly schedule on"))
    }
}

@Composable
private fun DelugeScheduleEdit(label: String, reviewed: DelugeWeekSchedule, field: DelugeScheduleField,
                               cancel: () -> Unit, apply: (DelugeScheduleTarget) -> Unit) {
    var target by remember(field, reviewed) {
        mutableStateOf<DelugeScheduleTarget?>(if (field == DelugeScheduleField.PLUGIN) DelugeScheduleTarget.Plugin(!reviewed.on) else null)
    }
    when (val chosen = target) {
        null -> if (field == DelugeScheduleField.HOURS) DelugeHoursChoice(reviewed, cancel) { target = DelugeScheduleTarget.Hours(it) }
            else DelugeLimitChoice(if (field == DelugeScheduleField.SLOW_DOWN) "download" else "upload", cancel) { target = DelugeScheduleTarget.Limit(it) }
        else -> {
            Text(when (chosen) {
                is DelugeScheduleTarget.Plugin -> if (chosen.on) tr("deluge_schedule_settings.turn_on_the_scheduler_plugin_on_deluge",
                    "Turn on the Scheduler plugin on {label}? Deluge applies a timetable it saved earlier at once, which may slow or " +
                    "stop transfers. Without one, every hour is normal.",
                    label)
                    else tr("deluge_schedule_settings.turn_off_the_scheduler_plugin_on_deluge",
                        "Turn off the Scheduler plugin on {label}? Deluge returns to its normal limits and resumes paused activity. " +
                        "It keeps the timetable.",
                        label)
                is DelugeScheduleTarget.Hours -> tr("deluge_schedule_settings.set_this_timetable_on_stopped_hours_pause",
                    "Set this timetable on {label}?\n{delugeScheduleLines}{any, select, yes {\nStopped hours pause every transfer on " +
                    "this Deluge, including seeding.} other {}}",
                    label, delugeScheduleLines(chosen.hours).joinToString("\n"), chosen.hours.any { Mode.STOPPED in it })
                is DelugeScheduleTarget.Limit -> tr("deluge_schedule_settings.set_the_slow_hours_download_limit_on",
                    "Set the slow-hours {field, select, yes {download} other {upload}} limit on {label} to {kib}? It covers every " +
                    "transfer together.",
                    field == DelugeScheduleField.SLOW_DOWN, label, chosen.kib?.let { "$it KiB/s" } ?: tr("common.unlimited_2", "unlimited"))
            })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { apply(chosen) }, modifier = touch) { Text(tr("deluge_schedule_settings.apply_schedule_change",
                    "Apply schedule change")) }
                OutlinedButton(onClick = cancel, modifier = touch) { Text(tr("common.cancel", "Cancel")) }
            }
        }
    }
}

@Composable
private fun DelugeHoursChoice(reviewed: DelugeWeekSchedule, cancel: () -> Unit, review: (List<List<Mode>>) -> Unit) {
    var days by remember { mutableStateOf((1..5).toSet()) }
    var mode by remember { mutableStateOf(Mode.SLOW) }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    val next = from.toIntOrNull()?.let { start -> to.toIntOrNull()?.let { end -> reviewed.with(days, start, end, mode) } }
    Text(tr("deluge_schedule_settings.days", "Days"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        dayNames.forEachIndexed { index, name ->
            val day = index + 1
            FilterChip(selected = day in days, onClick = { days = if (day in days) days - day else days + day },
                label = { Text(name) }, modifier = touch)
        }
    }
    Text(tr("deluge_schedule_settings.during_these_hours", "During these hours"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Mode.entries.forEach { option -> FilterChip(selected = mode == option, onClick = { mode = option }, label = { Text(option.label) }, modifier = touch) }
    }
    HourField(tr("deluge_schedule_settings.from_hour_0_23_client_time", "From hour (0–23, client time)"), from) { from = it }
    HourField(tr("deluge_schedule_settings.to_hour_1_24", "To hour (1–24)"), to) { to = it }
    Text(tr("deluge_schedule_settings.deluge_schedules_whole_hours_an_end_at",
        "Deluge schedules whole hours. An end at or before the start runs into the next day. Other hours keep their setting."),
        style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { next?.let(review) }, enabled = next != null, modifier = touch) { Text(tr("deluge_schedule_settings.review_timetable",
            "Review timetable")) }
        OutlinedButton(onClick = cancel, modifier = touch) { Text(tr("common.cancel", "Cancel")) }
    }
}

@Composable
private fun HourField(label: String, value: String, change: (String) -> Unit) = OutlinedTextField(value,
    { text -> change(text.filter { it in '0'..'9' }.take(2)) }, label = { Text(label) }, singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())

@Composable
private fun DelugeLimitChoice(direction: String, cancel: () -> Unit, review: (Long?) -> Unit) {
    var draft by remember { mutableStateOf("") }
    val kib = draft.toLongOrNull()?.takeIf { it in 1..DelugeWeekSchedule.MAX_KIB }
    OutlinedTextField(draft, { text -> draft = text.filter { it in '0'..'9' }.take(7) }, singleLine = true,
        label = { Text(tr("deluge_schedule_settings.slow_limit_in_kib_s", "Slow {direction} limit in KiB/s", direction)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { kib?.let(review) }, enabled = kib != null, modifier = touch) { Text(tr("common.review_limit", "Review limit")) }
        OutlinedButton(onClick = { review(null) }, modifier = touch) { Text(tr("common.unlimited", "Unlimited")) }
        OutlinedButton(onClick = cancel, modifier = touch) { Text(tr("common.cancel", "Cancel")) }
    }
}
