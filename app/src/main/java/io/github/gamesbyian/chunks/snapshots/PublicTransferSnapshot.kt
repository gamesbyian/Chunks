package io.github.gamesbyian.chunks.snapshots

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.rememberGuardedSettingApply
import io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A tracker-bearing public fallback only. Never manufacture a link from a list locator. */
internal fun usablePublicTrackerMagnet(link: String): Boolean {
    if (link.length > 8192 || '#' in link) return false
    var trackers = 0
    var names = 0
    for (part in link.substringAfter('?').split('&')) {
        if ('=' !in part) return false
        when (part.substringBefore('=')) {
            "xt" -> Unit // Full single matching topic checked by the manifest reader.
            "dn" -> if (++names > 1) return false
            "tr" -> {
                val tracker = try { URI(URLDecoder.decode(part.substringAfter('='), "UTF-8")) }
                    catch (_: Exception) { return false }
                if (++trackers > 50 || tracker.scheme !in setOf("http", "https", "udp") ||
                    tracker.host.isNullOrBlank() || tracker.rawUserInfo != null || tracker.fragment != null ||
                    tracker.port == 0 || tracker.port > 65535 || tracker.scheme == "udp" && tracker.port < 1) return false
            }
            else -> return false
        }
    }
    return trackers > 0
}

internal suspend fun publicTransferSnapshot(
    source: SnapshotManifestV1.Source, selected: Pair<String, String>, created: Instant,
    read: suspend (String) -> ClientTorrent?, fetch: suspend (String) -> ClientAddSource?, current: () -> Boolean
): ByteArray {
    val (hash, name) = selected
    require(source.publicMagnetOnly)
    suspend fun verify() {
        check(current())
        val row = requireNotNull(read(hash))
        check(row.hash == hash && row.name == name && row.reportedBep52 == null && current())
    }
    verify()
    val magnet = requireNotNull(fetch(hash) as? ClientAddSource.Magnet)
    require(magnet.infoHash == hash)
    verify()
    val item = SnapshotManifestV1.Item(hash, name, SnapshotManifestV1.Recovery.MAGNET, magnet.uri)
    val manifest = SnapshotManifestV1.Manifest("chunks-android", created.toString(), source, listOf(item))
    return withContext(Dispatchers.Default) {
        val bytes = SnapshotManifestV1.encode(manifest, emptyMap())
        val checked = SnapshotManifestV1.decode(bytes)
        SnapshotAddDraft.Magnet.prepare(checked, checked.manifest.items.single())
        bytes
    }
}

@Composable
internal fun PublicTransferSnapshot(client: TorrentClient, ownerCurrent: () -> Boolean) {
    val source = when (client.kind) {
        TorrentClientKind.TRANSMISSION -> SnapshotManifestV1.Source.TRANSMISSION
        TorrentClientKind.DELUGE -> SnapshotManifestV1.Source.DELUGE
        else -> return
    }
    key(client, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision, RemoteCredentialLock.capture()) {
        PublicMagnetReview(client, source, ownerCurrent)
    }
}

@Composable
internal fun BiglyPublicSnapshot(reports: BiglyBtRpc.Reports, job: BiglyBtRpc.Job, ownerCurrent: () -> Boolean) {
    val hash = job.catalogIdentity?.v1 ?: return
    key(reports, job.nativeId, hash, TransferPrivacyPolicyStore.revision,
        TransferPrivacyRuntime.lifecycleRevision, RemoteCredentialLock.capture()) {
        val client = remember { BiglyBtLifecycleClient(reports, job) }
        PublicMagnetReview(client, SnapshotManifestV1.Source.BIGLYBT_MAGNET, ownerCurrent, hash to job.name) {
            require(it == hash)
            reports.snapshotMagnet(job)
        }
    }
}

