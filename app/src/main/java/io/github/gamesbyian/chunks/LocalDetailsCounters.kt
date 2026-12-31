package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferCounters
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O221 transfer statistics in canonical Local Details: the native engine's own byte counters for one
 * transfer, read on request (expanded or Refresh only, never polled), off the main thread. Values are
 * selectable text so they can be copied; nothing here names a peer, address or tracker.
 */
@Composable
internal fun LocalDetailsCounters(expected: UnifiedTransferObservation, engine: () -> LocalDetailsPort?,
                                  copyOwner: DetailCopyOwner?) {
    val infoHash = expected.key.infoHash
    val startOpen = startsOpen()
    var expanded by rememberSaveable(infoHash) { mutableStateOf(startOpen) }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    var view by remember(infoHash, expanded, refresh) { mutableStateOf<LocalTransferCounters?>(null) }
    LaunchedEffect(infoHash, expanded, refresh) {
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try { engine()?.readForDetails(infoHash, expected) { transferCounters(infoHash) } }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    PartDisclosure(tr("common.transfer_statistics", "Transfer statistics"), expanded, tr("local_details_counters.transfer_statistics", "Transfer statistics…"), tr("local_details_counters.hide_transfer_statistics",
        "Hide transfer statistics"), ChunksSemantics.DETAILS_LOCAL_COUNTERS) { expanded = !expanded }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val lines = remember(view) { localCounterLines(view) }
        SelectableDetailText(copyOwner, lines) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (line in lines) CounterLine(line)
            }
        }
        val observation = view
        if (copyOwner != null && observation != null) {
            val exact = remember(observation) { exactTransferStatistics(observation) }
            CopyDetailValue(copyOwner, tr("common.copy_exact_transfer_statistics", "Copy exact transfer statistics"), exact)
        }
        OutlinedButton(onClick = { refresh++ },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_COUNTERS_REFRESH)
        ) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_details_counters.refresh_statistics", "Refresh statistics")) }
    }
}

private val PAYLOAD_RATIO: String get() = tr("local_details_counters.all_time_payload_ratio", "All-time payload ratio · ")

internal data class LocalCounterLine(val text: String, val ratio: RatioHighlight? = null) {
    data class RatioHighlight(val end: Int, val reached: Boolean)
}

