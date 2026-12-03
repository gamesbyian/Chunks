package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import io.github.gamesbyian.chunks.model.TransferChangeRecords
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail

/** Plain-language lines, newest change first. [time] formats an epoch time for display. */
internal fun changeRecordLines(snapshot: TransferChangeRecord.Snapshot, time: (Long) -> String = ::outcomeTime): List<String> {
    val since = snapshot.firstSeenAt ?: return listOf("No current read yet, so nothing has been watched.")
    if (snapshot.changes.isEmpty()) return listOf("No change seen since ${time(since)}.")
    return snapshot.changes.asReversed().map { "${time(it.atEpochMillis)}: ${it.text}." } +
        (if (snapshot.dropped > 0) listOf("${snapshot.dropped} older changes are no longer kept.") else emptyList()) +
        "Watching since ${time(since)}."
}

/**
 * F08.13: optional change record for the exact transfer in canonical Details, from current reads only while
 * Chunks runs. No I/O and no command.
 */
@Composable
internal fun TransferChangeRecordSection(detail: UnifiedTransferDetail) {
    var revision by remember(detail.key) { mutableIntStateOf(0) }
    LaunchedEffect(detail.key, detail.observedAtEpochMillis, detail.readState) {
        if (TransferChangeRecords.record(detail)) revision++
    }
    val snapshot = remember(detail.key, revision) { TransferChangeRecords.of(detail.key).snapshot() }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Changes seen", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text("State changes Chunks saw between its own reads while open. Not proof of who or what made a " +
                "change, and a change undone between two reads is not seen.", style = MaterialTheme.typography.bodySmall)
            changeRecordLines(snapshot).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
