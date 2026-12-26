package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalVerifiedPieceMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

private enum class LocalPieceLayer(val label: String, val detail: String, val highlight: Color) {
    VERIFIED("Verified", "Native pieces that passed their hash check.", ChunksColors.Green),
    RECEIVED("Received blocks", "Unverified pieces with at least one block the engine reports received.", ChunksColors.Blue),
    REQUESTED("Requested blocks", "Unverified pieces with a block currently requested by the engine.", ChunksColors.Purple),
    AVAILABLE("Peer availability", "Pieces reported by at least one currently connected peer.", ChunksColors.Cyan),
    ABSENT("Wanted with no peer", "Unverified pieces needed by selected files that no connected peer reported. This can change as peers connect.", ChunksColors.Orange),
    RARE("Wanted with one peer", "Unverified pieces needed by selected files that just one connected peer reported. Shared boundaries count once.", ChunksColors.Purple),
    SKIPPED("Skipped file pieces", "Pieces belonging only to files currently marked Skip.", ChunksColors.Orange),
    SHARED("Shared boundaries", "Pieces shared by two or more real files, excluding padding.", ChunksColors.PurpleLight);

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

/** On-demand, exact-identity Local diagnostic. The textual ranges are an
 * accessible equivalent of the bounded visual map; no per-piece UI nodes. */
@Composable
internal fun LocalPieceMapPanel(status: LocalTransferStatus, engine: () -> LocalDetailsPort?) {
    // A same-hash replacement or relocation must not inherit an old observation
    // or outstanding coroutine. Scope is disposed when the reviewed key changes.
    androidx.compose.runtime.key(status.infoHash, status.verifiedV2Identity, status.nativeReviewToken, status.savePath) {
        val scope = rememberCoroutineScope()
        var expanded by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var observed by remember { mutableStateOf<LocalVerifiedPieceMap?>(null) }
        var failed by remember { mutableStateOf(false) }
        var page by remember { mutableStateOf(0) }
        var layer by remember { mutableStateOf(LocalPieceLayer.VERIFIED) }
        fun read() {
            if (busy) return
            expanded = true
            busy = true
            failed = false
            observed = null
            page = 0
            scope.launch {
                try {
                    observed = runInterruptible(Dispatchers.IO) {
                        engine()?.verifiedPieceMap(status)
                    }
                    failed = observed == null
                } finally { busy = false }
            }
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                if (expanded) { expanded = false; observed = null; failed = false }
                else read()
            }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (expanded) "Hide verified piece map" else "Review verified piece map…")
            }
            if (!expanded) return@Column
            Text("Piece order in the torrent at the last review.", style = MaterialTheme.typography.bodySmall)
            if (busy) Text("Reading native piece information…")
            if (failed) Text("Current verified-piece information is unavailable or exceeds the 65,536-piece review limit.",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            observed?.let { map ->
                val recovery = map.recovery
                if (recovery == null) Text("Verified file bytes and selected bytes still missing are unavailable.")
                else Text("At last review · ${recovery.verified} verified payload bytes across all files. " +
                    "Selected files · ${recovery.selectedVerified} verified bytes · ${recovery.selectedMissing} bytes still missing. " +
                    "Includes only whole verified pieces for reuse. Padding is excluded. Bytes inspected and original source are unknown.",
                    style = MaterialTheme.typography.bodySmall)
                val selectedLayer = layer
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LocalPieceLayer.entries.forEach { choice ->
                        FilterChip(selected = selectedLayer == choice, onClick = { layer = choice },
                            label = { Text(choice.label) }, modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                val counts = map.ranges.mapNotNull(selectedLayer::count)
                Text(selectedLayer.detail, style = MaterialTheme.typography.bodySmall)
                if (counts.size == map.ranges.size) {
                    val counted = counts.sum()
                    val summary = if (selectedLayer == LocalPieceLayer.VERIFIED)
                        "$counted of ${map.totalPieces} pieces verified."
                    else "${selectedLayer.label} in $counted of ${map.totalPieces} pieces."
                    Text("At last review: $summary", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    when (selectedLayer) {
                        LocalPieceLayer.RECEIVED, LocalPieceLayer.REQUESTED -> {
                            val requested = map.ranges.sumOf { requireNotNull(it.blocksRequested) }
                            val writing = map.ranges.sumOf { requireNotNull(it.blocksWriting) }
                            val finished = map.ranges.sumOf { requireNotNull(it.blocksFinished) }
                            Text("Blocks in unverified pieces · $requested requested · $writing being written · $finished finished. A finished block still needs its piece hash check.")
                        }
                        LocalPieceLayer.AVAILABLE -> {
                            val absent = map.ranges.sumOf { requireNotNull(it.missingWithoutPeer) }
                            val rare = map.ranges.sumOf { requireNotNull(it.missingWithOnePeer) }
                            Text("Among all unverified pieces, including skipped files, $absent have no observed peer and $rare have just one. Peer availability can change.")
                        }
                        else -> Unit
                    }
                    Text("Each cell represents up to " + map.ranges.maxOf { it.count } +
                        " consecutive pieces. The highlighted share shows the exact count.",
                        style = MaterialTheme.typography.bodySmall)
                    val rows = (map.ranges.size + 7) / 8
                    val base = MaterialTheme.colorScheme.outlineVariant
                    Spacer(Modifier.fillMaxWidth().height((rows * 18).dp).drawWithCache {
                        val width = size.width / 8f
                        val height = size.height / rows
                        val gap = minOf(width, height) * 0.12f
                        val tiles = MouldedShapes.Tiles(Size(width - gap, height - gap))
                        onDrawBehind {
                        map.ranges.forEachIndexed { index, range ->
                            val left = (index % 8) * width
                            val top = (index / 8) * height
                            with(tiles) { drawTile(range.first, Offset(left, top), base,
                                selectedLayer.highlight to counts[index].toFloat() / range.count) }
                        }
                        }
                    })
                } else {
                    Text("${selectedLayer.label}: unknown for this observation.",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                val lastPage = (map.ranges.size - 1) / 8
                map.ranges.drop(page * 8).take(8).forEach { range ->
                    val label = if (range.count == 1) "Piece " + (range.first + 1)
                        else "Pieces " + (range.first + 1) + "–" + (range.first + range.count)
                    val measured = selectedLayer.count(range)
                    val fact = when {
                        measured == null -> "unknown"
                        selectedLayer == LocalPieceLayer.VERIFIED -> "$measured of ${range.count} verified"
                        else -> "$measured of ${range.count} with ${selectedLayer.label.lowercase(java.util.Locale.ROOT)}"
                    }
                    val detail = if (measured == null) "" else when (selectedLayer) {
                        LocalPieceLayer.RECEIVED -> " · ${range.blocksWriting} blocks writing · ${range.blocksFinished} finished"
                        LocalPieceLayer.REQUESTED -> " · ${range.blocksRequested} blocks requested"
                        LocalPieceLayer.AVAILABLE -> " · Unverified with no peer ${range.missingWithoutPeer} · with one peer ${range.missingWithOnePeer}"
                        else -> ""
                    }
                    Text("$label: $fact$detail", style = MaterialTheme.typography.bodySmall)
                }
                if (lastPage > 0) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { page-- }, enabled = page > 0,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Previous ranges") }
                    OutlinedButton(onClick = { page++ }, enabled = page < lastPage,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Next ranges") }
                }
            }
            OutlinedButton(onClick = ::read, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Refresh piece map") }
        }
    }
}
