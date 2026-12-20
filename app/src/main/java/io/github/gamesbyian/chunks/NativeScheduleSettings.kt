package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** The client's alternative-speed schedule, with separate review for each changed field. */
@Composable
internal fun NativeScheduleSettings(label: String, kind: String, editor: ClientScheduleEditor,
    ownerCurrent: () -> Boolean = { true }, refreshBandwidth: () -> Unit = {},
    load: suspend () -> NativeSchedule?) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var schedule by remember(editor) { mutableStateOf<NativeSchedule?>(null) }
    var editing by remember(editor) { mutableStateOf<Pair<ScheduleField, ScheduleTarget?>?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val comparisonReport = rememberSettingsComparison(editor, kind)
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
    var reviewedAuthority by remember(editor) { mutableStateOf<GuardedSettingApply.Witness?>(null) }
    LaunchedEffect(editor, refresh) {
        loading = true
        schedule = null
        editing = null
        reviewedAuthority = null
        try {
            val witness = guard.capture()
            schedule = withTimeoutOrNull(45_000) { load() }
            reviewedAuthority = witness
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            schedule = null // The reply may contain private account information.
        } finally {
            loading = false
        }
    }
    // A client without a schedule shows nothing beyond the read itself.
    if (!loading && schedule == null && result == null) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$kind · Speed schedule", style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> "Changing this client's speed schedule…"
            loading -> "Reading this client's speed schedule…"
            schedule != null && reviewedAuthority?.current() == true -> "Speed schedule confirmed by this client."
            else -> "Could not confirm this client's speed schedule."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (schedule != null) Text("While on, the client itself switches to its alternative limits when the window " +
            "starts and back when it ends. Turning the schedule off does not switch back: use Switch to normal limits " +
            "now under Speed & bandwidth. That panel refreshes with this schedule. The client can take time " +
            "to switch, and a manual switch can stay in effect within the window.", style = MaterialTheme.typography.bodySmall)
        val current = schedule?.takeIf { reviewedAuthority?.current() == true }
        current?.let {
            CopyableClientSettingValues(editor, scheduleLines(it), "Copy schedule settings") {
                reviewedAuthority?.current() == true && schedule === current && !loading && !applying
            }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val review = editing
        if (current != null && !loading && !applying) {
            if (review == null) {
                PortableScheduleSettings.client(kind)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableScheduleSettings.capture(client, current),
                        transferLabel = "Transfer speed schedule",
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableScheduleSettings.review(client, current, key, value) != null },
                        onReview = { saved ->
                            result = null
                            editing = PortableScheduleSettings.review(client, current, saved.key, saved.value)
                        }) { reviewedAuthority?.current() == true && schedule === current && editing == null && !loading && !applying }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { result = null; editing = ScheduleField.ENABLED to null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (current.enabled) "Turn speed schedule off" else "Turn speed schedule on")
                    }
                    OutlinedButton(onClick = { result = null; editing = ScheduleField.START to null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Change start time")
                    }
                    OutlinedButton(onClick = { result = null; editing = ScheduleField.END to null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Change end time")
                    }
                    OutlinedButton(onClick = { result = null; editing = ScheduleField.DAYS to null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Change days")
                    }
                }
            } else {
                val field = review.first
                ScheduleEditReview(label, current, field, editor.supportsCustomDaySets, review.second,
                    onCancel = { editing = null }) { target ->
                    guard.start(scope, reviewedAuthority, stillReviewed = { editing === review && schedule === current && !loading },
                        begin = { applying = true }, edit = { editor.apply(current, field, target) },
                        settle = { outcome ->
                            result = when (outcome) {
                                is SettingEditOutcome.Verified -> "Changed: the client now reports the new speed schedule setting."
                                is SettingEditOutcome.Unchanged -> "No change sent: the client already reports that setting."
                                is SettingEditOutcome.ChangedSinceReview ->
                                    "No change sent: the client's schedule changed since you reviewed it. Check the current values."
                                is SettingEditOutcome.Refused -> "No change sent: ${outcome.reason.removeSuffix(".")}."
                                is SettingEditOutcome.Pending ->
                                    "The client accepted the request but does not yet report the new setting. Check before trying again."
                                is SettingEditOutcome.Uncertain ->
                                    "Not confirmed: the client may have changed its schedule. Check the current values before trying again."
                            }
                            editing = null
                            refresh++
                            refreshBandwidth()
                        },
                        release = { applying = false })
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++; refreshBandwidth() }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh speed schedule") }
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
                val minute = parseTime(draft)
                OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter { it in '0'..'9' || it == ':' }.take(5) },
                    label = { Text("New ${if (field == ScheduleField.START) "start" else "end"} time (HH:MM, client time zone)") },
                    singleLine = true, keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { target = ScheduleTarget.Minute(requireNotNull(minute)) }, enabled = minute != null,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Review time") }
                    OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            }
            ScheduleField.DAYS -> ScheduleDaysChoice(reviewed.days, supportsCustomDaySets, onCancel) { days ->
                target = ScheduleTarget.Days(days)
            }
        }
    } else {
        val question = when (chosen) {
            is ScheduleTarget.Switch -> if (chosen.on) "Turn the speed schedule on for $label? The client will switch every " +
                "transfer to its alternative limits ${windowText(reviewed)}, and back to its normal limits outside it."
                else "Turn the speed schedule off on $label? The client keeps whichever limits are active until you change them."
            is ScheduleTarget.Minute -> "Set the schedule ${if (field == ScheduleField.START) "start" else "end"} on $label to " +
                "${scheduleTime(chosen.minute)} (client time zone)?" + if (reviewed.enabled) " The schedule is on, so this changes when " +
                "every transfer switches limits." else ""
            is ScheduleTarget.Days -> "Set the schedule days on $label to ${daysText(chosen.days)}?" +
                if (reviewed.enabled) " The schedule is on, so this changes when every transfer switches limits." else ""
        }
        Text(question)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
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
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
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
        Text("Choose individual days")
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
                enabled = selected.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) { Text("Review days") }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

/** "HH:MM" with 00:00–23:59 only; anything else is not a time. */
internal fun parseTime(text: String): Int? {
    val match = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$").matchEntire(text.trim()) ?: return null
    return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
}

internal fun scheduleTime(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)

private val scheduleDayNames = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

internal fun daysText(days: NativeSchedule.Days): String = when (days) {
    NativeSchedule.Days.EveryDay -> "every day"
    NativeSchedule.Days.Weekdays -> "weekdays"
    NativeSchedule.Days.Weekends -> "weekends"
    is NativeSchedule.Days.Specific -> days.isoDays.joinToString(", ") {
        scheduleDayNames[it - 1].take(3)
    }
}

internal fun scheduleLines(schedule: NativeSchedule): List<String> = listOf(
    "Speed schedule · ${if (schedule.enabled) "on" else "off"}",
    "Alternative limits ${windowText(schedule)} (in the client's time zone)")

private fun windowText(schedule: NativeSchedule): String {
    val days = when (val d = schedule.days) {
        NativeSchedule.Days.EveryDay -> "every day"
        NativeSchedule.Days.Weekdays -> "on weekdays"
        NativeSchedule.Days.Weekends -> "at weekends"
        is NativeSchedule.Days.Specific -> "on " + daysText(d)
    }
    return "from ${scheduleTime(schedule.fromMinute)} to ${scheduleTime(schedule.toMinute)} $days"
}
