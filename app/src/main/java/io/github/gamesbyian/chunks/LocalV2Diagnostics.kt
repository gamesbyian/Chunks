package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.localReachabilityLines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class LocalV2Diagnostics(val row: LocalTransferStatus, val sections: List<Pair<String, List<String>>>,
                                  val trackers: List<io.github.gamesbyian.chunks.engine.LocalTrackerEntry>) {
    val trackerTokens = trackers.map { it.token }
}

/** The native locator alone can alias a different v2 torrent. Discard the entire sample on replacement. */
internal fun LocalDetailsPort.readV2Diagnostics(expected: UnifiedTransferObservation): LocalV2Diagnostics? {
    val identity = expected.key.identity
    if (expected.key.environment != EnvironmentSnapshots.LOCAL || identity.v1 != null ||
        identity.v2 == null || expected.localRegistration.isNullOrBlank()) return null
    val hash = identity.legacyLocator()
    fun exact() = exactV2Status(identity)?.takeIf {
        it.verifiedV2Identity == identity && !it.identityUnresolved && it.infoHash == hash &&
            it.nativeReviewToken == expected.localRegistration && it.savePath == expected.reportedSaveFolder
    }
    val row = exact() ?: return null
    val trackers = trackerEntries(hash)
    val sections = buildList {
        add("Transfer statistics" to localCounterLines(transferCounters(hash)))
        add("Peer discovery" to localDiscoveryLines(discovery(hash)))
        val incoming = reachability(hash)
        add("Incoming connections" to (incoming?.let(::localReachabilityLines)
            ?: listOf("Incoming connection information unavailable.")))
        add("Trackers" to when {
            trackers == null -> listOf("Tracker information unavailable.")
            trackers.isEmpty() -> listOf("This transfer has no trackers.")
            else -> listOf("Up to 50 trackers in tier order. Only addresses are shown.") + trackers.map(::localTrackerLine)
        })
        add("Web seeds" to localWebSeedLines(webSeedView(hash)))
    }
    if (exact() == null) return null
    return LocalV2Diagnostics(row, sections, trackers.orEmpty())
}

@Composable
internal fun LocalV2DiagnosticsPanel(expected: UnifiedTransferObservation, engine: () -> LocalDetailsPort?,
                                     owner: DetailCopyOwner?, change: (block: (LocalDetailsPort) -> String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var request by remember { mutableIntStateOf(0) }
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, touch) {
        Text(if (open) "Hide v2 diagnostics" else "Transfer statistics, discovery and sources…")
    }
    if (!open) return
    var reading by remember(request) { mutableStateOf(true) }
    var report by remember(request) { mutableStateOf<LocalV2Diagnostics?>(null) }
    LaunchedEffect(request) {
        report = withContext(Dispatchers.IO) {
            try { engine()?.readV2Diagnostics(expected) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        reading = false
    }
    Text(when {
        reading -> "Reading v2 transfer information…"
        report == null -> "Could not verify this v2 registration. Refresh Transfers and try again."
        else -> "Local engine sample. No tracker or peer was contacted for this check."
    }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    OutlinedButton({ request++ }, touch, enabled = !reading) { Text("Refresh v2 diagnostics") }
    report?.let { sample ->
        key(sample) { LocalPieceMapPanel(sample.row, engine) }
        if (owner != null) LocalCompletionNoticePanel(sample.row, owner.current()) {
            engine()?.observeCompletion(sample.row.infoHash, sample.row.nativeReviewToken)
        }
        sample.sections.forEach { (title, lines) ->
            Text(title, Modifier.semantics { heading() })
            lines.forEach { Text(it) }
            if (title == "Trackers" && owner != null && sample.trackerTokens.isNotEmpty()) {
                if (LocalTrackerTierOrder(sample.row.infoHash, sample.trackers, !owner.current(), request,
                        LocalDetailsRuns.revisions[expected.key.infoHash] ?: 0, change)) return@forEach
                fun send(announce: Boolean) {
                    if (!owner.current()) return
                    change { port ->
                        val result = port.requestV2Trackers(sample.row, sample.trackerTokens, announce, owner.current)
                        if (result == null) "Request withheld. Check this transfer, tracker list and network conditions."
                        else localTrackerFeedback(result, announce)
                    }
                }
                Text("These requests contact the transfer’s trackers. Counts use up to eight trackers. Each action has a one-minute wait.")
                OutlinedButton({ send(true) }, touch, enabled = !sample.row.stopped && expected.started == true) {
                    Text("Announce to trackers now")
                }
                OutlinedButton({ send(false) }, touch) { Text("Ask trackers for swarm counts") }
            }
        }
    }
}
