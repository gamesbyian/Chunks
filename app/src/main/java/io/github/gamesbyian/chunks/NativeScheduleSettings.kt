package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.ClockMinute
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientScheduleEditor
import io.github.gamesbyian.chunks.rpc.NativeSchedule
import io.github.gamesbyian.chunks.rpc.ScheduleField
import io.github.gamesbyian.chunks.rpc.ScheduleTarget
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/** The client's alternative-speed schedule, with separate review for each changed field. */
@Composable
internal fun NativeScheduleSettings(label: String, kind: String, editor: ClientScheduleEditor,
    ownerCurrent: () -> Boolean = { true }, refreshBandwidth: () -> Unit = {},
    load: suspend () -> NativeSchedule?) {
    var editing by remember(editor) { mutableStateOf<Pair<ScheduleField, ScheduleTarget?>?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val comparisonReport = rememberSettingsComparison(editor, kind)
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
    val read = rememberReviewedSettingRead(guard, resetReview = {
        editing = null
    }, load = load)
    // A client without a schedule shows nothing beyond the read itself.
    if (!read.loading && read.current == null && result == null) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("native_schedule_settings.speed_schedule", "{kind} · Speed schedule", kind), style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> tr("native_schedule_settings.changing_this_clients_speed_schedule", "Changing this client's speed schedule…")
            read.loading -> tr("native_schedule_settings.reading_this_clients_speed_schedule", "Reading this client's speed schedule…")
            read.current != null -> tr("native_schedule_settings.speed_schedule_confirmed_by_this_client",
                "Speed schedule confirmed by this client.")
            else -> tr("native_schedule_settings.could_not_confirm_this_clients_speed_schedule",
                "Could not confirm this client's speed schedule.")
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (read.current != null) Text(tr("native_schedule_settings.while_on_the_client_itself_switches_to",
            "While on, the client itself switches to its alternative limits when the window starts and back when it ends. Turning the " +
            "schedule off does not switch back: use Switch to normal limits now under Speed & bandwidth. That panel refreshes with " +
            "this schedule. The client can take time to switch, and a manual switch can stay in effect within the window."), style = MaterialTheme.typography.bodySmall)
        val current = read.current
        current?.let {
            CopyableClientSettingValues(editor, scheduleLines(it), tr("common.copy_schedule_settings", "Copy schedule settings")) {
                read.current === current && !read.loading && !applying
            }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val review = editing
        if (current != null && !read.loading && !applying) {
            if (review == null) {
                NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.SCHEDULE)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableScheduleSettings.capture(client, current),
                        transferLabel = tr("native_schedule_settings.transfer_speed_schedule", "Transfer speed schedule"),
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableScheduleSettings.review(client, current, key, value) != null },
                        onReview = { saved ->
                            result = null
                            editing = PortableScheduleSettings.review(client, current, saved.key, saved.value)
                        }) { read.current === current && editing == null && !read.loading && !applying }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { result = null; editing = ScheduleField.ENABLED to null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (current.enabled) tr("native_schedule_settings.turn_speed_schedule_off", "Turn speed schedule off") else tr("native_schedule_settings.turn_speed_schedule_on",
                            "Turn speed schedule on"))
                    }
                    OutlinedButton(onClick = { result = null; editing = ScheduleField.START to null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("native_schedule_settings.change_start_time", "Change start time"))
                    }
                    OutlinedButton(onClick = { result = null; editing = ScheduleField.END to null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("native_schedule_settings.change_end_time", "Change end time"))
                    }
                    OutlinedButton(onClick = { result = null; editing = ScheduleField.DAYS to null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("native_schedule_settings.change_days", "Change days"))
                    }
                }
            } else {
                val field = review.first
                ScheduleEditReview(label, current, field, editor.supportsCustomDaySets, review.second,
                    onCancel = { editing = null }) { target ->
                    guard.start(scope, read.witness, stillReviewed = { editing === review && read.current === current && !read.loading },
                        begin = { applying = true }, edit = { editor.apply(current, field, target) },
                        settle = { outcome ->
                            result = when (outcome) {
                                is SettingEditOutcome.Verified -> tr("native_schedule_settings.changed_the_client_now_reports_the_new",
                                    "Changed: the client now reports the new speed schedule setting.")
                                is SettingEditOutcome.Unchanged -> tr("native_schedule_settings.no_change_sent_the_client_already_reports",
                                    "No change sent: the client already reports that setting.")
                                is SettingEditOutcome.ChangedSinceReview ->
                                    tr("native_schedule_settings.no_change_sent_the_clients_schedule_changed",
                                        "No change sent: the client's schedule changed since you reviewed it. Check the current " +
                                        "values.")
                                is SettingEditOutcome.Refused -> tr("common.no_change_sent",
                                    "No change sent: {removeSuffix}.",
                                    outcome.reason.removeSuffix("."))
                                is SettingEditOutcome.Pending ->
                                    tr("native_schedule_settings.the_client_accepted_the_request_but_does",
                                        "The client accepted the request but does not yet report the new setting. Check before trying " +
                                        "again.")
                                is SettingEditOutcome.Uncertain ->
                                    tr("native_schedule_settings.not_confirmed_the_client_may_have_changed",
                                        "Not confirmed: the client may have changed its schedule. Check the current values before " +
                                        "trying again.")
                            }
                            editing = null
                            read.refresh()
                            refreshBandwidth()
                        },
                        release = { applying = false })
                }
            }
        }
        OutlinedButton(onClick = { read.refresh(); refreshBandwidth() }, enabled = !read.loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("native_schedule_settings.refresh_speed_schedule",
                "Refresh speed schedule")) }
    }
}

