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
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

private enum class LocalPieceLayer(private val labelMessage: Message, private val detailMessage: Message, val role: ColourRole) {
    VERIFIED(message("common.verified", "Verified"), message("local_piece_map_panel.native_pieces_that_passed_their_hash_check",
        "Native pieces that passed their hash check."), ColourRole.PIECE_VERIFIED),
    RECEIVED(message("local_piece_map_panel.received_blocks", "Received blocks"), message("local_piece_map_panel.unverified_pieces_with_at_least_one_block",
        "Unverified pieces with at least one block the engine reports received."), ColourRole.PIECE_RECEIVED),
    REQUESTED(message("local_piece_map_panel.requested_blocks", "Requested blocks"), message("local_piece_map_panel.unverified_pieces_with_a_block_currently_requested",
        "Unverified pieces with a block currently requested by the engine."), ColourRole.PIECE_REQUESTED),
    AVAILABLE(message("local_piece_map_panel.peer_availability", "Peer availability"), message("local_piece_map_panel.pieces_reported_by_at_least_one_currently",
        "Pieces reported by at least one currently connected peer."), ColourRole.PIECE_AVAILABLE),
    ABSENT(message("local_piece_map_panel.wanted_with_no_peer", "Wanted with no peer"), message("local_piece_map_panel.unverified_pieces_needed_by_selected_files_that",
        "Unverified pieces needed by selected files that no connected peer reported. This can change as peers connect."), ColourRole.PIECE_ABSENT),
    RARE(message("local_piece_map_panel.wanted_with_one_peer", "Wanted with one peer"), message("local_piece_map_panel.unverified_pieces_needed_by_selected_files_that_2",
        "Unverified pieces needed by selected files that just one connected peer reported. Shared boundaries count once."), ColourRole.PIECE_RARE),
    SKIPPED(message("local_piece_map_panel.skipped_file_pieces", "Skipped file pieces"), message("local_piece_map_panel.pieces_belonging_only_to_files_currently_marked",
        "Pieces belonging only to files currently marked Skip."), ColourRole.PIECE_SKIPPED),
    SHARED(message("local_piece_map_panel.shared_boundaries", "Shared boundaries"), message("local_piece_map_panel.pieces_shared_by_two_or_more_real",
        "Pieces shared by two or more real files, excluding padding."), ColourRole.PIECE_SHARED);
    val label: String get() = labelMessage.text
    val detail: String get() = detailMessage.text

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
        PartRead(tr("local_piece_map_panel.verified_pieces", "Verified pieces"), if (observed == null) tr("local_piece_map_panel.review_verified_pieces", "Review verified pieces") else tr("local_piece_map_panel.refresh_verified_pieces",
            "Refresh verified pieces"),
            enabled = !busy, tag = null, onClick = ::read)
        if (busy) Text(tr("local_piece_map_panel.reading_native_piece_information", "Reading native piece information…"))
        if (failed) Text(if (observed == null) tr("local_piece_map_panel.current_verified_piece_information_is_unavailable",
            "Current verified-piece information is unavailable.")
            else tr("common.refresh_unavailable_showing_the_last_read", "Refresh unavailable · showing the last read"), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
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
    Text(tr("local_piece_map_panel.of_pieces_verified_last_read",
        "{verifiedPieces} of {totalPieces} pieces verified · last read",
        map.verifiedPieces, map.totalPieces),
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
            Text(tr("local_piece_map_panel.pieces", "{layerLabel} · {countsSum} pieces", layer.label, counts.sum()), style = MaterialTheme.typography.bodySmall)
    } else Text(tr("local_piece_map_panel.unknown_for_this_observation", "{layerLabel}: unknown for this observation.", layer.label),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    var layers by remember { mutableStateOf(false) }
    PartDisclosure(tr("local_piece_map_panel.piece_map_layers", "Piece map layers"), layers, tr("local_piece_map_panel.piece_map_layers_2", "Piece map layers…"), tr("local_piece_map_panel.hide_piece_map_layers",
        "Hide piece map layers")) { layers = !layers }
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
            Text(tr("local_piece_map_panel.verified_payload_bytes_selected_files_verified_bytes",
                "{verified} verified payload bytes. Selected files · {selectedVerified} verified bytes · {selectedMissing} bytes " +
                "still missing. Includes whole verified pieces only. Padding is excluded.",
                it.verified, it.selectedVerified, it.selectedMissing),
                style = MaterialTheme.typography.bodySmall)
        }
        Text(tr("common.cells_follow_torrent_order_colours_in_a",
            "Cells follow torrent order. Colours in a mixed cell show counts within its range."),
            style = MaterialTheme.typography.bodySmall)
        map.ranges.drop(page * 16).take(16).forEach { range ->
            val label = if (range.count == 1) tr("local_piece_map_panel.piece", "Piece {rangeFirst}", range.first + 1)
                else tr("local_piece_map_panel.pieces_2", "Pieces {rangeFirst}–{rangeFirst2}", range.first + 1, range.first + range.count)
            val measured = layer.count(range)
            val fact = if (measured == null) tr("common.unknown", "unknown") else tr("local_piece_map_panel.of",
                "{measured} of {rangeCount} · {layerLabel}",
                measured, range.count, layer.label)
            val detail = if (measured == null) "" else when (layer) {
                LocalPieceLayer.RECEIVED, LocalPieceLayer.REQUESTED ->
                    tr("local_piece_map_panel.blocks_requested_writing_finished",
                        " · {blocksRequested} blocks requested · {blocksWriting} writing · {blocksFinished} finished",
                        range.blocksRequested, range.blocksWriting, range.blocksFinished)
                LocalPieceLayer.AVAILABLE ->
                    tr("local_piece_map_panel.unverified_with_no_peer_with_one_peer",
                        " · Unverified with no peer {missingWithoutPeer} · with one peer {missingWithOnePeer}",
                        range.missingWithoutPeer, range.missingWithOnePeer)
                else -> ""
            }
            Text("$label · $fact$detail", style = MaterialTheme.typography.bodySmall)
        }
        PieceDiagnosticPages(page, map.ranges.size) { page = it }
    }
}
