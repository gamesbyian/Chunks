package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.*

/** Prepare the public single-file v1 definition used by external WebTorrent seeders.
 * No signaling configuration crosses into the native engine. */
internal class BrowserSeederExport private constructor(val bytes: ByteArray, val hash: String,
                                                       val name: String, val size: Long) {
    companion object {
        fun prepare(created: TorrentMetainfoBuilder.Created, request: TorrentMetainfoBuilder.Request): BrowserSeederExport? {
            if (created !is TorrentMetainfoBuilder.Result || created.infoHashV2 != null ||
                request.private || request.entries.size != 1 || request.similarV1.isNotEmpty() ||
                request.collectionNames.isNotEmpty() || !PublicShareManifest.available(created, false)) return null
            return runCatching {
                val stripped = TorrentMetainfoReader.infoOnlyCopy(created.torrent)
                val info = TorrentMetainfoReader.preview(stripped.bytes)
                if (stripped.namesSource || info.isPrivate || info.trackerCount != 0 || info.files.isNotEmpty() ||
                    info.infoHashV1 != created.infoHashV1 || info.sizeBytes != created.totalBytes ||
                    info.name != request.name) return null
                BrowserSeederExport(stripped.bytes, info.infoHashV1, info.name, info.sizeBytes)
            }.getOrNull()
        }
    }
}

@Composable
internal fun BrowserSeederOptions(created: TorrentMetainfoBuilder.Created, request: TorrentMetainfoBuilder.Request,
                                  enabled: Boolean, current: () -> Boolean) {
    val authorized by rememberUpdatedState(current)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var checked by remember(created) { mutableStateOf(false) }
    var export by remember(created) { mutableStateOf<BrowserSeederExport?>(null) }
    var busy by remember(created) { mutableStateOf(false) }
    var message by remember(created) { mutableStateOf<String?>(null) }
    val button = Modifier.heightIn(min = 48.dp).fillMaxWidth()
    OutlinedButton(enabled = enabled && !busy, modifier = button, onClick = {
        if (!authorized() || busy) return@OutlinedButton
        if (checked) {
            checked = false
            export = null
            message = null
        } else {
            busy = true
            scope.launch {
                try {
                    val result = withContext(Dispatchers.Default) { BrowserSeederExport.prepare(created, request) }
                    if (authorized()) {
                        export = result
                        checked = true
                    }
                } finally { busy = false }
            }
        }
    }) { Text(if (checked) "Hide browser compatibility" else "Check browser compatibility") }
    if (!checked) return
    Text("Torrent app link available. Browser sharing needs a WebRTC seeder and reachable signaling. " +
        "Chunks cannot confirm either here. The Local seed and LAN tracker alone cannot serve browser peers.")
    val plan = export
    if (plan == null) {
        Text("External seeder export requires a public single-file V1 torrent without collection or related torrent metadata.")
        return
    }
    Text("For a separate WebTorrent seeder you trust, provide this definition and the original file. " +
        "Configure the same trusted WSS signaling service on both peers. Signaling services and peers may learn your IP and torrent identity.")
    Text("Definition only · ${plan.name} · ${plan.size} bytes\nV1 · ${plan.hash}")
    Text("Includes the filename, length and piece hashes. Excludes trackers, web seeds, comments, nodes and file contents.")
    val clipboard = rememberInformationClipboard(plan, sensitive = true) { authorized() && export === plan }
    OutlinedButton(enabled = enabled && !busy, modifier = button, onClick = { clipboard.copy(plan.hash) }) {
        Text("Copy V1 hash for receiver setup")
    }
    OutlinedButton(enabled = enabled && !busy, modifier = button, onClick = {
        if (!authorized() || busy) return@OutlinedButton
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.Main.immediate) {
                    OwnedDiagnosticShare.shareReviewed(context, "chunks-created-${plan.hash}.torrent", plan.bytes,
                        "application/x-bittorrent", "tracker-free definition") { authorized() && export === plan }
                }
                message = "Definition handed to Android. Browser delivery remains unverified."
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = "Could not confirm definition handoff."
            } finally { busy = false }
        }
    }) { Text("Export tracker-free .torrent for external seeder") }
    message?.let { Text(it) }
}
