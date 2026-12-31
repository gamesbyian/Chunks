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

private val dayNames = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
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
                runs += mode.label + if (end - start == hours.size) " all day" else " ${hour(start)}–${hour(end)}"
            start = end
        }
        return if (runs.isEmpty()) "Normal all day" else runs.joinToString(" · ")
    }
    val descriptions = dayNames.indices.map(::day)
    val lines = mutableListOf<String>()
    var from = 0
    while (from < dayNames.size) {
        val text = descriptions[from]
        var to = from
        while (to + 1 < dayNames.size && descriptions[to + 1] == text) to++
        lines += (if (from == 0 && to == dayNames.lastIndex) "Every day" else dayNames[from] + when (to - from) {
            0 -> ""
            1 -> ", ${dayNames[to]}"
            else -> "–${dayNames[to]}"
        }) + " · $text"
        from = to + 1
    }
    return lines
}

internal fun delugeSlowLines(slow: DelugeWeekSchedule.Slow): List<String> {
    fun rate(value: Double?) = if (value == null) "unlimited" else
        java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() + " KiB/s"
    fun count(value: Long?) = when { value == null -> "not reported"; value < 0 -> "unlimited"; else -> "$value" }
    return listOf("Slow hours · Download ${rate(slow.down)} · Upload ${rate(slow.up)}",
        "Slow hours · Active transfers ${count(slow.active)} · Downloading ${count(slow.downloading)} · Seeding ${count(slow.seeding)}")
}

private data class DelugeScheduleReading(val schedule: DelugeWeekSchedule, val currentMode: Mode?)

/** Deluge's bundled Scheduler plugin, read and changed one reviewed setting at a time. */
@Composable
internal fun DelugeScheduleSettings(label: String, editor: DelugeScheduleEditor, ownerCurrent: () -> Boolean) {
    val setting = remember(editor, label) {
        ReviewedClientSetting<DelugeScheduleReading, DelugeScheduleField, DelugeScheduleTarget>(
            title = "Deluge · Weekly schedule", noun = "weekly schedule",
            read = { editor.read()?.let { schedule ->
                DelugeScheduleReading(schedule, if (schedule.on) editor.now() else null)
            } },
            apply = { observation, field, target -> editor.apply(observation.schedule, field, target) },
            status = { if (it.schedule.on) "Schedule confirmed by this client." else "The schedule is off. Deluge has it as the Scheduler plugin." },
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
    Text("Deluge applies this itself, on its own device's clock. Normal hours use the limits above. Slow hours use the slow " +
        "limits here. Stopped hours pause every transfer.", style = MaterialTheme.typography.bodySmall)
    CopyableClientSettingValues(owner, listOfNotNull(now?.let { "This hour · ${it.label}" }) + delugeScheduleLines(hours) +
        schedule.slow?.let(::delugeSlowLines).orEmpty(), "Copy schedule settings", current = current)
}

@Composable
private fun DelugeScheduleActions(on: Boolean, edit: (DelugeScheduleField) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    if (on) {
        OutlinedButton(onClick = { edit(DelugeScheduleField.HOURS) }, modifier = touch) { Text("Change scheduled hours") }
        OutlinedButton(onClick = { edit(DelugeScheduleField.SLOW_DOWN) }, modifier = touch) { Text("Change slow download limit") }
        OutlinedButton(onClick = { edit(DelugeScheduleField.SLOW_UP) }, modifier = touch) { Text("Change slow upload limit") }
    }
    OutlinedButton(onClick = { edit(DelugeScheduleField.PLUGIN) }, modifier = touch) {
        Text(if (on) "Turn weekly schedule off" else "Turn weekly schedule on")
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
                is DelugeScheduleTarget.Plugin -> if (chosen.on) "Turn on the Scheduler plugin on $label? Deluge applies a timetable it " +
                    "saved earlier at once, which may slow or stop transfers. Without one, every hour is normal."
                    else "Turn off the Scheduler plugin on $label? Deluge returns to its normal limits and resumes paused activity. It keeps the timetable."
                is DelugeScheduleTarget.Hours -> "Set this timetable on $label?\n" + delugeScheduleLines(chosen.hours).joinToString("\n") +
                    if (chosen.hours.any { Mode.STOPPED in it }) "\nStopped hours pause every transfer on this Deluge, including seeding." else ""
                is DelugeScheduleTarget.Limit -> "Set the slow-hours ${if (field == DelugeScheduleField.SLOW_DOWN) "download" else "upload"} limit on " +
                    "$label to ${chosen.kib?.let { "$it KiB/s" } ?: "unlimited"}? It covers every transfer together."
            })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { apply(chosen) }, modifier = touch) { Text("Apply schedule change") }
                OutlinedButton(onClick = cancel, modifier = touch) { Text("Cancel") }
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
    Text("Days")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        dayNames.forEachIndexed { index, name ->
            val day = index + 1
            FilterChip(selected = day in days, onClick = { days = if (day in days) days - day else days + day },
                label = { Text(name) }, modifier = touch)
        }
    }
    Text("During these hours")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Mode.entries.forEach { option -> FilterChip(selected = mode == option, onClick = { mode = option }, label = { Text(option.label) }, modifier = touch) }
    }
    HourField("From hour (0–23, client time)", from) { from = it }
    HourField("To hour (1–24)", to) { to = it }
    Text("Deluge schedules whole hours. An end at or before the start runs into the next day. Other hours keep their setting.",
        style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { next?.let(review) }, enabled = next != null, modifier = touch) { Text("Review timetable") }
        OutlinedButton(onClick = cancel, modifier = touch) { Text("Cancel") }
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
        label = { Text("Slow $direction limit in KiB/s") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { kib?.let(review) }, enabled = kib != null, modifier = touch) { Text("Review limit") }
        OutlinedButton(onClick = { review(null) }, modifier = touch) { Text("Unlimited") }
        OutlinedButton(onClick = cancel, modifier = touch) { Text("Cancel") }
    }
}
