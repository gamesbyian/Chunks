package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.TransferAliasStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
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
import io.github.gamesbyian.chunks.l10n.tr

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

internal class ReviewedPublicSnapshot(
    val bytes: ByteArray, private val selection: Pair<String, String>, private val link: String
) {
    /** The encoded archive is already checked. Sharing requires a fresh, exact source comparison. */
    suspend fun matchesSource(
        read: suspend (String) -> ClientTorrent?, fetch: suspend (String) -> ClientAddSource?, current: () -> Boolean
    ): Boolean = readPublicMagnet(selection, read, fetch, current) == link
}

private suspend fun readPublicMagnet(
    selected: Pair<String, String>, read: suspend (String) -> ClientTorrent?,
    fetch: suspend (String) -> ClientAddSource?, current: () -> Boolean
): String {
    val (hash, name) = selected
    suspend fun verify() {
        check(current())
        val row = requireNotNull(read(hash))
        check(row.hash == hash && row.name == name && row.reportedBep52 == null && current())
    }
    verify()
    val magnet = requireNotNull(fetch(hash) as? ClientAddSource.Magnet)
    require(magnet.infoHash == hash)
    verify()
    return magnet.uri
}

internal suspend fun publicTransferSnapshot(
    source: SnapshotManifestV1.Source, selected: Pair<String, String>, created: Instant,
    read: suspend (String) -> ClientTorrent?, fetch: suspend (String) -> ClientAddSource?, current: () -> Boolean, alias: String? = null
): ReviewedPublicSnapshot {
    val (hash, name) = selected
    require(source.publicMagnetOnly)
    val link = readPublicMagnet(selected, read, fetch, current)
    val item = SnapshotManifestV1.Item(hash, name, SnapshotManifestV1.Recovery.MAGNET, link,
        settings = alias?.let { SnapshotManifestV1.Settings(displayAlias = it) })
    val manifest = SnapshotManifestV1.Manifest("chunks-android", created.toString(), source, listOf(item))
    return withContext(Dispatchers.Default) {
        val bytes = SnapshotManifestV1.encode(manifest, emptyMap())
        val checked = SnapshotManifestV1.decode(bytes)
        SnapshotAddDraft.Magnet.prepare(checked, checked.manifest.items.single(), includeAlias = alias != null)
        ReviewedPublicSnapshot(bytes, selected, link)
    }
}

@Composable
internal fun PublicTransferSnapshot(client: TorrentClient, aliasScope: String, ownerCurrent: () -> Boolean) {
    val source = when (client.kind) {
        TorrentClientKind.TRANSMISSION -> SnapshotManifestV1.Source.TRANSMISSION
        TorrentClientKind.DELUGE -> SnapshotManifestV1.Source.DELUGE
        else -> return
    }
    key(client, aliasScope, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision, RemoteCredentialLock.capture()) {
        PublicMagnetReview(client, source, ownerCurrent, aliasScope)
    }
}

@Composable
internal fun BiglyPublicSnapshot(reports: BiglyBtRpc.Reports, job: BiglyBtRpc.Job, aliasScope: String, ownerCurrent: () -> Boolean) {
    val hash = job.catalogIdentity?.v1 ?: return
    key(reports, aliasScope, job.nativeId, hash, TransferPrivacyPolicyStore.revision,
        TransferPrivacyRuntime.lifecycleRevision, RemoteCredentialLock.capture()) {
        val client = remember { BiglyBtLifecycleClient(reports, job) }
        PublicMagnetReview(client, SnapshotManifestV1.Source.BIGLYBT_MAGNET, ownerCurrent, aliasScope, hash to job.name) {
            require(it == hash)
            reports.snapshotMagnet(job)
        }
    }
}

private class ReviewedMagnet(val archive: ReviewedPublicSnapshot, val alias: String?, val revision: Int)

