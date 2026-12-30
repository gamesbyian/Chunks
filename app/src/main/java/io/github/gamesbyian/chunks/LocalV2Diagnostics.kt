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
        add("Transfer statistics" to localCounterLines(counters).map(LocalCounterLine::text))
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
        Text(if (read) "Could not verify this transfer. Refresh Transfers and try again."
            else "Reading the Local transfer…")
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
    PartDisclosure("Transfer statistics, discovery and sources", open, "Transfer statistics, discovery and sources…",
        "Hide v2 diagnostics") { open = !open }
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
    OutlinedButton({ request++ }, touch, enabled = !reading) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh v2 diagnostics") }
    report?.let { sample ->
        if (LocalDetailsNav.current == null) key(sample) { LocalPieceMapPanel(sample.row, engine) }
        if (owner != null) LocalCompletionNoticePanel(sample.row, owner.current()) {
            engine()?.observeCompletion(sample.row.infoHash, sample.row.nativeReviewToken)
        }
        sample.counters?.let { CopyDetailValue(owner, "Copy exact transfer statistics", exactTransferStatistics(it)) }
        sample.sections.forEach { (title, lines) ->
            Text(title, Modifier.semantics { heading() })
            SelectableDetailText(owner, sample to title) {
                androidx.compose.foundation.layout.Column { lines.forEach { Text(it) } }
            }
        }
    }
}
