package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SlowDownloadDiagnosis
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import kotlinx.coroutines.delay

private sealed interface DiagnosisRun {
    data object Idle : DiagnosisRun
    data class Watching(val token: Int, val samples: List<SlowDownloadDiagnosis.Sample>) : DiagnosisRun
    data class Done(val findings: List<SlowDownloadDiagnosis.Finding>) : DiagnosisRun
    data object Cancelled : DiagnosisRun
    data class TimedOut(val reads: Int) : DiagnosisRun
}

/** One line per finding; the stage, evidence kind and safe next action are all in the text, not only in styling. */
internal fun diagnosisLines(findings: List<SlowDownloadDiagnosis.Finding>): List<String> = findings.map { finding ->
    "${finding.stage.label} (${finding.evidence.label.lowercase()}): ${finding.text}" +
        (finding.nextAction?.let { " Next: $it" } ?: "")
}

/**
 * F08.12: user-started, cancellable "Diagnose slow download" for the exact transfer in canonical Details. It
 * watches the CURRENT reads Details already receives and sends no request, write or external test of its own.
 */
@Composable
internal fun SlowDownloadDiagnosisSection(detail: UnifiedTransferDetail) {
    var run by remember(detail.key) { mutableStateOf<DiagnosisRun>(DiagnosisRun.Idle) }
    var nextToken by remember(detail.key) { mutableStateOf(0) }
    val watching = run as? DiagnosisRun.Watching

    // Each newer current read is one watched sample; enough of them, over enough time, ends the watch.
    LaunchedEffect(detail.key, detail.observedAtEpochMillis, detail.readState, watching?.token) {
        val current = run as? DiagnosisRun.Watching ?: return@LaunchedEffect
        val samples = SlowDownloadDiagnosis.watch(current.samples, SlowDownloadDiagnosis.sample(detail))
        run = if (SlowDownloadDiagnosis.enoughWatched(samples)) DiagnosisRun.Done(SlowDownloadDiagnosis.diagnose(detail, samples))
            else current.copy(samples = samples)
    }
    if (watching != null) LaunchedEffect(detail.key, watching.token) {
        delay(SlowDownloadDiagnosis.TIMEOUT_MILLIS)
        val still = run as? DiagnosisRun.Watching
        if (still?.token == watching.token) run = DiagnosisRun.TimedOut(still.samples.size)
    }

    val current = detail.readState == TransferDetailReadState.CURRENT
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Diagnose slow download", style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            Text("Watches this transfer's current reads for at least ${SlowDownloadDiagnosis.MIN_SPAN_MILLIS / 1000}s. " +
                "It sends no extra request and changes nothing.", style = MaterialTheme.typography.bodySmall)
            val status: List<String> = when (val state = run) {
                DiagnosisRun.Idle -> emptyList()
                is DiagnosisRun.Watching -> {
                    val span = if (state.samples.size < 2) 0
                        else (state.samples.last().atEpochMillis - state.samples.first().atEpochMillis) / 1000
                    listOf("Watching current reads: ${state.samples.size} so far, ${span}s watched.")
                }
                is DiagnosisRun.Done -> diagnosisLines(state.findings) +
                    "Tested: read from the client now. Inferred: a likely cause, not proven. Unknown: not reported."
                DiagnosisRun.Cancelled -> listOf("Check cancelled. Nothing was changed.")
                is DiagnosisRun.TimedOut -> listOf("Stopped after ${SlowDownloadDiagnosis.TIMEOUT_MILLIS / 60_000} min: " +
                    "only ${state.reads} current reads arrived, so the check could not finish. Nothing was changed.")
            }
            if (status.isNotEmpty()) Column(Modifier.testTag("slow-download-diagnosis-status")
                .semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                status.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
            if (watching != null) OutlinedButton(onClick = { run = DiagnosisRun.Cancelled },
                modifier = Modifier.heightIn(min = 48.dp).testTag("slow-download-diagnosis-cancel")) { Text("Cancel check") }
            else {
                OutlinedButton(enabled = current, modifier = Modifier.heightIn(min = 48.dp).testTag("slow-download-diagnosis-start"),
                    onClick = {
                    val observation = detail.observation
                    val first = SlowDownloadDiagnosis.sample(detail)
                    run = if (observation != null && first != null && SlowDownloadDiagnosis.conclusiveNow(observation))
                        DiagnosisRun.Done(SlowDownloadDiagnosis.diagnose(detail, listOf(first)))
                    else DiagnosisRun.Watching(++nextToken, listOfNotNull(first))
                }) { Text(if (run == DiagnosisRun.Idle) "Diagnose" else "Diagnose again") }
                if (!current) Text("Needs a current read: ${detail.readState.explanation}",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
