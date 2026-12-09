package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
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
                        val observed = if (saved.enabled) DeviceTransferConditions.read(context) else
                            DeviceTransferConditions(null, null, null, null)
                        val now = Instant.now()
                        if (saved == store.read()) localStartConditionReport(saved, observed, now) else null
                    }
                    if (active()) report = observation ?: "The saved Local conditions changed. Check again."
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (active()) report = "The saved Local conditions could not be read."
                } finally {
                    pending = false
                }
            }
        }
    }, enabled = !pending && active(), modifier = action) {
        Text(if (pending) "Checking Local start conditions…" else "Check Local start conditions")
    }
    val shown = report
    if (shown != null && active()) {
        val clipboard = rememberInformationClipboard(shown, sensitive = true) { active() && report == shown }
        SelectableInformation(clipboard) {
            Text(shown, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        OutlinedButton(onClick = { clipboard.copy(shown) }, modifier = action) {
            Text("Copy Local start conditions")
        }
    }
}

internal fun localStartConditionReport(
    rules: LocalTransferConditions, device: DeviceTransferConditions, now: Instant
): String {
    val checks = rules.checks(device, now)
    if (checks.isEmpty()) return "Local start conditions are off."
    return buildString {
        appendLine("Local start conditions checked $now")
        for (check in checks) {
            append(check.requirement.replaceFirstChar { it.uppercaseChar() })
            append(" · ")
            append(when (check.meets) {
                true -> "Met"
                false -> "Unmet"
                null -> "Android report unavailable"
            })
            check.observedValue?.let { append(" · $it") }
            appendLine()
        }
        rules.activityWindow?.let { window ->
            window.nextBoundary(now)?.let { next ->
                val boundary = next.at.atZone(window.zone).toOffsetDateTime()
                val transition = if (next.opens) "opens" else "closes"
                appendLine("Local activity window $transition $boundary (${window.zone.id}).")
            }
        }
        append("For a fresh reading, check again. Starting a transfer is a separate action.")
    }
}