@Composable
private fun PublicMagnetReview(client: TorrentClient, source: SnapshotManifestV1.Source, ownerCurrent: () -> Boolean,
    aliasScope: String, fixed: Pair<String, String>? = null, fetch: suspend (String) -> ClientAddSource? = client::transferSource
) {
    val context = LocalContext.current
    val guard = rememberGuardedSettingApply(client, ownerCurrent)
    val readingOwner = remember(guard) { guard.capture() }
    val scope = rememberCoroutineScope()
    var rows by remember(client) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var chosen by remember(client) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var busy by remember(client) { mutableStateOf(false) }
    var notice by remember(client) { mutableStateOf("") }
    var ready by remember(client) { mutableStateOf<ReviewedMagnet?>(null) }
    val target = Modifier.heightIn(min = 48.dp)
    fun runRead(block: suspend (() -> Boolean) -> Unit) {
        val witness = readingOwner
        if (busy || !witness.current()) return
        busy = true
        notice = tr("snapshots.public_transfer_snapshot.checking_the_selected_client", "Checking the selected client…")
        scope.launch {
            try {
                check(withTimeoutOrNull(45_000) { block { witness.current() } } != null)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = tr("snapshots.public_transfer_snapshot.could_not_verify_a_public_v1_transfer",
                    "Could not verify a public v1 transfer with trackers. Check the client and refresh the list.")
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
            require(jobs.size <= SnapshotInventoryCaptureV1.MAX_LISTED &&
                jobs.distinctBy { it.hash }.size == jobs.size && current())
            rows = jobs.map { it.hash to it.name }
            notice = if (jobs.isEmpty()) tr("common.no_transfers_available", "No transfers available.") else ""
        }
    }) { Text(if (list == null) tr("snapshots.public_transfer_snapshot.choose_a_transfer_for_a_magnet_snapshot",
        "Choose a transfer for a magnet snapshot") else tr("snapshots.public_transfer_snapshot.close_snapshot_list",
        "Close snapshot list")) }
    if (!list.isNullOrEmpty() && readingOwner.current()) {
        Text(tr("snapshots.public_transfer_snapshot.choose_one_public_v1_transfer_the_client",
            "Choose one public v1 transfer. The client must confirm its magnet and metadata. Tracker addresses can contain passkeys. " +
            "No payload, folder or original .torrent is included."))
        SnapshotSelection(list, chosen, !busy) { selected ->
            chosen = selected.filterKeys { it !in chosen }
            notice = ""
        }
    }
    if (fixed != null) Text(tr("snapshots.public_transfer_snapshot.a_public_v1_magnet_snapshot_can_be",
        "A public v1 magnet snapshot can be opened in Add. Tracker addresses may contain passkeys. No payload, folder or original " +
        ".torrent is included."))
    val selection = fixed ?: chosen.entries.singleOrNull()?.toPair()
    if (selection != null && readingOwner.current()) {
        fun review(includeAlias: Boolean) {
            runRead { current ->
                val revision = TransferAliasStore.revision
                val alias = if (includeAlias) withContext(Dispatchers.IO) {
                    TransferAliasStore(context).get(aliasScope, selection.first)
                } else null
                if (includeAlias && alias == null) {
                    notice = tr("snapshots.public_transfer_snapshot.no_saved_chunks_display_name_for_this",
                        "No saved Chunks display name for this transfer. Review the tracker snapshot without a name override.")
                    return@runRead
                }
                fun valid() = current() && (!includeAlias || TransferAliasStore.revision == revision)
                val archive = publicTransferSnapshot(source, selection, Instant.now(), client::torrent, fetch, ::valid, alias)
                check(valid())
                ready = ReviewedMagnet(archive, alias, revision)
                notice = ""
            }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = !busy, modifier = place, onClick = { review(false) }) {
                Text(tr("snapshots.public_transfer_snapshot.review_snapshot_with_tracker_addresses",
                    "Review snapshot with tracker addresses"))
            }
            OutlinedButton(enabled = !busy, modifier = place, onClick = { review(true) }) {
                Text(tr("snapshots.public_transfer_snapshot.review_trackers_and_saved_chunks_display_name",
                    "Review trackers and saved Chunks display name"))
            }
        }
        val file = "chunks-${source.wire.removeSuffix("-magnet")}-magnet.chunksnap"
        SaveFileNotice(file)
        ready?.let { reviewed ->
            ReviewableAlertDialog(onDismissRequest = { if (!busy) ready = null },
                title = { Text(tr("snapshots.public_transfer_snapshot.export_one_magnet_fallback", "Export one magnet fallback?")) },
                text = { Text(tr("snapshots.public_transfer_snapshot.bytes_this_file_includes_the_transfer_name",
                    "{second}\n{selectionFirst}\n{archiveBytesCount} bytes\n{alias}This file includes the transfer name, v1 hash and " +
                    "tracker addresses that may contain passkeys. Choose a trusted place or app. Add needs peers to recover metadata " +
                    "and may fail.",
                    selection.second, selection.first, reviewed.archive.bytes.size, reviewed.alias?.let { tr("snapshots.public_transfer_snapshot.saved_chunks_display_name",
                        "Saved Chunks display name · {value}\n",
                        it) }.orEmpty())) },
                confirmButton = {
                    for (toFile in listOf(true, false)) TextButton(enabled = !busy, onClick = {
                        runRead { current ->
                            fun same() = current() && ready === reviewed &&
                                (reviewed.alias == null || TransferAliasStore.revision == reviewed.revision) &&
                                (fixed == selection || chosen[selection.first] == selection.second)
                            check(same())
                            if (reviewed.alias != null) check(withContext(Dispatchers.IO) {
                                TransferAliasStore(context).get(aliasScope, selection.first)
                            } == reviewed.alias)
                            check(reviewed.archive.matchesSource(client::torrent, fetch, ::same) && same())
                            if (toFile) SaveFile.start(context, file, "application/octet-stream", reviewed.archive.bytes)
                            else OwnedDiagnosticShare.shareReviewed(context, file, reviewed.archive.bytes, "application/octet-stream", tr("snapshots.public_transfer_snapshot.magnet_snapshot",
                                "magnet snapshot"), ::same)
                            ready = null
                            notice = if (toFile) "" else tr("common.opened_sharing_saving_depends_on_the_receiving",
                                "Opened sharing. Saving depends on the receiving app.")
                        }
                    }) { Text(if (toFile) tr("common.save_file", "Save file") else tr("common.share_snapshot_file", "Share snapshot file")) }
                }, dismissButton = {
                    TextButton(enabled = !busy, onClick = { ready = null }) { Text(tr("common.cancel", "Cancel")) }
                })
        }
    }
    if (notice.isNotEmpty()) Text(notice)
}
