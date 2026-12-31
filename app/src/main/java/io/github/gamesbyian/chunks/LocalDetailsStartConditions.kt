package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalDetailsStartConditions(owner: DetailCopyOwner) = key(owner.generation) {
    val context = LocalContext.current.applicationContext
    val active by rememberUpdatedState(owner.current)
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<String?>(null) }
    val action = Modifier.heightIn(min = 48.dp)

    OutlinedButton(onClick = {
        if (!pending && active()) {
            pending = true
            report = null
            scope.launch {
                try {
                    val observation = withContext(Dispatchers.IO) {
                        val store = LocalTransferConditionStore(context)
                        val saved = store.read()
                        val observed = saved.observeDevice(context)
                        val now = Instant.now()
                        if (saved == store.read()) localStartConditionReport(saved, observed, now) else null
                    }
                    if (active()) report = observation ?: tr("local_details_start_conditions.the_saved_local_conditions_changed_check_again",
                        "The saved Local conditions changed. Check again.")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (active()) report = tr("local_details_start_conditions.the_saved_local_conditions_could_not_be",
                        "The saved Local conditions could not be read.")
                } finally {
                    pending = false
                }
            }
        }
    }, enabled = !pending && active(), modifier = action.pairInDetails()) {
        Text(if (pending) tr("local_details_start_conditions.checking_local_start_conditions", "Checking Local start conditions…") else tr("local_details_start_conditions.check_local_start_conditions",
            "Check Local start conditions"))
    }
    val shown = report
    if (shown != null && active()) {
        val clipboard = rememberInformationClipboard(shown, sensitive = true) { active() && report == shown }
        SelectableInformation(clipboard) {
            Text(shown, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        OutlinedButton(onClick = { clipboard.copy(shown) }, modifier = action) {
            Text(tr("local_details_start_conditions.copy_local_start_conditions", "Copy Local start conditions"))
        }
    }
}

internal fun localStartConditionReport(
    rules: LocalTransferConditions, device: DeviceTransferConditions, now: Instant
): String {
    val checks = rules.checks(device, now)
    if (checks.isEmpty()) return tr("local_details_start_conditions.local_start_conditions_are_off", "Local start conditions are off.")
    return buildString {
        appendLine(tr("local_details_start_conditions.local_start_conditions_checked", "Local start conditions checked {now}", now))
        for (check in checks) {
            append(check.requirement.replaceFirstChar { it.uppercaseChar() })
            append(" · ")
            append(when (check.meets) {
                true -> tr("local_details_start_conditions.met", "Met")
                false -> tr("local_details_start_conditions.unmet", "Unmet")
                null -> tr("local_details_start_conditions.android_report_unavailable", "Android report unavailable")
            })
            check.observedValue?.let { append(" · $it") }
            appendLine()
        }
        rules.activityWindow?.let { window ->
            window.nextBoundary(now)?.let { next ->
                val boundary = next.at.atZone(window.zone).toOffsetDateTime()
                val transition = if (next.opens) tr("local_details_start_conditions.opens", "opens") else tr("local_details_start_conditions.closes", "closes")
                appendLine(tr("local_details_start_conditions.local_activity_window",
                    "Local activity window {transition} {boundary} ({id}).",
                    transition, boundary, window.zone.id))
            }
        }
        append(tr("local_details_start_conditions.for_a_fresh_reading_check_again_starting",
            "For a fresh reading, check again. Starting a transfer is a separate action."))
    }
}
