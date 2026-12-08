package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only fixed state labels and timestamps can enter either the copied text or the document. */
internal fun reviewedChangeReport(changes: List<ObservedChange>, saved: Boolean, dropped: Int): String? {
    if (changes.size !in 1..TransferChangeRecord.MAX_CHANGES || dropped < 0 ||
        changes.any { it.atEpochMillis < 0 || it.text !in TransferChangeRecord.changeLabels }) return null
    return buildList {
        add("Changes seen by Chunks")
        add(if (saved) "Saved observations on this device." else "Observations from this app session.")
        add("Times are in UTC. Changes between reads may be missed, and their cause is unknown.")
        changes.asReversed().forEach { add("${Instant.ofEpochMilli(it.atEpochMillis)} · ${it.text}") }
        if (dropped > 0) add("$dropped older observations are no longer kept.")
    }.joinToString("\n")
}

@Composable
internal fun ReviewedTransferChangeReport(
    report: String,
    owner: DetailCopyOwner,
    historyGeneration: String?,
    historyCurrent: () -> Boolean
) = key(owner.generation, historyGeneration, report) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentOwner by rememberUpdatedState(owner)
    val currentHistory by rememberUpdatedState(historyCurrent)
    var reviewing by remember { mutableStateOf(false) }
    var reviewVersion by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val target = Modifier.heightIn(min = 48.dp)
    fun allowed() = lifecycle.currentState == Lifecycle.State.RESUMED && currentOwner.current() && currentHistory()
    fun close() {
        reviewing = false
        reviewVersion++
        notice = null
    }

    if (!reviewing) {
        OutlinedButton(onClick = { if (allowed()) reviewing = true }, modifier = target) {
            Text("Review change report…")
        }
    } else {
        BackHandler(onBack = ::close)
        val reviewedVersion = reviewVersion
        val clipboard = rememberInformationClipboard(report to reviewedVersion, sensitive = true) {
            reviewing && reviewVersion == reviewedVersion && allowed()
        }
        Text("This report contains observed states and times. Names, identifiers, paths and client details are omitted.",
            style = MaterialTheme.typography.bodySmall)
        SelectableInformation(clipboard) { Text(report, style = MaterialTheme.typography.bodyMedium) }
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = cell.heightIn(min = 48.dp)) {
                Text("Copy change report")
            }
            OutlinedButton(onClick = {
                if (!allowed() || pending) return@OutlinedButton
                pending = true
                notice = null
                scope.launch {
                    var prepared: OwnedDiagnosticExportProvider.PreparedExport? = null
                    try {
                        withContext(Dispatchers.IO) {
                            prepared = OwnedDiagnosticExportProvider.prepare(context, "transfer-changes.txt",
                                report.toByteArray(Charsets.UTF_8))
                        }
                        if (!reviewing || reviewVersion != reviewedVersion || !allowed()) return@launch
                        val export = requireNotNull(prepared)
                        OwnedDiagnosticShare.openChooser(context, export.uri, "text/plain", "observed changes")
                        export.handoff()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (reviewing && reviewVersion == reviewedVersion)
                            notice = "The change report could not be shared."
                    } finally {
                        prepared?.let { export ->
                            withContext(NonCancellable + Dispatchers.IO) {
                                try { export.close() } catch (_: IOException) {
                                    android.util.Log.w("ChunksChangeReport", "Pending export cleanup could not be confirmed")
                                }
                            }
                        }
                        pending = false
                    }
                }
            }, enabled = !pending, modifier = cell.heightIn(min = 48.dp)) { Text("Share change report") }
        }
        OutlinedButton(onClick = ::close, modifier = target) { Text("Close change report") }
        notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}