@Composable
private fun ScheduleEditReview(
    label: String, reviewed: NativeSchedule, field: ScheduleField, supportsCustomDaySets: Boolean,
    initial: ScheduleTarget?, onCancel: () -> Unit, onApply: (ScheduleTarget) -> Unit
) {
    var draft by remember(field) { mutableStateOf("") }
    // The switch has a single possible change, so its review opens directly (no composition-time write).
    var target by remember(field, initial) {
        mutableStateOf<ScheduleTarget?>(initial ?: if (field == ScheduleField.ENABLED) ScheduleTarget.Switch(!reviewed.enabled) else null)
    }
    val chosen = target
    if (chosen == null) {
        when (field) {
            ScheduleField.ENABLED -> Unit
            ScheduleField.START, ScheduleField.END -> {
                val minute = ClockMinute.parse(draft.trim(), allowShortHour = true)
                OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter { it in '0'..'9' || it == ':' }.take(5) },
                    label = { Text(tr("native_schedule_settings.new_start_time_hh_mm_client_time",
                        "New {field, select, yes {start} other {end}} time (HH:MM, client time zone)",
                        field == ScheduleField.START)) },
                    singleLine = true, keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { target = ScheduleTarget.Minute(requireNotNull(minute)) }, enabled = minute != null,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_schedule_settings.review_time", "Review time")) }
                    OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                }
            }
            ScheduleField.DAYS -> ScheduleDaysChoice(reviewed.days, supportsCustomDaySets, onCancel) { days ->
                target = ScheduleTarget.Days(days)
            }
        }
    } else {
        val question = when (chosen) {
            is ScheduleTarget.Switch -> if (chosen.on) tr("native_schedule_settings.turn_the_speed_schedule_on_for_the",
                "Turn the speed schedule on for {label}? The client will switch every transfer to its alternative limits " +
                "{windowText}, and back to its normal limits outside it.",
                label, windowText(reviewed))
                else tr("native_schedule_settings.turn_the_speed_schedule_off_on_the",
                    "Turn the speed schedule off on {label}? The client keeps whichever limits are active until you change them.",
                    label)
            is ScheduleTarget.Minute -> tr("native_schedule_settings.set_the_schedule_start_on_to_client",
                "Set the schedule {field, select, yes {start} other {end}} on {label} to {minute} (client time zone)?{enabled, " +
                "select, yes { The schedule is on, so this changes when every transfer switches limits.} other {}}",
                field == ScheduleField.START, label, ClockMinute.format(chosen.minute), reviewed.enabled)
            is ScheduleTarget.Days -> tr("native_schedule_settings.set_the_schedule_days_on_to_the",
                "Set the schedule days on {label} to {daysText}?{enabled, select, yes { The schedule is on, so this changes when " +
                "every transfer switches limits.} other {}}",
                label, daysText(chosen.days), reviewed.enabled)
        }
        Text(question)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_change",
                "Apply change")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}

