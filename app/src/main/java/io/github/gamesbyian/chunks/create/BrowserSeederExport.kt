package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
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
                                                       val name: String, val size: Long, val fileSha256: String?) {
    // The browser companion holds a single small file in memory. No URL or tracker is encoded.
    private val code: String? by lazy {
        if (size !in 1L..67_108_864L || bytes.size > 100_000 || name.length > 255 ||
            name.indices.any { name[it].isISOControl() || Character.getType(name.codePointAt(it)) == Character.FORMAT.toInt() })
            null
        else "chunks-peer-v1:" + java.util.Base64.getEncoder().encodeToString(bytes)
    }

    fun peerCode(): String? = code

    companion object {
        /** Match the browser compact mode, leaving extra room for long UTF-8 filenames. */
        fun compactPieceLength(name: String, entries: List<TorrentMetainfoBuilder.Entry>): Int? {
            val file = entries.singleOrNull() ?: return null
            if (file.path != listOf(name) || file.sizeBytes !in 1L..67_108_864L ||
                name.length !in 1..255 || name.isBlank() || name.indices.any {
                    name[it].isISOControl() || Character.getType(name.codePointAt(it)) == Character.FORMAT.toInt()
                }) return null
            val maxPieces = when (name.encodeToByteArray().size) {
                in 1..120 -> 24
                in 121..255 -> 16
                else -> return null
            }
            var length = 16 * 1024
            while (file.sizeBytes > maxPieces * length) length *= 2
            return length.takeIf { it > TorrentMetainfoBuilder.autoPieceLength(file.sizeBytes) }
        }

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
                BrowserSeederExport(stripped.bytes, info.infoHashV1, info.name, info.sizeBytes, created.browserFileSha256)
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
        "Chunks cannot confirm either here. The LAN tracker cannot serve browser peers. To let this device's " +
        "Local seed serve them, open it in Details and choose Share with browsers.")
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
    val peerCode = plan.peerCode()
    if (peerCode != null) {
        Text("Chunks browser peer · Open a trusted copy of the Chunks browser peer page on both devices. " +
            "Paste this code or choose the exported definition. Compare the V1 hash and enter the same trusted " +
            "WSS tracker on both. Choose Seed and select the original file on one device, then Receive on the other.")
        Text("The code contains the public definition. Anyone with it can join the swarm. " +
            "Both browser tabs must stay visible. A copied code does not confirm a connection.")
        OutlinedButton(enabled = enabled && !busy, modifier = button, onClick = {
            message = if (clipboard.copy(peerCode)) "Browser code copied." else "Could not copy browser code."
        }) { Text("Copy browser peer code") }
        plan.fileSha256?.let { digest ->
            Text("File SHA-256 at creation · $digest")
            Text("Compare this with the verified file in the browser over a trusted channel. A match cannot confirm delivery.")
            OutlinedButton(enabled = enabled && !busy, modifier = button, onClick = { clipboard.copy(digest) }) {
                Text("Copy file SHA-256")
            }
            if (enabled && !busy) BrowserReceiptReview(plan) { authorized() && export === plan }
        }
        if (enabled && !busy) BrowserDefinitionQr(peerCode) { authorized() && export === plan }
        if (enabled && !busy) BrowserReceiver(plan) { authorized() && export === plan && !busy }
    } else Text("The Chunks browser peer supports a single public file up to 64 MiB with a compatible filename.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(enabled = enabled && !busy, modifier = place, onClick = { clipboard.copy(plan.hash) }) {
            Text("Copy V1 hash for receiver setup")
        }
        OutlinedButton(enabled = enabled && !busy, modifier = place, onClick = {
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
    }
    message?.let { Text(it) }
}
