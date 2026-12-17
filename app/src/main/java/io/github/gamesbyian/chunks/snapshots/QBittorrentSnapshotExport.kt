package io.github.gamesbyian.chunks.snapshots

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * O209: a whole-client qBittorrent snapshot. Names and v1 hashes by default; original .torrent definitions only
 * with separate consent, each verified against its v1 hash and name. Read-only: no client write, folder or payload.
 */
@Composable
internal fun QBittorrentSnapshotExport(label: String, client: QBittorrentClient, ownerCurrent: () -> Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(ownerCurrent)
    var originals by remember(client) { mutableStateOf(false) }
    var busy by remember(client) { mutableStateOf(false) }
    var progress by remember(client) { mutableStateOf("") }
    var prepared by remember(client) { mutableStateOf<Prepared?>(null) }
    val stale = "The qBittorrent connection changed. Open Client settings again before preparing a snapshot."
    Text("Transfer snapshot for $label: names and v1 hashes from a fresh qBittorrent read. Folders, settings and payloads are not included. Hybrid and v2 jobs are left out.")
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(originals, enabled = !busy, role = Role.Checkbox) {
        originals = it
        prepared = null
    }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(originals, onCheckedChange = null)
        Text("Include original .torrent definitions. These can contain private tracker addresses and passkeys.")
    }
    OutlinedButton(onClick = {
        if (busy || !current()) return@OutlinedButton
        val withOriginals = originals
        busy = true
        prepared = null
        progress = "Reading qBittorrent transfers…"
        scope.launch {
            try {
                val rows = withContext(Dispatchers.IO) { client.torrents() }
                if (!current()) {
                    progress = stale
                    return@launch
                }
                if (rows.size > SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS) {
                    progress = "qBittorrent reports ${rows.size} transfers. A snapshot holds at most " +
                        "${SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS}. Larger client snapshots are not available yet."
                    return@launch
                }
                val capture = SnapshotInventoryCaptureV1.qBittorrent(rows, Instant.now())
                val result = if (!withOriginals) null else SnapshotRemoteMetainfoCaptureV1.collect(capture,
                    readOriginal = { v1 -> withContext(Dispatchers.IO) { client.metainfo(v1) } },
                    stillCurrent = { current() && originals == withOriginals },
                    onProgress = { done, total -> progress = "Checking definitions $done of $total…" })
                val bytes = result?.archive ?: withContext(Dispatchers.Default) { capture.toArchive() }
                val verified = withContext(Dispatchers.Default) { SnapshotManifestV1.decode(bytes) }
                check(verified.manifest.source == SnapshotManifestV1.Source.QBITTORRENT)
                if (!current()) {
                    progress = stale
                    return@launch
                }
                prepared = Prepared(bytes, capture.sourceCount, capture.inventoriedCount, capture.omitted.size,
                    result?.recovered ?: 0, (result?.unavailable ?: 0) + (result?.sizeLimited ?: 0), withOriginals)
                progress = ""
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                progress = if (current()) "Could not prepare a verified snapshot. qBittorrent did not answer consistently, " +
                    "or the snapshot is too large. Try again, or try without original definitions." else stale
            } finally {
                busy = false
            }
        }
    }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (busy) "Preparing snapshot…" else "Prepare qBittorrent snapshot")
    }
    if (progress.isNotEmpty()) Text(progress, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    val ready = prepared ?: return
    AlertDialog(onDismissRequest = { prepared = null },
        title = { Text("Share qBittorrent snapshot?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Observed ${ready.observed} · recorded ${ready.recorded} · left out ${ready.omitted} · ${ready.bytes.size} bytes")
                if (ready.withOriginals)
                    Text("Verified original definitions: ${ready.recovered}. Inventory only: ${ready.recorded - ready.recovered}" +
                        " (including ${ready.unavailable} renamed, unavailable or too large).")
                else Text("Inventory only. You cannot restore transfers from this file.")
                Text("Names and hashes can reveal what you transfer." +
                    if (ready.withOriginals) " Definitions can contain private tracker addresses and passkeys." else "")
                Text("Choose a trusted app to receive the file. Older Chunks versions may not recognize this source.")
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                fun stillReady() = prepared === ready && current()
                if (busy || !stillReady()) return@TextButton
                busy = true
                scope.launch {
                    try {
                        OwnedDiagnosticShare.shareReviewed(context, "chunks-qbittorrent-snapshot.chunksnap", ready.bytes,
                            "application/octet-stream", "transfer snapshot", ::stillReady)
                        progress = "Opened sharing for one snapshot. Saving depends on the receiving app."
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        progress = "Could not open sharing. Prepare the snapshot again."
                    } finally {
                        busy = false
                        prepared = null
                    }
                }
            }) { Text("Share snapshot file") }
        },
        dismissButton = { TextButton(onClick = { prepared = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } })
}

private class Prepared(val bytes: ByteArray, val observed: Int, val recorded: Int, val omitted: Int, val recovered: Int,
                       val unavailable: Int, val withOriginals: Boolean)
