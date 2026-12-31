package io.github.gamesbyian.chunks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.model.LocalPayloadTraffic
import io.github.gamesbyian.chunks.model.LocalPayloadTrafficHistory
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalPayloadTrafficSection(
    detail: UnifiedTransferDetail,
    counter: LocalPayloadTraffic,
    owner: DetailCopyOwner?
) = key(detail.key, counter.nativeGeneration) {
    var open by remember { mutableStateOf(false) }
    val target = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { open = !open }, modifier = target) {
        Text(if (open) tr("local_payload_traffic_section.close_payload_traffic_chart", "Close payload traffic chart") else tr("local_payload_traffic_section.chart_cumulative_payload_traffic",
            "Chart cumulative payload traffic"))
    }
    if (open) {
        val history = remember { LocalPayloadTrafficHistory() }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var foreground by remember(lifecycle) { mutableStateOf(lifecycle.currentState == Lifecycle.State.RESUMED) }
        var samples by remember { mutableStateOf(emptyList<LocalPayloadTrafficHistory.Sample>()) }
        DisposableEffect(lifecycle) {
            val listener = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) foreground = true
                if (event == Lifecycle.Event.ON_PAUSE) { foreground = false; history.interrupt() }
            }
            lifecycle.addObserver(listener)
            onDispose { lifecycle.removeObserver(listener) }
        }
        val stamp = detail.observedAtEpochMillis
        val current = detail.readState == TransferDetailReadState.CURRENT
        LaunchedEffect(stamp, current, foreground) {
            if (!current || !foreground || stamp == null) history.interrupt()
            else if (history.observe(stamp, counter)) samples = history.snapshot()
        }
        val displayed = samples
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("local_payload_traffic_section.cumulative_payload_traffic", "Cumulative payload traffic"), style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { heading() })
                Text(tr("local_payload_traffic_section.local_engine_counters_can_carry_over_from",
                    "Local engine counters can carry over from resume data. They count network payload and may omit web seed traffic. " +
                    "Verified on-disk bytes and current speeds are shown separately."),
                    style = MaterialTheme.typography.bodySmall)
                if (!current || !foreground) Text(tr("local_payload_traffic_section.waiting_for_a_current_read",
                    "Waiting for a current read."))
                val latest = displayed.lastOrNull()
                if (latest == null) Text(tr("local_payload_traffic_section.waiting_for_the_first_counter_sample",
                    "Waiting for the first counter sample."))
                else {
                    val lines = remember(latest) {
                        listOf(
                            tr("local_payload_traffic_section.observed", "Observed {outcomeTime}", outcomeTime(latest.at)),
                            tr("local_payload_traffic_section.downloaded_bytes",
                                "Downloaded {downloaded} ({downloaded2} bytes)",
                                Units.bytes(latest.downloaded), latest.downloaded),
                            tr("local_payload_traffic_section.uploaded_bytes",
                                "Uploaded {uploaded} ({uploaded2} bytes)",
                                Units.bytes(latest.uploaded), latest.uploaded)
                        )
                    }
                    val copyOwner = owner.takeIf { current && foreground }
                    SelectableDetailText(copyOwner, latest) { Column { lines.forEach { Text(it) } } }
                    if (copyOwner != null) {
                        val exact = remember(lines) { lines.joinToString("\n") }
                        CopyDetailValue(copyOwner, tr("local_payload_traffic_section.copy_payload_counters", "Copy payload counters"), exact)
                    }
                }
                if (displayed.size >= 2) {
                    val summary = remember(displayed) {
                        val gaps = (1 until displayed.size).count { displayed[it].gap }
                        val resets = displayed.count { it.reset }
                        val typical = history.typicalIntervalMillis?.let { tr("local_payload_traffic_section.about_every_s",
                            " About every {value} s.",
                            it / 1_000) }.orEmpty()
                        tr("local_payload_traffic_section.samples_observation_gaps_counter_drops",
                            "{displayedCount} samples.{typical} {gaps} observation gaps, {resets} counter drops.",
                            displayed.size, typical, gaps, resets)
                    }
                    LocalPayloadTrafficChart(displayed, summary)
                    Text(summary)
                    Text(tr("local_payload_traffic_section.solid_line_downloaded_dashed_line_uploaded_shading",
                        "Solid line: downloaded. Dashed line: uploaded. Shading: gap. A counter drop starts a new line."),
                        style = MaterialTheme.typography.bodySmall)
                }
                if (history.clockChanged) Text(tr("local_payload_traffic_section.the_device_time_moved_backward_a_new",
                    "The device time moved backward. A new chart began at the next observed time."))
                Text(tr("local_payload_traffic_section.this_chart_keeps_up_to_60_samples",
                    "This chart keeps up to 60 samples from the last 10 minutes while Details is open."),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun LocalPayloadTrafficChart(samples: List<LocalPayloadTrafficHistory.Sample>, summary: String) {
    val down = ColourRole.RATE_DOWN.or(ChunksColors.PurpleLight)
    val up = ColourRole.RATE_UP.or(ChunksColors.Green)
    val gap = MaterialTheme.colorScheme.surfaceVariant
    val start = samples.first().at
    val span = (samples.last().at - start).coerceAtLeast(1L)
    val peak = remember(samples) { samples.maxOf { maxOf(it.downloaded, it.uploaded) }.coerceAtLeast(1L) }
    val dashed = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) }
    Canvas(Modifier.fillMaxWidth().height(96.dp).semantics { contentDescription = tr("local_payload_traffic_section.payload_traffic_chart",
        "Payload traffic chart. {summary}",
        summary) }) {
        fun x(at: Long) = ((at - start).toDouble() / span * size.width).toFloat()
        fun y(value: Long) = size.height - (value.toDouble() / peak * size.height).toFloat()
        for (index in 1 until samples.size) {
            val before = samples[index - 1]
            val after = samples[index]
            val left = x(before.at)
            val right = x(after.at)
            if (after.gap) drawRect(gap, Offset(left, 0f), Size(right - left, size.height))
            if (!after.gap && !after.reset) {
                drawLine(down, Offset(left, y(before.downloaded)), Offset(right, y(after.downloaded)), strokeWidth = 4f)
                drawLine(up, Offset(left, y(before.uploaded)), Offset(right, y(after.uploaded)),
                    strokeWidth = 3f, pathEffect = dashed)
            }
        }
    }
}
