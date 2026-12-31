package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.shareReviewedPrivateDocument
import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.tr

/** Only fixed state labels and timestamps can enter either the copied text or the document. */
internal fun reviewedChangeReport(changes: List<ObservedChange>, saved: Boolean, dropped: Int): String? {
    if (changes.size !in 1..TransferChangeRecord.MAX_CHANGES || dropped < 0 ||
        changes.any { it.atEpochMillis < 0 || it.text !in TransferChangeRecord.changeLabels }) return null
    return buildList {
        add(tr("reviewed_transfer_change_report.changes_seen_by_chunks", "Changes seen by Chunks"))
        add(if (saved) tr("reviewed_transfer_change_report.saved_observations_on_this_device", "Saved observations on this device.") else tr("reviewed_transfer_change_report.observations_from_this_app_session",
            "Observations from this app session."))
        add(tr("reviewed_transfer_change_report.times_are_in_utc_changes_between_reads",
            "Times are in UTC. Changes between reads may be missed, and their cause is unknown."))
        changes.asReversed().forEach { add("${Instant.ofEpochMilli(it.atEpochMillis)} · ${it.shown}") }
        if (dropped > 0) add(tr("reviewed_transfer_change_report.older_observations_are_no_longer_kept",
            "{dropped} older observations are no longer kept.",
            dropped))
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
            Text(tr("reviewed_transfer_change_report.review_change_report", "Review change report…"))
        }
    } else {
        PartBackHandler(onBack = ::close)
        val reviewedVersion = reviewVersion
        val clipboard = rememberInformationClipboard(report to reviewedVersion, sensitive = true) {
            reviewing && reviewVersion == reviewedVersion && allowed()
        }
        Text(tr("reviewed_transfer_change_report.this_report_contains_observed_states_and_times",
            "This report contains observed states and times. Names, identifiers, paths and client details are omitted."),
            style = MaterialTheme.typography.bodySmall)
        SelectableInformation(clipboard) { Text(report, style = MaterialTheme.typography.bodyMedium) }
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = cell.heightIn(min = 48.dp)) {
                Text(tr("reviewed_transfer_change_report.copy_change_report", "Copy change report"))
            }
            OutlinedButton(onClick = {
                if (!allowed() || pending) return@OutlinedButton
                pending = true
                notice = null
                scope.launch {
                    try {
                        shareReviewedPrivateDocument(
                            context, "transfer-changes.txt", { report.toByteArray(Charsets.UTF_8) },
                            reviewStillCurrent = { true },
                            mayHandoff = { reviewing && reviewVersion == reviewedVersion && allowed() }
                        ) { uri -> OwnedDiagnosticShare.openChooser(context, uri, "text/plain", tr("reviewed_transfer_change_report.observed_changes",
                            "observed changes")) }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (reviewing && reviewVersion == reviewedVersion)
                            notice = tr("reviewed_transfer_change_report.the_change_report_could_not_be_shared",
                                "The change report could not be shared.")
                    } finally {
                        pending = false
                    }
                }
            }, enabled = !pending, modifier = cell.heightIn(min = 48.dp)) { Text(tr("reviewed_transfer_change_report.share_change_report",
                "Share change report")) }
        }
        OutlinedButton(onClick = ::close, modifier = target) { Text(tr("reviewed_transfer_change_report.close_change_report",
            "Close change report")) }
        notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}
