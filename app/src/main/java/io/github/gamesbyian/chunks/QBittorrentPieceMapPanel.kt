package io.github.gamesbyian.chunks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentPieceMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun QBittorrentPieceMapPanel(
    client: QBittorrentClient, sessionVersion: String, exactHash: String,
    generation: String, ownerCurrent: () -> Boolean
) = key(client, sessionVersion, exactHash, generation) {
    val lease by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf(false) }
    var observed by remember { mutableStateOf<QBittorrentPieceMap?>(null) }
    var page by remember { mutableStateOf(0) }
    val target = Modifier.heightIn(min = 48.dp)

    fun check() {
        if (!lease() || busy) return
        opened = true
        busy = true
        observed = null
        page = 0
        scope.launch {
            try {
                val map = withTimeoutOrNull(25_000) { client.readPieceMap(exactHash, sessionVersion) }
                if (lease()) observed = map
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                observed = null
            } finally {
                busy = false
            }
        }
    }
    OutlinedButton(onClick = {
        if (opened) { opened = false; observed = null } else check()
    }, enabled = !busy, modifier = target) { Text(if (opened) "Hide piece states" else "Review piece states…") }
    if (opened) {
        val map = observed
        if (map == null) Text(if (busy) "Reading qBittorrent piece states…"
            else "Current piece states are unavailable for this exact v1 transfer.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        else {
            val from = page * 8
            val shown = map.ranges.drop(from).take(8)
            val title = "qBittorrent reported ${map.ranges.sumOf { it.downloaded }} of ${map.pieceCount} pieces downloaded."
            val lines = shown.map { range ->
                val name = if (range.size == 1) "Piece ${range.start + 1}"
                    else "Pieces ${range.start + 1}–${range.start + range.size}"
                "$name · ${range.downloaded} downloaded · ${range.inProgress} requested or downloading · " +
                    "${range.notDownloaded} not downloaded"
            }
            val selectedPage = page
            val clipboard = rememberInformationClipboard(map to selectedPage, sensitive = true) {
                lease() && observed === map && page == selectedPage
            }
            SelectableInformation(clipboard) {
                Column {
                    Text(title, style = MaterialTheme.typography.bodySmall)
                    lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            val empty = MaterialTheme.colorScheme.outlineVariant
            val downloading = MaterialTheme.colorScheme.tertiary
            val downloaded = MaterialTheme.colorScheme.primary
            Text("Ranges are in torrent order. Bars show downloaded, requested or downloading, and not downloaded pieces.",
                style = MaterialTheme.typography.bodySmall)
            Canvas(Modifier.fillMaxWidth().height(24.dp)) {
                val width = size.width / 8
                shown.forEachIndexed { index, range ->
                    val offset = index * width
                    val space = width * 0.9f
                    val done = space * range.downloaded / range.size
                    val active = space * range.inProgress / range.size
                    drawRect(empty, Offset(offset, 0f), Size(space, size.height))
                    drawRect(downloaded, Offset(offset, 0f), Size(done, size.height))
                    drawRect(downloading, Offset(offset + done, 0f), Size(active, size.height))
                }
            }
            OutlinedButton(onClick = { clipboard.copy((listOf(title) + lines).joinToString("\n")) },
                modifier = target) { Text("Copy reviewed piece states") }
            if (map.ranges.size > 8) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { page-- }, enabled = page > 0,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Previous ranges") }
                OutlinedButton(onClick = { page++ }, enabled = from + 8 < map.ranges.size,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Next ranges") }
            }
        }
        OutlinedButton(onClick = ::check, enabled = !busy, modifier = target) { Text("Refresh piece states") }
    }
}
