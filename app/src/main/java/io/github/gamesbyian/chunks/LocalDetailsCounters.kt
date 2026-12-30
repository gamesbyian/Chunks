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
    PartDisclosure("Transfer statistics", expanded, "Transfer statistics…", "Hide transfer statistics", ChunksSemantics.DETAILS_LOCAL_COUNTERS) { expanded = !expanded }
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
            CopyDetailValue(copyOwner, "Copy exact transfer statistics", exact)
        }
        OutlinedButton(onClick = { refresh++ },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_COUNTERS_REFRESH)
        ) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh statistics") }
    }
}

private const val PAYLOAD_RATIO = "All-time payload ratio · "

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
    if (view == null) return listOf(LocalCounterLine("Statistics could not be read. The local engine may not be running."))
    return listOf(
        LocalCounterLine("Since this transfer last started: received ${Units.bytes(view.sinceReceived)} " +
            "(${Units.bytes(view.sincePayloadReceived)} file data, ${Units.bytes(view.sinceReceivedOverhead)} protocol overhead); " +
            "sent ${Units.bytes(view.sinceSent)} (${Units.bytes(view.sincePayloadSent)} file data, " +
            "${Units.bytes(view.sinceSentOverhead)} protocol overhead)."),
        LocalCounterLine("Discarded after failing a piece check: ${Units.bytes(view.failedBytes)}. " +
            "Received again after already arriving: ${Units.bytes(view.redundantBytes)}."),
        LocalCounterLine("All time file data: received ${Units.bytes(view.allTimePayloadReceived)}, sent ${Units.bytes(view.allTimePayloadSent)} " +
            "(the engine adds to these about once a second)."),
        localTrafficRatio(view.allTimePayloadSent, view.allTimePayloadReceived),
        LocalCounterLine("Active time · ${nativeElapsed(view.activeSeconds)}. " +
            "Time with selected files complete · ${nativeElapsed(view.finishedSeconds)}. " +
            "Time seeding all files · ${nativeElapsed(view.seedingSeconds)}. " +
            "These times overlap and exclude pauses."),
        LocalCounterLine("These are this device's own counts of traffic with peers. Tracker and DHT traffic and other apps " +
            "are not included, and the counts since the last start reset when the transfer stops or the engine restarts.")
    )
}

private fun nativeElapsed(seconds: Long?): String = when {
    seconds == null || seconds < 0 -> "unavailable"
    seconds < 60 -> "$seconds s"
    seconds < 3600 -> "${seconds / 60} min ${seconds % 60} s"
    else -> "${seconds / 3600} h ${seconds / 60 % 60} min ${seconds % 60} s"
}

internal fun localTrafficRatio(sent: Long, received: Long): LocalCounterLine {
    if (received == 0L) return LocalCounterLine("All-time payload ratio unavailable because no download traffic was recorded.")
    val ratio = sent.toBigDecimal().divide(received.toBigDecimal(), 3, java.math.RoundingMode.HALF_UP)
    val label = if (sent > 0 && ratio.signum() == 0) "less than 0.001" else ratio.toPlainString()
    return LocalCounterLine("$PAYLOAD_RATIO$label sent per byte received. Local file recovery adds no network traffic.",
        LocalCounterLine.RatioHighlight(PAYLOAD_RATIO.length + label.length, ratio >= java.math.BigDecimal.ONE))
}

internal fun exactTransferStatistics(sample: LocalTransferCounters): String = with(sample) {
    fun seconds(value: Long?) = value?.takeIf { it >= 0 }?.let { "$it seconds" } ?: "unavailable"
    listOf(
        "Since last start · received $sinceReceived bytes · payload $sincePayloadReceived bytes · overhead $sinceReceivedOverhead bytes",
        "Since last start · sent $sinceSent bytes · payload $sincePayloadSent bytes · overhead $sinceSentOverhead bytes",
        "Failed piece checks · $failedBytes bytes",
        "Redundant data · $redundantBytes bytes",
        "All-time payload received · $allTimePayloadReceived bytes",
        "All-time payload sent · $allTimePayloadSent bytes",
        "Active · ${seconds(activeSeconds)}",
        "Selected files complete · ${seconds(finishedSeconds)}",
        "Seeding · ${seconds(seedingSeconds)}"
    ).joinToString("\n")
}
