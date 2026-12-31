package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal class LocalV2Diagnostics(val row: LocalTransferStatus, val sections: List<Pair<String, List<String>>>,
    val counters: io.github.gamesbyian.chunks.engine.LocalTransferCounters?)

/** A pure-v2 locator can alias a different torrent, even if the folder and registration match. */
private fun LocalDetailsPort.pureV2Registration(expected: UnifiedTransferObservation): LocalTransferStatus? {
    val identity = expected.key.identity
    if (expected.key.environment != EnvironmentSnapshots.LOCAL || identity.v1 != null ||
        identity.v2 == null || expected.localRegistration.isNullOrBlank()) return null
    return exactV2Status(identity)?.takeIf {
        it.verifiedV2Identity == identity && !it.identityUnresolved && it.infoHash == identity.legacyLocator() &&
            it.nativeReviewToken == expected.localRegistration && it.savePath == expected.reportedSaveFolder
    }
}

/** Discard the entire diagnostics sample if its registration changed between locator reads. */
internal fun LocalDetailsPort.readV2Diagnostics(expected: UnifiedTransferObservation): LocalV2Diagnostics? {
    val row = pureV2Registration(expected) ?: return null
    val hash = row.infoHash
    val trackers = trackerEntries(hash)
    val counters = transferCounters(hash)
    val sections = buildList {
        add(tr("common.transfer_statistics", "Transfer statistics") to localCounterLines(counters).map(LocalCounterLine::text))
        add(tr("common.peer_discovery", "Peer discovery") to localDiscoveryLines(discovery(hash)))
        val incoming = reachability(hash)
        add(tr("common.incoming_connections", "Incoming connections") to (incoming?.let(::localReachabilityLines)
            ?: listOf(tr("local_v2_diagnostics.incoming_connection_information_unavailable", "Incoming connection information unavailable."))))
        add(tr("common.trackers", "Trackers") to when {
            trackers == null -> listOf(tr("local_v2_diagnostics.tracker_information_unavailable", "Tracker information unavailable."))
            trackers.isEmpty() -> listOf(tr("common.this_transfer_has_no_trackers", "This transfer has no trackers."))
            else -> listOf(tr("local_v2_diagnostics.up_to_50_trackers_in_tier_order",
                "Up to 50 trackers in tier order. Only addresses are shown.")) + trackers.map(::localTrackerLine)
        })
        add(tr("common.web_seeds", "Web seeds") to localWebSeedLines(webSeedView(hash)))
    }
    if (pureV2Registration(expected) == null) return null
    return LocalV2Diagnostics(row, sections, counters)
}

/** The verified pieces of a transfer known by its whole identity. The registration is read again when they are shown. */
@Composable
internal fun LocalV2Pieces(expected: UnifiedTransferObservation, engine: () -> LocalDetailsPort?) {
    var row by remember { mutableStateOf<LocalTransferStatus?>(null) }
    var read by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    if (row == null) InSection(DetailsSection.PIECES) {
        ReadWhenShown {
            scope.launch {
                row = withContext(Dispatchers.IO) {
                    try { engine()?.pureV2Registration(expected) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                }
                read = true
            }
        }
        Text(if (read) tr("local_v2_diagnostics.could_not_verify_this_transfer_refresh_transfers",
            "Could not verify this transfer. Refresh Transfers and try again.")
            else tr("local_v2_diagnostics.reading_the_local_transfer", "Reading the Local transfer…"))
    }
    row?.let { LocalPieceMapPanel(it, engine) }
}

@Composable
internal fun LocalV2DiagnosticsPanel(expected: UnifiedTransferObservation, engine: () -> LocalDetailsPort?,
                                     owner: DetailCopyOwner?) {
    val startOpen = startsOpen()
    var open by remember { mutableStateOf(startOpen) }
    var request by remember { mutableIntStateOf(0) }
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    PartDisclosure(tr("local_v2_diagnostics.transfer_statistics_discovery_and_sources", "Transfer statistics, discovery and sources"), open, tr("local_v2_diagnostics.transfer_statistics_discovery_and_sources_2",
        "Transfer statistics, discovery and sources…"),
        tr("local_v2_diagnostics.hide_v2_diagnostics", "Hide v2 diagnostics")) { open = !open }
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
        reading -> tr("local_v2_diagnostics.reading_v2_transfer_information", "Reading v2 transfer information…")
        report == null -> tr("local_v2_diagnostics.could_not_verify_this_v2_registration_refresh",
            "Could not verify this v2 registration. Refresh Transfers and try again.")
        else -> tr("local_v2_diagnostics.local_engine_sample_no_tracker_or_peer",
            "Local engine sample. No tracker or peer was contacted for this check.")
    }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    OutlinedButton({ request++ }, touch, enabled = !reading) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_v2_diagnostics.refresh_v2_diagnostics",
        "Refresh v2 diagnostics")) }
    report?.let { sample ->
        if (LocalDetailsNav.current == null) key(sample) { LocalPieceMapPanel(sample.row, engine) }
        if (owner != null) LocalCompletionNoticePanel(sample.row, owner.current()) {
            engine()?.observeCompletion(sample.row.infoHash, sample.row.nativeReviewToken)
        }
        sample.counters?.let { CopyDetailValue(owner, tr("common.copy_exact_transfer_statistics", "Copy exact transfer statistics"), exactTransferStatistics(it)) }
        sample.sections.forEach { (title, lines) ->
            Text(title, Modifier.semantics { heading() })
            SelectableDetailText(owner, sample to title) {
                androidx.compose.foundation.layout.Column { lines.forEach { Text(it) } }
            }
        }
    }
}