/** Keep the ratio sentence selectable as one text with a badge just behind its label and value. */
@Composable
private fun CounterLine(line: LocalCounterLine) {
    val ratio = line.ratio
    if (ratio == null) {
        Text(line.text, style = MaterialTheme.typography.bodySmall)
        return
    }
    var text by remember(line) { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
    val badge = Modifier.padding(vertical = 2.dp).drawBehind {
        val laid = text ?: return@drawBehind
        val ground = RatioDisplay.ground(ratio.reached)
        val lastRow = laid.getLineForOffset(ratio.end)
        for (row in 0..lastRow) {
            val left = laid.getLineLeft(row)
            val right = if (row == lastRow) laid.getHorizontalPosition(ratio.end, true) else laid.getLineRight(row)
            val out = 4.dp.toPx()
            val box = androidx.compose.ui.geometry.Size(right - left + 2 * out, laid.getLineBottom(row) - laid.getLineTop(row) + 2.dp.toPx())
            translate(left - out, laid.getLineTop(row) - 1.dp.toPx()) {
                drawOutline(RatioBadgeShape.createOutline(box, layoutDirection, this), ground)
            }
        }
    }
    Text(line.text, badge, style = MaterialTheme.typography.bodySmall, onTextLayout = { text = it })
}

internal fun localCounterLines(view: LocalTransferCounters?): List<LocalCounterLine> {
    if (view == null) return listOf(LocalCounterLine(tr("local_details_counters.statistics_could_not_be_read_the_local",
        "Statistics could not be read. The local engine may not be running.")))
    return listOf(
        LocalCounterLine(tr("local_details_counters.since_this_transfer_last_started_received_file",
            "Since this transfer last started: received {sinceReceived} ({sincePayloadReceived} file data, {sinceReceivedOverhead} " +
            "protocol overhead); sent {sinceSent} ({sincePayloadSent} file data, {sinceSentOverhead} protocol overhead).",
            Units.bytes(view.sinceReceived), Units.bytes(view.sincePayloadReceived), Units.bytes(view.sinceReceivedOverhead), Units.bytes(view.sinceSent), Units.bytes(view.sincePayloadSent), Units.bytes(view.sinceSentOverhead))),
        LocalCounterLine(tr("local_details_counters.discarded_after_failing_a_piece_check_received",
            "Discarded after failing a piece check: {failedBytes}. Received again after already arriving: {redundantBytes}.",
            Units.bytes(view.failedBytes), Units.bytes(view.redundantBytes))),
        LocalCounterLine(tr("local_details_counters.all_time_file_data_received_sent_the",
            "All time file data: received {allTimePayloadReceived}, sent {allTimePayloadSent} (the engine adds to these about once a " +
            "second).",
            Units.bytes(view.allTimePayloadReceived), Units.bytes(view.allTimePayloadSent))),
        localTrafficRatio(view.allTimePayloadSent, view.allTimePayloadReceived),
        LocalCounterLine(tr("local_details_counters.active_time_time_with_selected_files_complete",
            "Active time · {nativeElapsed}. Time with selected files complete · {nativeElapsed2}. Time seeding all files · " +
            "{nativeElapsed3}. These times overlap and exclude pauses.",
            nativeElapsed(view.activeSeconds), nativeElapsed(view.finishedSeconds), nativeElapsed(view.seedingSeconds))),
        LocalCounterLine(tr("local_details_counters.these_are_this_devices_own_counts_of",
            "These are this device's own counts of traffic with peers. Tracker and DHT traffic and other apps are not included, and " +
            "the counts since the last start reset when the transfer stops or the engine restarts."))
    )
}

private fun nativeElapsed(seconds: Long?): String = when {
    seconds == null || seconds < 0 -> tr("local_details_counters.unavailable", "unavailable")
    seconds < 60 -> "$seconds s"
    seconds < 3600 -> tr("local_details_counters.min_s", "{seconds} min {seconds2} s", seconds / 60, seconds % 60)
    else -> tr("local_details_counters.h_min_s", "{seconds} h {seconds2} min {seconds3} s", seconds / 3600, seconds / 60 % 60, seconds % 60)
}

internal fun localTrafficRatio(sent: Long, received: Long): LocalCounterLine {
    if (received == 0L) return LocalCounterLine(tr("local_details_counters.all_time_payload_ratio_unavailable_because_no",
        "All-time payload ratio unavailable because no download traffic was recorded."))
    val ratio = sent.toBigDecimal().divide(received.toBigDecimal(), 3, java.math.RoundingMode.HALF_UP)
    val label = if (sent > 0 && ratio.signum() == 0) tr("local_details_counters.less_than_0_001", "less than 0.001") else ratio.toPlainString()
    return LocalCounterLine(tr("local_details_counters.sent_per_byte_received_local_file_recovery",
        "{payloadRATIO}{label} sent per byte received. Local file recovery adds no network traffic.",
        PAYLOAD_RATIO, label),
        LocalCounterLine.RatioHighlight(PAYLOAD_RATIO.length + label.length, ratio >= java.math.BigDecimal.ONE))
}

internal fun exactTransferStatistics(sample: LocalTransferCounters): String = with(sample) {
    fun seconds(value: Long?) = value?.takeIf { it >= 0 }?.let { tr("common.seconds", "{value} seconds", it) } ?: tr("local_details_counters.unavailable", "unavailable")
    listOf(
        tr("local_details_counters.since_last_start_received_bytes_payload_bytes",
            "Since last start · received {sinceReceived} bytes · payload {sincePayloadReceived} bytes · overhead " +
            "{sinceReceivedOverhead} bytes",
            sinceReceived, sincePayloadReceived, sinceReceivedOverhead),
        tr("local_details_counters.since_last_start_sent_bytes_payload_bytes",
            "Since last start · sent {sinceSent} bytes · payload {sincePayloadSent} bytes · overhead {sinceSentOverhead} bytes",
            sinceSent, sincePayloadSent, sinceSentOverhead),
        tr("local_details_counters.failed_piece_checks_bytes", "Failed piece checks · {failedBytes} bytes", failedBytes),
        tr("local_details_counters.redundant_data_bytes", "Redundant data · {redundantBytes} bytes", redundantBytes),
        tr("local_details_counters.all_time_payload_received_bytes",
            "All-time payload received · {allTimePayloadReceived} bytes",
            allTimePayloadReceived),
        tr("local_details_counters.all_time_payload_sent_bytes", "All-time payload sent · {allTimePayloadSent} bytes", allTimePayloadSent),
        "Active · ${seconds(activeSeconds)}",
        tr("local_details_counters.selected_files_complete", "Selected files complete · {finishedSeconds}", seconds(finishedSeconds)),
        "Seeding · ${seconds(seedingSeconds)}"
    ).joinToString("\n")
}