@Composable
private fun ScheduleDaysChoice(
    current: NativeSchedule.Days,
    supportsCustomDaySets: Boolean,
    onCancel: () -> Unit,
    onReview: (NativeSchedule.Days) -> Unit
) {
    val presets = listOf(NativeSchedule.Days.EveryDay, NativeSchedule.Days.Weekdays, NativeSchedule.Days.Weekends)
    val singleDays = if (supportsCustomDaySets) emptyList() else (1..7).map { NativeSchedule.Days.Specific(listOf(it)) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (presets + singleDays).forEach { days ->
            OutlinedButton(onClick = { onReview(days) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(daysText(days).replaceFirstChar { it.uppercase() })
            }
        }
        if (!supportsCustomDaySets) {
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    }
    if (supportsCustomDaySets) {
        var selected by remember(current) {
            mutableStateOf(when (current) {
                NativeSchedule.Days.EveryDay -> (1..7).toSet()
                NativeSchedule.Days.Weekdays -> (1..5).toSet()
                NativeSchedule.Days.Weekends -> setOf(6, 7)
                is NativeSchedule.Days.Specific -> current.isoDays.toSet()
            })
        }
        Text(tr("native_schedule_settings.choose_individual_days", "Choose individual days"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            scheduleDayNames.forEachIndexed { index, name ->
                val day = index + 1
                FilterChip(selected = day in selected,
                    onClick = { selected = if (day in selected) selected - day else selected + day },
                    label = { Text(name) }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onReview(ClientScheduleEditor.normalized(NativeSchedule.Days.Specific(selected.sorted()))) },
                enabled = selected.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_schedule_settings.review_days",
                    "Review days")) }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}

private val scheduleDayNames by localized { listOf(tr("common.monday", "Monday"), tr("common.tuesday", "Tuesday"), tr("common.wednesday", "Wednesday"), tr("common.thursday", "Thursday"), tr("common.friday", "Friday"), tr("common.saturday", "Saturday"), tr("common.sunday", "Sunday")) }

internal fun daysText(days: NativeSchedule.Days): String = when (days) {
    NativeSchedule.Days.EveryDay -> tr("native_schedule_settings.every_day", "every day")
    NativeSchedule.Days.Weekdays -> tr("native_schedule_settings.weekdays", "weekdays")
    NativeSchedule.Days.Weekends -> tr("native_schedule_settings.weekends", "weekends")
    is NativeSchedule.Days.Specific -> days.isoDays.joinToString(", ") {
        scheduleDayNames[it - 1].take(3)
    }
}

internal fun scheduleLines(schedule: NativeSchedule): List<String> = listOf(
    tr("native_schedule_settings.speed_schedule_on", "Speed schedule · {enabled, select, yes {on} other {off}}", schedule.enabled),
    tr("native_schedule_settings.alternative_limits_in_the_clients_time_zone",
        "Alternative limits {windowText} (in the client's time zone)",
        windowText(schedule)))

private fun windowText(schedule: NativeSchedule): String {
    val days = when (val d = schedule.days) {
        NativeSchedule.Days.EveryDay -> tr("native_schedule_settings.every_day", "every day")
        NativeSchedule.Days.Weekdays -> tr("native_schedule_settings.on_weekdays", "on weekdays")
        NativeSchedule.Days.Weekends -> tr("native_schedule_settings.at_weekends", "at weekends")
        is NativeSchedule.Days.Specific -> tr("native_schedule_settings.on", "on {daysText}", daysText(d))
    }
    return tr("native_schedule_settings.from_to",
        "from {fromMinute} to {toMinute} {days}",
        ClockMinute.format(schedule.fromMinute), ClockMinute.format(schedule.toMinute), days)
}
