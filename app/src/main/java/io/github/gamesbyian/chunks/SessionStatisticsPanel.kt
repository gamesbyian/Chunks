package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.rememberUpdatedState
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalSessionStatistics
import io.github.gamesbyian.chunks.engine.LocalSessionStatistics.Report
import io.github.gamesbyian.chunks.engine.LocalSessionStatistics.Section
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SessionStatisticsPanel(
    current: () -> LocalSessionStatistics? = { LocalEngineHolder.current()?.sessionStatistics },
    measure: suspend (LocalSessionStatistics) -> Report? = { it.measure() },
    sample: suspend (LocalSessionStatistics) -> Report? = { it.read() }
) {
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var interval by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    var attempted by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    var report by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf<Pair<LocalSessionStatistics, Report>?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Engine statistics", Modifier.semantics { heading() })
        Text("Read totals or compare two samples from the running engine. No names, addresses or paths are collected.")
        fun read(compare: Boolean) {
            if (busy) return
            interval = compare
            val source = current()
            attempted = true
            report = null
            if (source != null) {
                busy = true
                scope.launch {
                    try {
                        val rows = withContext(Dispatchers.Default) {
                            if (compare) measure(source) else sample(source)
                        }
                        if (source === current() && rows != null && lifecycle == TransferPrivacyRuntime.lifecycleRevision)
                            report = source to rows
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        report = null
                    } finally {
                        busy = false
                    }
                }
            }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { read(false) }, enabled = !busy, modifier = place) {
                Text(if (attempted) "Refresh engine statistics" else "Read engine statistics")
            }
            OutlinedButton(onClick = { read(true) }, enabled = !busy, modifier = place) {
                Text("Measure rates and peer errors")
            }
        }
        val shown = report
        val status = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        when {
            busy -> Text(if (interval) "Measuring across two engine samples…" else "Waiting for the next engine sample…", status)
            shown != null && shown.first === current() -> {
                val stillCurrent = {
                    report === shown && !busy && shown.first === current() &&
                        lifecycle == TransferPrivacyRuntime.lifecycleRevision
                }
                for (group in shown.second.groups) key(group.section) {
                    val label = when (group.section) {
                        Section.TOTALS -> "Copy engine totals"
                        Section.GAUGES -> "Copy current engine values"
                        Section.RATES -> "Copy rates and peer errors"
                        Section.CONNECTIONS -> "Copy connection and µTP counts"
                        Section.BLOCKS -> "Copy block traffic"
                    }
                    CopyableClientSettingValues(shown.first, group.lines, label, current = stillCurrent)
                }
                ShareEngineStatistics(shown.second, stillCurrent)
                OutlinedButton(onClick = { report = null; attempted = false },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Hide engine statistics") }
            }
            attempted -> Text("No current sample. Check that the engine is running and refresh.", status)
        }
    }
}

@Composable
private fun ShareEngineStatistics(report: Report, authorized: () -> Boolean) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val current by rememberUpdatedState(authorized)
    val policy = TransferPrivacyPolicyStore.revision
    val ticket = remember(report, policy) { RemoteCredentialLock.capture() }
    var reviewing by remember(report, policy) { mutableStateOf(false) }
    var writing by remember(report) { mutableStateOf(false) }
    var failed by remember(report) { mutableStateOf(false) }
    var shared by remember(report, policy) { mutableStateOf(false) }
    fun ready() = reviewing && current() && lifecycle.currentState == Lifecycle.State.RESUMED &&
        policy == TransferPrivacyPolicyStore.revision && RemoteCredentialLock.current(ticket)
    val touch = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { reviewing = true; failed = false; shared = false }, enabled = !writing, modifier = touch) {
        Text("Review sharing this sample…")
    }
    if (reviewing) ReviewableAlertDialog(
        onDismissRequest = { reviewing = false },
        title = { Text("Share engine statistics?") },
        text = { Text("The text file contains the displayed values across all Local transfers. " +
            "Activity and errors may be sensitive. The receiving app can keep a copy.") },
        confirmButton = {
            TextButton(onClick = {
                if (writing) return@TextButton
                if (!ready()) {
                    reviewing = false
                    failed = true
                    return@TextButton
                }
                writing = true
                scope.launch {
                    try {
                        val bytes = report.lines().joinToString("\n", postfix = "\n").toByteArray()
                        require(bytes.size in 1..8192)
                        OwnedDiagnosticShare.shareReviewed(context, "engine-statistics.txt", bytes,
                            "text/plain", "engine statistics", ::ready)
                        shared = true
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        failed = reviewing
                    } finally {
                        reviewing = false
                        writing = false
                    }
                }
            }, enabled = !writing, modifier = touch) { Text("Choose app for statistics") }
        },
        dismissButton = {
            TextButton(onClick = { reviewing = false }, modifier = touch) { Text("Cancel sharing") }
        })
    if (shared) Text("Opened sharing for this sample. Saving depends on the receiving app.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (failed) Text("Could not share this sample. Refresh and review it again.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
