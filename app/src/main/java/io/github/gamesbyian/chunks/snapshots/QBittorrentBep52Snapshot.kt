package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Use the native locator only to fetch bytes. The archive key is the entire v2 digest. */
internal suspend fun captureQBittorrentBep52(
    rows: List<ClientTorrent>,
    reread: suspend () -> List<ClientTorrent>,
    fetch: suspend (String) -> ByteArray?,
    current: () -> Boolean,
    progress: (Int, Int) -> Unit
): Pair<ByteArray, List<SnapshotManifestV1.Bep52Inventory>> {
    fun registrations(list: List<ClientTorrent>) = list.also {
        require(it.size <= SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS)
    }.mapNotNull { job -> job.reportedBep52?.let { it to job.name } }.sortedBy { it.first.locator }
    val before = registrations(rows)
    val originals = linkedMapOf<String, ByteArray>()
    val inventory = mutableListOf<SnapshotManifestV1.Bep52Inventory>()
    var remaining = 32 * 1024 * 1024
    for ((index, entry) in before.withIndex()) {
        check(current())
        progress(index + 1, before.size)
        val (registration, name) = entry
        val bytes = fetch(registration.locator) ?: continue
        check(current())
        if (bytes.size > minOf(remaining, SnapshotArchiveV1.MAX_TORRENT_BYTES)) continue
        val preview = withContext(Dispatchers.Default) {
            try { TorrentMetainfoReader.reviewLocalFile(bytes) } catch (_: IllegalArgumentException) { null }
        } ?: continue
        if (preview.identity != registration.identity || preview.name != name) continue
        inventory += SnapshotManifestV1.Bep52Inventory(registration.identity, name, hasDefinition = true)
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
