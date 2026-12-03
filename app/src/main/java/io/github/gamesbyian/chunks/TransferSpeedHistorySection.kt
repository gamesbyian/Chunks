package io.github.gamesbyian.chunks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SpeedSample
import io.github.gamesbyian.chunks.model.SpeedSummary
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.TransferSpeedHistories
import io.github.gamesbyian.chunks.model.TransferSpeedHistory
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.Units

private fun rate(value: Long?) = value?.let { Units.bytes(it) + "/s" } ?: "not reported"

private fun duration(millis: Long): String {
    val seconds = millis / 1_000
    return when {
        seconds < 60 -> "${seconds}s"
        seconds < 3_600 -> "${seconds / 60} min" + if (seconds % 60 != 0L) " ${seconds % 60}s" else ""
        else -> "${seconds / 3_600} h ${seconds % 3_600 / 60} min"
    }
}

/** Plain-language lines; the same text is the chart's accessible description. */
internal fun speedHistoryLines(summary: SpeedSummary): List<String> {
    if (summary.samples < 2) return listOf("Collecting samples: ${summary.samples} so far.")
    val lines = mutableListOf(
        "${summary.samples} samples over ${duration(summary.spanMillis)}, about every " +
            duration(requireNotNull(summary.typicalIntervalMillis)) + ".",
        "Download: average ${rate(summary.downloadAverage)}, peak ${rate(summary.downloadPeak)}.",
        "Upload: average ${rate(summary.uploadAverage)}, peak ${rate(summary.uploadPeak)}.")
    if (summary.gaps > 0) lines += (if (summary.gaps == 1) "1 gap" else "${summary.gaps} gaps") +
        " without a current read. Nothing is drawn there, and it is not counted as zero."
    val unreported = maxOf(summary.unreportedDownload, summary.unreportedUpload)
    if (unreported > 0) lines += "$unreported samples had a rate the client did not report; they are left out."
    return lines
}

/**
 * F08.10: optional speed history for the exact transfer in canonical Details. Sampled only from current reads
 * while Chunks runs; no I/O and no command.
 */
@Composable
internal fun TransferSpeedHistorySection(detail: UnifiedTransferDetail) {
    var revision by remember(detail.key) { mutableIntStateOf(0) }
    LaunchedEffect(detail.key, detail.observedAtEpochMillis, detail.readState) {
        if (TransferSpeedHistories.record(detail)) revision++
    }
    val samples = remember(detail.key, revision) { TransferSpeedHistories.of(detail.key).snapshot() }
    val summary = TransferSpeedHistory.summarize(samples)
    val lines = speedHistoryLines(summary)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Speed history", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text("Rates reported by the client, sampled from current reads while Chunks is open. Not a full history.",
                style = MaterialTheme.typography.bodySmall)
            if (detail.readState != TransferDetailReadState.CURRENT)
                Text("No sample now: ${detail.readState.explanation}", style = MaterialTheme.typography.bodySmall)
            if (summary.samples >= 2) {
                val down = MaterialTheme.colorScheme.primary
                val up = MaterialTheme.colorScheme.tertiary
                val gap = MaterialTheme.colorScheme.surfaceVariant
                Canvas(Modifier.fillMaxWidth().height(96.dp).testTag("transfer-speed-history-chart")
                    .semantics { contentDescription = "Speed history chart. " + lines.joinToString(" ") }) {
                    drawSpeedHistory(samples, down, up, gap)
                }
                Text("Solid line: download. Dashed line: upload. Shaded: gap.", style = MaterialTheme.typography.bodySmall)
            }
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

private fun DrawScope.drawSpeedHistory(samples: List<SpeedSample>, down: Color, up: Color, gapColor: Color) {
    val start = samples.first().atEpochMillis
    val span = (samples.last().atEpochMillis - start).coerceAtLeast(1)
    val peak = samples.maxOf { maxOf(it.downloadBytesPerSecond ?: 0, it.uploadBytesPerSecond ?: 0) }.coerceAtLeast(1)
    fun x(sample: SpeedSample) = (sample.atEpochMillis - start).toFloat() / span * size.width
    fun y(value: Long) = size.height - value.toFloat() / peak * (size.height - 4f) - 2f
    val gaps = TransferSpeedHistory.gapStarts(samples).toSet()
    gaps.forEach { i ->
        val left = x(samples[i - 1])
        drawRect(gapColor, Offset(left, 0f), Size(x(samples[i]) - left, size.height))
    }
    val dashed = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
    for (i in 1 until samples.size) {
        if (i in gaps) continue
        val a = samples[i - 1]
        val b = samples[i]
        val d0 = a.downloadBytesPerSecond
        val d1 = b.downloadBytesPerSecond
        if (d0 != null && d1 != null) drawLine(down, Offset(x(a), y(d0)), Offset(x(b), y(d1)), strokeWidth = 4f)
        val u0 = a.uploadBytesPerSecond
        val u1 = b.uploadBytesPerSecond
        if (u0 != null && u1 != null)
            drawLine(up, Offset(x(a), y(u0)), Offset(x(b), y(u1)), strokeWidth = 3f, pathEffect = dashed)
    }
}
