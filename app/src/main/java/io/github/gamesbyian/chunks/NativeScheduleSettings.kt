package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientScheduleEditor
import io.github.gamesbyian.chunks.rpc.NativeSchedule
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The client's alternative-speed schedule: window and days shown, the switch changed after review. */
@Composable
internal fun NativeScheduleSettings(label: String, kind: String, editor: ClientScheduleEditor, load: suspend () -> NativeSchedule?) {
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var schedule by remember { mutableStateOf<NativeSchedule?>(null) }
    var reviewing by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(refresh) {
        loading = true
        schedule = null
        try {
            schedule = withTimeoutOrNull(45_000) { load() }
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
            schedule != null -> "Speed schedule confirmed by this client."
            else -> "Could not confirm this client's speed schedule."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = schedule
        current?.let { scheduleLines(it).forEach { line -> Text(line) } }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        if (current != null && !loading && !applying) {
            if (!reviewing) {
                OutlinedButton(onClick = { result = null; reviewing = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (current.enabled) "Turn speed schedule off" else "Turn speed schedule on")
                }
            } else {
                Text(if (current.enabled) "Turn the speed schedule off on $label? The client keeps whichever limits " +
                    "are active until you change them."
                    else "Turn the speed schedule on for $label? The client will switch every transfer to its " +
                    "alternative limits ${windowText(current)}, and back to its normal limits outside it.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        applying = true
                        scope.launch {
                            val outcome = try {
                                editor.apply(current, !current.enabled)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                SettingEditOutcome.Uncertain("The client's reply was lost; refresh before trying again")
                            }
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
                            reviewing = false
                            applying = false
                            refresh++ // Every outcome is followed by a fresh read; nothing is re-sent.
                        }
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
                    OutlinedButton(onClick = { reviewing = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh speed schedule") }
    }
}

internal fun scheduleLines(schedule: NativeSchedule): List<String> = listOf(
    "Speed schedule · ${if (schedule.enabled) "on" else "off"}",
    "Alternative limits ${windowText(schedule)} (read-only here, in the client's time zone)")

private fun windowText(schedule: NativeSchedule): String {
    fun time(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)
    val days = when (val d = schedule.days) {
        NativeSchedule.Days.EveryDay -> "every day"
        NativeSchedule.Days.Weekdays -> "on weekdays"
        NativeSchedule.Days.Weekends -> "at weekends"
        is NativeSchedule.Days.Specific -> "on " + d.isoDays.joinToString(", ") {
            listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")[it - 1]
        }
    }
    return "from ${time(schedule.fromMinute)} to ${time(schedule.toMinute)} $days"
}