@Composable
private fun PublicMagnetReview(client: TorrentClient, source: SnapshotManifestV1.Source, ownerCurrent: () -> Boolean,
    fixed: Pair<String, String>? = null, fetch: suspend (String) -> ClientAddSource? = client::transferSource
) {
    val context = LocalContext.current
    val guard = rememberGuardedSettingApply(client, ownerCurrent)
    val readingOwner = remember(guard) { guard.capture() }
    val scope = rememberCoroutineScope()
    var rows by remember(client) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var chosen by remember(client) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var busy by remember(client) { mutableStateOf(false) }
    var notice by remember(client) { mutableStateOf("") }
    var ready by remember(client) { mutableStateOf<Pair<Instant, ByteArray>?>(null) }
    val target = Modifier.heightIn(min = 48.dp)
    fun runRead(block: suspend (() -> Boolean) -> Unit) {
        val witness = readingOwner
        if (busy || !witness.current()) return
        busy = true
        notice = "Checking the selected client…"
        scope.launch {
            try {
                check(withTimeoutOrNull(45_000) { block { witness.current() } } != null)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = "Could not verify a public v1 transfer with trackers. Check the client and refresh the list."
                ready = null
            } finally { busy = false }
        }
    }
    val list = rows
    if (fixed == null) OutlinedButton(enabled = !busy, modifier = target, onClick = {
        if (list != null) {
            rows = null
            chosen = emptyMap()
            notice = ""
        } else runRead { current ->
            val jobs = client.torrents()
            require(jobs.size <= SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS &&
                jobs.distinctBy { it.hash }.size == jobs.size && current())
            rows = jobs.map { it.hash to it.name }
            notice = if (jobs.isEmpty()) "No transfers available." else ""
        }
    }) { Text(if (list == null) "Choose a transfer for a magnet snapshot" else "Close snapshot list") }
    if (!list.isNullOrEmpty() && readingOwner.current()) {
        Text("Choose one public v1 transfer. The client must confirm its magnet and metadata. " +
            "Tracker addresses can contain passkeys. No payload, folder or original .torrent is included.")
        SnapshotSelection(list, chosen, !busy) { selected ->
            chosen = selected.filterKeys { it !in chosen }
            notice = ""
        }
    }
    if (fixed != null) Text("A public v1 magnet snapshot can be opened in Add. Tracker addresses may contain " +
        "passkeys. No payload, folder or original .torrent is included.")
    val selection = fixed ?: chosen.entries.singleOrNull()?.toPair()
    if (selection != null && readingOwner.current()) {
        suspend fun prepare(at: Instant, current: () -> Boolean) =
            publicTransferSnapshot(source, selection, at, client::torrent, fetch, current)
        OutlinedButton(enabled = !busy, modifier = target, onClick = {
            runRead { current ->
                val at = Instant.now()
                val bytes = prepare(at, current)
                check(current())
                ready = at to bytes
                notice = ""
            }
        }) { Text("Review snapshot with tracker addresses") }
        ready?.let { reviewed ->
            AlertDialog(onDismissRequest = { if (!busy) ready = null },
                title = { Text("Share one magnet fallback?") },
                text = { Text("${selection.second}\n${selection.first}\n${reviewed.second.size} bytes\n" +
                    "This file includes the transfer name, v1 hash and tracker addresses that may contain passkeys. " +
                    "Choose a trusted app. Add needs peers to recover metadata and may fail.") },
                confirmButton = {
                    TextButton(enabled = !busy, onClick = {
                        runRead { current ->
                            fun same() = current() && ready === reviewed &&
                                (fixed == selection || chosen[selection.first] == selection.second)
                            check(prepare(reviewed.first, ::same).contentEquals(reviewed.second) && same())
                            OwnedDiagnosticShare.shareReviewed(context, "chunks-${source.wire.removeSuffix("-magnet")}-magnet.chunksnap",
                                reviewed.second, "application/octet-stream", "magnet snapshot", ::same)
                            ready = null
                            notice = "Opened sharing. Saving depends on the receiving app."
                        }
                    }) { Text("Share snapshot file") }
                }, dismissButton = {
                    TextButton(enabled = !busy, onClick = { ready = null }) { Text("Cancel") }
                })
        }
    }
    if (notice.isNotEmpty()) Text(notice)
}
