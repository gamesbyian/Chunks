package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal fun io.github.gamesbyian.chunks.model.TorrentIdentity.snapshotLabel() =
    tr("snapshots.q_bittorrent_bep52_snapshot.v2", "{v1}v2 {requireNotNull}", (v1?.let { "v1 $it · " } ?: ""), requireNotNull(v2))

/** Use the native locator only to fetch bytes. The archive key is the entire v2 digest. */
internal suspend fun captureQBittorrentBep52(
    rows: List<ClientTorrent>,
    reread: suspend () -> List<ClientTorrent>,
    fetch: suspend (String) -> ByteArray?,
    current: () -> Boolean,
    files: (suspend (String) -> List<QBittorrentClient.SnapshotFile>)? = null,
    selected: Map<String, String>? = null,
    alias: ((io.github.gamesbyian.chunks.model.TorrentIdentity) -> String?)? = null,
    progress: (Int, Int) -> Unit
): Pair<ByteArray, List<SnapshotManifestV1.Bep52Inventory>> {
    fun registrations(list: List<ClientTorrent>) = list.also {
        require(it.size <= SnapshotInventoryCaptureV1.MAX_LISTED)
    }.mapNotNull { job -> job.reportedBep52?.let { it to job.name } }.sortedBy { it.first.locator }
    val before = registrations(rows)
    val requested = if (selected == null) before else before.filter { (registration, _) ->
        registration.identity.snapshotLabel() in selected
    }.also { matched ->
        require(selected.isNotEmpty() && matched.size == selected.size &&
            matched.associate { it.first.identity.snapshotLabel() to it.second } == selected)
    }
    val originals = linkedMapOf<String, ByteArray>()
    val inventory = mutableListOf<SnapshotManifestV1.Bep52Inventory>()
    var remainingFiles = SnapshotFilePriorities.MAX_TOTAL_FILES
    var remaining = 32 * 1024 * 1024
    for ((index, entry) in requested.withIndex()) {
        check(current())
        progress(index + 1, requested.size)
        val (registration, name) = entry
        val bytes = fetch(registration.locator) ?: continue
        check(current())
        if (bytes.size > minOf(remaining, SnapshotArchiveV1.MAX_TORRENT_BYTES)) continue
        val preview = withContext(Dispatchers.Default) {
            try { TorrentMetainfoReader.reviewLocalFile(bytes) } catch (_: IllegalArgumentException) { null }
        } ?: continue
        if (preview.identity != registration.identity || preview.name != name) continue
        val choices = if (files == null || remainingFiles < 2) null else try {
            check(current())
            val observed = files(registration.locator)
            withContext(Dispatchers.Default) {
                if (observed.size !in 2..remainingFiles || !SnapshotFilePriorities.bep52Files(
                        bytes, registration.identity, observed.map { SnapshotFilePriorities.File(it.index, it.path, it.size) }
                    )) return@withContext null
                observed.map { file ->
                    SnapshotFilePriorities.qBittorrentLevel(file.priority) ?: return@withContext null
                }.takeIf { levels -> levels.any { it != SnapshotFilePriorities.Level.SKIP } }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
        check(current())
        remainingFiles -= choices?.size ?: 0
        val display = if (alias == null) null else withContext(Dispatchers.IO) {
            alias(registration.identity)?.takeUnless { it == name }?.let(SnapshotManifestV1::validateAlias)
        }
        inventory += SnapshotManifestV1.Bep52Inventory(registration.identity, name, hasDefinition = true,
            displayAlias = display, filePriorities = choices)
        originals[requireNotNull(registration.identity.v2)] = bytes
        remaining -= bytes.size
    }
    check(current() && before == registrations(reread()) && current())
    if (inventory.isEmpty()) return ByteArray(0) to emptyList()
    val manifest = SnapshotManifestV1.Manifest("chunks-android", Instant.now().toString(),
        SnapshotManifestV1.Source.QBITTORRENT, emptyList(), inventory)
    return withContext(Dispatchers.Default) {
        val bytes = SnapshotManifestV1.encode(manifest, originals)
        bytes to SnapshotManifestV1.decode(bytes).manifest.bep52
    }
}
