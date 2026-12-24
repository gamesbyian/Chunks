package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ClientBatchResult
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O122 against real daemons: two missing definitions return stopped, one with its file choices. Removes only its own jobs. */
class ClientBackupRestoreInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)

    private fun journey(kind: RemoteBackendKind) = runBlocking {
        assumeTrue("Only with an explicitly configured real client", env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val client: TorrentClient = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            else -> DelugeClient(credentials, env(kind, "DAEMON_ID").ifBlank {
                DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() })
        }
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 250)
        val built = (1..2).map { n ->
            val name = "chunks-backup-$n-" + System.nanoTime().toString(36)
            name to TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, listOf("a.bin", "b.bin").map { file ->
                TorrentMetainfoBuilder.Entry(listOf(file), 20_000) { ByteArray(20_000) { (it * n).toByte() }.inputStream() }
            }, trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        }
        val hashes = built.map { it.second.infoHashV1 }
        val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.LOCAL, built.mapIndexed { n, (name, torrent) ->
                SnapshotManifestV1.Item(torrent.infoHashV1, name, SnapshotManifestV1.Recovery.METAINFO,
                    settings = SnapshotManifestV1.Settings(filePriorities = listOf(SnapshotFilePriorities.Level.SKIP,
                        SnapshotFilePriorities.Level.HIGH)).takeIf { n == 0 })
            }.sortedBy { it.infoHashV1 }), built.associate { it.second.infoHashV1 to it.second.torrent }))
        try {
            val before = client.torrents().map { it.hash }.toSet()
            val plan = ClientBackupPlan.read(archive, ops)
            assertEquals(hashes.toSet(), plan.missing.map { it.first }.toSet())
            val lines = mutableListOf<ClientBatchResult>()
            restoreBackupTo(ProtocolOperationReceiptOwner(), ops, "me", plan, hashes, requireNotNull(plan.defaultDirectory),
                { _, _ -> true }, { true }) { lines += it }
            assertEquals(listOf("Added stopped with its file choices", "Added stopped"), lines.map { it.text })
            assertEquals(before + hashes, client.torrents().map { it.hash }.toSet())
            hashes.forEach { assertEquals(ClientRunState.STOPPED, client.torrent(it)?.runState) }
            assertEquals(listOf(ClientFilePriority.SKIP, ClientFilePriority.HIGH), client.files(hashes[0]).sortedBy { it.index }.map { it.priority })
            assertTrue(ClientBackupPlan.read(archive, ops).missing.isEmpty())
            println("CHUNKS_BACKUP_RESTORE: ${kind.name} definitions=2 state=stopped choices=verified")
        } finally {
            hashes.forEach { if (client.torrent(it) != null) ops.remove(it, deleteData = false) }
        }
    }
}
