package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.padding
import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** The saved client a timed switch belongs to. */
internal data class TimedSwitchTarget(val profileId: String, val binding: String) {
    companion object {
        /** Only a saved, verified typed client can be changed later without Chunks open. */
        fun of(profile: RememberedRemoteProtocolProfiles.Profile): TimedSwitchTarget? =
            if (RemoteBackgroundMonitor.automatable(profile) && RemoteBackgroundMonitor.eligible(profile))
                TimedSwitchTarget(profile.id, io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(profile)) else null

        fun saved(context: Context, profileId: String): TimedSwitchTarget? =
            RememberedRemoteProtocolProfiles(context).list().singleOrNull { it.id == profileId }?.let(::of)
    }
}

/** O043: how long the alternative limits stay on. Null keeps them on until the person switches back. */
@Composable
internal fun TimedSwitchChoice(selected: Long?, limit: Boolean = false, onSelect: (Long?) -> Unit) {
    val options = listOf<Pair<Long?, String>>(null to if (limit) tr("temporary_speed_mode_section.until_i_change_it", "Until I change it") else tr("temporary_speed_mode_section.until_i_switch_back",
        "Until I switch back")) + TemporarySpeedMode.DURATIONS
    options.forEach { (millis, label) ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected == millis, role = Role.RadioButton) { onSelect(millis) },
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton("TemporarySpeedModeSection.1", selected == millis, onClick = null, modifier = Modifier.padding(end = 10.dp))
            Text(if (millis == null) label else if (limit) tr("temporary_speed_mode_section.for_then_the_earlier_limit",
                "For {label}, then the earlier limit",
                label) else tr("temporary_speed_mode_section.for_then_switch_back",
                "For {label}, then switch back",
                label))
        }
    }
    if (selected != null && limit) Text(tr("temporary_speed_mode_section.chunks_sets_the_earlier_limit_only_if",
        "Chunks sets the earlier limit only if the client still shows this one then, reading it first. It does this while Chunks is " +
        "open, or in a background check Android may delay."), style = MaterialTheme.typography.bodySmall)
    else if (selected != null) Text(tr("temporary_speed_mode_section.chunks_switches_back_only_if_the_client",
        "Chunks switches back only if the client still shows these limits then, reading it first. It does this while Chunks is open, " +
        "or in a background check Android may delay. If anything changed, including the client's own schedule, the limits are left as " +
        "they are."), style = MaterialTheme.typography.bodySmall)
}

/**
 * After a manual mode switch: saves the timed switch back when one was chosen and the switch to alternative limits is
 * confirmed; any other manual switch ends an earlier timed switch, since the person took over. Returns text to add to
 * the result, or null.
 */
internal suspend fun recordManualSwitch(context: Context, target: TimedSwitchTarget, durationMillis: Long?,
                                        outcome: SettingEditOutcome<NativeBandwidth>): String? = withContext(Dispatchers.IO) {
    val store = TemporarySpeedMode.Store(context)
    val observed = when (outcome) {
        is SettingEditOutcome.Verified -> outcome.observed
        is SettingEditOutcome.Unchanged -> outcome.observed
        else -> null
    }
    if (durationMillis == null || observed?.alternate?.enabled != true) {
        val had = store.overridesOrNull()?.any { it.profileId == target.profileId } ?: false
        if (had && !(store.cancel(target.profileId) && TemporarySpeedMode.sync(context)))
            return@withContext tr("temporary_speed_mode_section.the_earlier_timed_switch_back_could_not",
                "The earlier timed switch back could not be cancelled.")
        return@withContext if (durationMillis != null) tr("temporary_speed_mode_section.it_will_not_switch_back_by_itself",
            "It will not switch back by itself.") else null
    }
    when {
        !store.put(TemporarySpeedMode.Override(target.profileId, target.binding,
            System.currentTimeMillis() + durationMillis, observed)) -> tr("temporary_speed_mode_section.it_will_not_switch_back_by_itself",
                "It will not switch back by itself.")
        !TemporarySpeedMode.sync(context) -> tr("temporary_speed_mode_section.it_switches_back_only_while_chunks_is",
            "It switches back only while Chunks is open.")
        else -> null
    }
}

/** The pending switch back for this client, with Cancel, and the last result. */
@Composable
internal fun TimedSwitchStatus(target: TimedSwitchTarget, refresh: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var local by remember { mutableIntStateOf(0) }
    var state by remember(target) { mutableStateOf<Triple<Boolean, TemporarySpeedMode.Override?, TemporarySpeedMode.Result?>?>(null) }
    LaunchedEffect(target, refresh, local) {
        state = withContext(Dispatchers.IO) {
            val store = TemporarySpeedMode.Store(context)
            val all = store.overridesOrNull()
            Triple(all == null, all?.firstOrNull { it.profileId == target.profileId && it.binding == target.binding },
                store.results().lastOrNull { it.profileId == target.profileId })
        }
    }
    val (unreadable, pending, result) = state ?: return
    val format = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    if (unreadable) {
        Text(tr("temporary_speed_mode_section.saved_timed_switches_could_not_be_read",
            "Saved timed switches could not be read, so none will switch back. Clearing them changes no client."))
        OutlinedButton(onClick = {
            scope.launch {
                withContext(Dispatchers.IO) { TemporarySpeedMode.Store(context).reset(); TemporarySpeedMode.sync(context) }
                local++
            }
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("temporary_speed_mode_section.clear_timed_switches", "Clear timed switches")) }
    } else if (pending != null) {
        Text(if (pending.sent) tr("temporary_speed_mode_section.switching_back_to_normal_limits_waiting_to",
            "Switching back to normal limits; waiting to confirm it.")
            else tr("temporary_speed_mode_section.switches_back_to_normal_limits_after_if",
                "Switches back to normal limits after {formatFormat} if nothing else changes.",
                format.format(Date(pending.revertAtMillis))))
        if (!pending.sent) OutlinedButton(onClick = {
            scope.launch {
                withContext(Dispatchers.IO) { TemporarySpeedMode.Store(context).cancel(target.profileId); TemporarySpeedMode.sync(context) }
                local++
            }
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("temporary_speed_mode_section.keep_alternative_limits_on",
            "Keep alternative limits on")) }
    } else if (result != null) {
        Text(tr("temporary_speed_mode_section.timed_switch",
            "Timed switch, {formatFormat}: {resultText}",
            format.format(Date(result.atMillis)), result.text), style = MaterialTheme.typography.bodySmall)
    }
}
