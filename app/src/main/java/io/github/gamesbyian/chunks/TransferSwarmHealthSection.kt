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
import io.github.gamesbyian.chunks.l10n.tr

/** F08.11 wording: each kind of evidence on its own line; unknown is stated, never shown as zero. */
internal fun swarmHealthLines(facts: SwarmHealthFacts, current: Boolean, observedAtMillis: Long?): List<String> {
    val connected = facts.connectedPeers
    val seeds = facts.connectedSeeds
    val tracker = if (facts.trackerReportedSeeds == null && facts.trackerReportedLeechers == null)
        tr("transfer_swarm_health_section.tracker_reported_swarm_not_reported", "Tracker-reported swarm: not reported.")
    else tr("transfer_swarm_health_section.tracker_reported_swarm_seeds_leechers",
        "Tracker-reported swarm: {trackerReportedSeeds} seeds, {trackerReportedLeechers} leechers.",
        facts.trackerReportedSeeds ?: tr("common.unknown", "unknown"), facts.trackerReportedLeechers ?: tr("common.unknown", "unknown"))
    return listOf(
        when {
            connected == null -> tr("transfer_swarm_health_section.connected_now_not_reported", "Connected now: not reported.")
            seeds == null -> tr("transfer_swarm_health_section.connected_now_peers_seeds_not_reported",
                "Connected now: {connected} peers (seeds not reported).",
                connected)
            else -> tr("transfer_swarm_health_section.connected_now_peers_of_which_are_seeds",
                "Connected now: {connected} peers, of which {seeds} are seeds.",
                connected, seeds)
        },
        tracker,
        tr("transfer_swarm_health_section.known_peer_addresses",
            "Known peer addresses: {knownPeerAddresses}",
            (facts.knownPeerAddresses?.let {
            tr("transfer_swarm_health_section.from_trackers_dht_or_peer_exchange_not",
                "{value}, from trackers, DHT or peer exchange. Not all are reachable or connected.",
                it)
        } ?: tr("common.not_reported_3", "not reported."))),
        tr("transfer_swarm_health_section.availability_among_connected_peers",
            "Availability among connected peers: {availabilityThousandths}",
            (facts.availabilityThousandths?.let {
            String.format(Locale.ROOT, "%.2f copies.", it / 1000.0)
        } ?: tr("common.not_reported_3", "not reported."))),
        (if (current) tr("transfer_swarm_health_section.source", "Source: ") else tr("transfer_swarm_health_section.last_known_source", "Last known, source: ")) + facts.source +
            (observedAtMillis?.let { tr("transfer_swarm_health_section.observed", ", observed {outcomeTime}.", outcomeTime(it)) } ?: tr("transfer_swarm_health_section.observation_time_unknown",
                ", observation time unknown.")))
}

@Composable
internal fun TransferSwarmHealthSection(detail: UnifiedTransferDetail, copyOwner: DetailCopyOwner? = null) {
    val facts = detail.observation?.swarm ?: return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr("transfer_swarm_health_section.swarm_health", "Swarm health"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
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
                CopyDetailValue(owner, tr("transfer_swarm_health_section.copy_swarm_summary", "Copy swarm summary"), exact)
            }
        }
    }
}
