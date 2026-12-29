package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalVerifiedPieceMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

private enum class LocalPieceLayer(val label: String, val detail: String, val role: ColourRole) {
    VERIFIED("Verified", "Native pieces that passed their hash check.", ColourRole.PIECE_VERIFIED),
    RECEIVED("Received blocks", "Unverified pieces with at least one block the engine reports received.", ColourRole.PIECE_RECEIVED),
    REQUESTED("Requested blocks", "Unverified pieces with a block currently requested by the engine.", ColourRole.PIECE_REQUESTED),
    AVAILABLE("Peer availability", "Pieces reported by at least one currently connected peer.", ColourRole.PIECE_AVAILABLE),
    ABSENT("Wanted with no peer", "Unverified pieces needed by selected files that no connected peer reported. This can change as peers connect.", ColourRole.PIECE_ABSENT),
    RARE("Wanted with one peer", "Unverified pieces needed by selected files that just one connected peer reported. Shared boundaries count once.", ColourRole.PIECE_RARE),
    SKIPPED("Skipped file pieces", "Pieces belonging only to files currently marked Skip.", ColourRole.PIECE_SKIPPED),
    SHARED("Shared boundaries", "Pieces shared by two or more real files, excluding padding.", ColourRole.PIECE_SHARED);

    fun count(range: LocalVerifiedPieceMap.Range): Int? = when (this) {
        VERIFIED -> range.verified
        RECEIVED -> range.received
        REQUESTED -> range.requested
        AVAILABLE -> range.available
        ABSENT -> range.selectedWithoutPeer
        RARE -> range.selectedWithOnePeer
        SKIPPED -> range.skippedOnly
        SHARED -> range.shared
    }
}

/** Bounded Local observation shared by the map and its detailed report. */
@Composable
internal fun LocalPieceMapPanel(status: LocalTransferStatus, engine: () -> LocalDetailsPort?) {
    androidx.compose.runtime.key(status.infoHash, status.verifiedV2Identity, status.nativeReviewToken, status.savePath) {
        LocalPieceMapObservation(status, engine)
    }
}

@Composable
private fun LocalPieceMapObservation(status: LocalTransferStatus, engine: () -> LocalDetailsPort?) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var observed by remember { mutableStateOf<LocalVerifiedPieceMap?>(null) }
    var failed by remember { mutableStateOf(false) }
    var layer by remember { mutableStateOf(LocalPieceLayer.VERIFIED) }
    val details = LocalDetailsNav.current != null
    fun read() {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                val map = runInterruptible(Dispatchers.IO) { engine()?.verifiedPieceMap(status) }
                if (map != null) observed = map
                failed = map == null
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    InSection(DetailsSection.PIECES) {
        ReadWhenShown { read() }
        PartRead("Verified pieces", if (observed == null) "Review verified pieces" else "Refresh verified pieces",
            enabled = !busy, tag = null, onClick = ::read)
        if (busy) Text("Reading native piece information…")
        if (failed) Text(if (observed == null) "Current verified-piece information is unavailable."
            else "Refresh unavailable · showing the last read", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        observed?.let { map ->
            val identity = status.verifiedV2Identity?.toString() ?: status.infoHash
            LocalPieceGrid(map, identity, layer) { layer = it }
            if (!details) LocalPieceDiagnostics(map, layer)
        }
    }
    if (details) InSection(DetailsSection.DIAGNOSTICS) {
        observed?.let { LocalPieceDiagnostics(it, layer) }
    }
}

@Composable
private fun LocalPieceGrid(map: LocalVerifiedPieceMap, identity: String, layer: LocalPieceLayer,
                           select: (LocalPieceLayer) -> Unit) {
    val counts = remember(map, layer) { map.ranges.mapNotNull(layer::count) }
    Text("${map.verifiedPieces} of ${map.totalPieces} pieces verified · last read",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (counts.size == map.ranges.size) {
        val highlight = layer.role.color
        val cells = remember(map, counts, highlight) {
            map.ranges.mapIndexed { index, range ->
                PieceCell(range.first, range.count, listOf(highlight to counts[index]))
            }
        }
        PieceGrid(identity, cells, ColourRole.PIECE_MISSING.color)
        if (layer != LocalPieceLayer.VERIFIED)
            Text("${layer.label} · ${counts.sum()} pieces", style = MaterialTheme.typography.bodySmall)
    } else Text("${layer.label}: unknown for this observation.",
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    var layers by remember { mutableStateOf(false) }
    PartDisclosure("Piece map layers", layers, "Piece map layers…", "Hide piece map layers") { layers = !layers }
    if (layers) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LocalPieceLayer.entries.forEach { choice ->
            FilterChip(selected = layer == choice, onClick = { select(choice) },
                label = { Text(choice.label) }, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
}

@Composable
private fun LocalPieceDiagnostics(map: LocalVerifiedPieceMap, layer: LocalPieceLayer) {
    var page by remember(map, layer) { mutableStateOf(0) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(layer.detail, style = MaterialTheme.typography.bodySmall)
        map.recovery?.let {
            Text("${it.verified} verified payload bytes. Selected files · ${it.selectedVerified} verified bytes · " +
                "${it.selectedMissing} bytes still missing. Includes whole verified pieces only. Padding is excluded.",
                style = MaterialTheme.typography.bodySmall)
        }
        Text("Cells follow torrent order. Colours in a mixed cell show counts within its range.",
            style = MaterialTheme.typography.bodySmall)
        map.ranges.drop(page * 16).take(16).forEach { range ->
            val label = if (range.count == 1) "Piece ${range.first + 1}"
                else "Pieces ${range.first + 1}–${range.first + range.count}"
            val measured = layer.count(range)
            val fact = if (measured == null) "unknown" else "$measured of ${range.count} · ${layer.label}"
            val detail = if (measured == null) "" else when (layer) {
                LocalPieceLayer.RECEIVED, LocalPieceLayer.REQUESTED ->
                    " · ${range.blocksRequested} blocks requested · ${range.blocksWriting} writing · ${range.blocksFinished} finished"
                LocalPieceLayer.AVAILABLE ->
                    " · Unverified with no peer ${range.missingWithoutPeer} · with one peer ${range.missingWithOnePeer}"
                else -> ""
            }
            Text("$label · $fact$detail", style = MaterialTheme.typography.bodySmall)
        }
        PieceDiagnosticPages(page, map.ranges.size) { page = it }
    }
}
