package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import java.util.Locale

/** F08.11 wording: each kind of evidence on its own line; unknown is stated, never shown as zero. */
internal fun swarmHealthLines(facts: SwarmHealthFacts, current: Boolean, observedAtMillis: Long?): List<String> {
    val connected = facts.connectedPeers
    val seeds = facts.connectedSeeds
    val tracker = if (facts.trackerReportedSeeds == null && facts.trackerReportedLeechers == null)
        "Tracker-reported swarm: not reported."
    else "Tracker-reported swarm: ${facts.trackerReportedSeeds ?: "unknown"} seeds, " +
        "${facts.trackerReportedLeechers ?: "unknown"} leechers."
    return listOf(
        when {
            connected == null -> "Connected now: not reported."
            seeds == null -> "Connected now: $connected peers (seeds not reported)."
            else -> "Connected now: $connected peers, of which $seeds are seeds."
        },
        tracker,
        "Known peer addresses: " + (facts.knownPeerAddresses?.let {
            "$it, from trackers, DHT or peer exchange. Not all are reachable or connected."
        } ?: "not reported."),
        "Availability among connected peers: " + (facts.availabilityThousandths?.let {
            String.format(Locale.ROOT, "%.2f copies.", it / 1000.0)
        } ?: "not reported."),
        (if (current) "Source: " else "Last known, source: ") + facts.source +
            (observedAtMillis?.let { ", observed " + outcomeTime(it) + "." } ?: ", observation time unknown."))
}

@Composable
internal fun TransferSwarmHealthSection(detail: UnifiedTransferDetail, copyOwner: DetailCopyOwner? = null) {
    val facts = detail.observation?.swarm ?: return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Swarm health", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            val current = detail.readState == TransferDetailReadState.CURRENT
            val observedAt = detail.observedAtEpochMillis
            val lines = remember(facts, current, observedAt) { swarmHealthLines(facts, current, observedAt) }
            val owner = copyOwner.takeIf { current }
            SelectableDetailText(owner, lines) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            if (owner != null) {
                val exact = remember(lines) { lines.joinToString("\n") }
                CopyDetailValue(owner, "Copy swarm summary", exact)
            }
        }
    }
}
