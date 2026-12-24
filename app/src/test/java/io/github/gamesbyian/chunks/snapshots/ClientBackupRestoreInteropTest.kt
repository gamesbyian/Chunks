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

    /** aria2 chooses files inside its own Add and has no levels, so High is reported as not restored. */
    @Test fun aria2(): Unit = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        assumeTrue("Only with an explicitly configured real client", url.isNotBlank())
        val rpc = Aria2Rpc(url, System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty())
        val ops = ClientOperations(rpc.AddClient("c".repeat(64)) { true }, readbackAttempts = 20, readbackDelayMillis = 250)
        val levels = listOf(SnapshotFilePriorities.Level.NORMAL, SnapshotFilePriorities.Level.HIGH)
        val built = levels.map { second ->
            val name = "chunks-backup-" + System.nanoTime().toString(36)
            Triple(name, second, TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, listOf("a.bin", "b.bin").map { file ->
                TorrentMetainfoBuilder.Entry(listOf(file), 20_000) { ByteArray(20_000) { it.toByte() }.inputStream() }
            }, trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024)))
        }
        val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.LOCAL, built.map { (name, second, torrent) ->
                SnapshotManifestV1.Item(torrent.infoHashV1, name, SnapshotManifestV1.Recovery.METAINFO,
                    settings = SnapshotManifestV1.Settings(filePriorities = listOf(SnapshotFilePriorities.Level.SKIP, second)))
            }.sortedBy { it.infoHashV1 }), built.associate { it.third.infoHashV1 to it.third.torrent }))
        val hashes = built.map { it.third.infoHashV1 }
        suspend fun jobs() = rpc.inspectForCatalog().snapshot.torrents
        val before = jobs().map { it.gid }.toSet()
        try {
            val plan = ClientBackupPlan.read(archive, ops)
            assertEquals(hashes.toSet(), plan.missing.map { it.first }.toSet())
            val lines = mutableListOf<ClientBatchResult>()
            restoreBackupTo(ProtocolOperationReceiptOwner(), ops, "c".repeat(64), plan, hashes, requireNotNull(plan.defaultDirectory),
                { _, _ -> true }, { true }) { lines += it }
            assertEquals(listOf("Added stopped with its file choices",
                "Added stopped. Its file choices were not restored. Check them before starting it"), lines.map { it.text })
            val added = jobs().filter { it.gid !in before }
            assertEquals(hashes.toSet(), added.map { it.infoHash }.toSet())
            assertTrue(added.all { it.state == Aria2Rpc.State.PAUSED })
            assertEquals(listOf(false, true), rpc.inspectFiles(added.single { it.infoHash == hashes[0] }).map { it.wanted })
            assertTrue(ClientBackupPlan.read(archive, ops).missing.isEmpty())
            println("CHUNKS_BACKUP_RESTORE: ARIA2 definitions=2 state=stopped choices=verified")
        } finally {
            jobs().filter { it.gid !in before && it.infoHash in hashes }.forEach { row ->
                val body = """{"jsonrpc":"2.0","id":"t","method":"aria2.forceRemove","params":["token:${System.getenv("CHUNKS_INTEROP_ARIA2_SECRET")}","${row.gid}"]}"""
                (java.net.URL(url).openConnection() as java.net.HttpURLConnection).run {
                    requestMethod = "POST"; doOutput = true
                    outputStream.use { it.write(body.toByteArray()) }
                    assertEquals(200, responseCode)
                }
            }
        }
    }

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
            restoreBackupTo(ProtocolOperationReceiptOwner(), ops, "c".repeat(64), plan, hashes, requireNotNull(plan.defaultDirectory),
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

    /**
     * O122/O177: a v2-only and a hybrid job return to a real qBittorrent by their complete identity, then take every
     * reviewed command. The daemon's queueing choice is put back.
     */
    @Test fun qbittorrentV2AndHybrid(): Unit = runBlocking {
        val kind = RemoteBackendKind.QBITTORRENT
        assumeTrue("Only with an explicitly configured real client", env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank())
        val client = QBittorrentClient(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 250)
        val version = ops.session().version
        assumeTrue("Not a version with complete identities", version in QBittorrentClient.fullIdentityVersions)
        val queueing = client.nativeQueue()?.queueing
        for (v2Only in listOf(true, false)) {
            val name = "chunks-full-" + System.nanoTime().toString(36)
            val torrent = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name, listOf("a.bin", "b.bin").map { file ->
                TorrentMetainfoBuilder.Entry(listOf(file), 20_000) { ByteArray(20_000) { it.toByte() }.inputStream() }
            }, trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024, hybrid = !v2Only), v2Only).torrent
            val identity = TorrentMetainfoReader.inspectV2(torrent).identity
            val stored = identity.storedIdentity()
            val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
                "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.QBITTORRENT, emptyList(),
                listOf(SnapshotManifestV1.Bep52Inventory(identity, name, hasDefinition = true,
                    filePriorities = listOf(SnapshotFilePriorities.Level.SKIP, SnapshotFilePriorities.Level.HIGH)))),
                mapOf(requireNotNull(identity.v2) to torrent)))
            try {
                val plan = ClientBackupPlan.read(archive, ops)
                assertEquals(listOf(stored to name), plan.missing)
                val lines = mutableListOf<ClientBatchResult>()
                restoreBackupTo(ProtocolOperationReceiptOwner(), ops, "c".repeat(64), plan, listOf(stored), requireNotNull(plan.defaultDirectory),
                    { _, _ -> true }, { true }) { lines += it }
                assertEquals("Added stopped with its file choices", lines.single().text)
                assertTrue(ClientBackupPlan.read(archive, ops).missing.isEmpty())
                val job = client.torrents().single { it.reportedBep52?.identity == identity }
                assertEquals(ClientRunState.STOPPED, job.runState)
                val registration = requireNotNull(job.reportedBep52)
                kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { }) {
                    fun verified(what: String, outcome: ClientOperationOutcome?) = assertTrue("$what: $outcome", outcome is ClientOperationOutcome.Verified)
                    assertEquals(listOf(ClientFilePriority.SKIP, ClientFilePriority.HIGH),
                        client.reviewReportedPriorities(registration)?.files?.map { it.priority })
                    verified("select", client.reviewReportedPriorities(registration)?.set(0, QBittorrentClient.WantedPriority.NORMAL))
                    verified("levels", client.setReportedFileLevels(registration, mapOf(0 to ClientFilePriority.HIGH, 1 to ClientFilePriority.NORMAL)) { true })
                    for (direction in QBittorrentClient.CapDirection.entries)
                        verified("limit", client.reviewReportedCap(registration, direction)?.apply(51_200))
                    val port: FullIdentityJobPort = client
                    val full = requireNotNull(port.fullJob(identity))
                    assertEquals(identity, TorrentMetainfoReader.inspectV2(requireNotNull(port.fullDefinition(full))).identity)
                    assertNotNull(client.reportedSeedingFacts(registration))
                    assertNotNull(client.readPieceMap(registration.locator, requireNotNull(version), registration))
                    if (queueing != false) setQueueing(client, false)
                    verified("start", client.setReportedStarted(registration, true))
                    verified("stop", client.setReportedStarted(registration, false))
                    verified("remove", port.removeFullJob(requireNotNull(port.fullJob(identity)), beforeWrite = {}))
                    assertNull(port.fullJob(identity))
                }
                println("CHUNKS_BACKUP_RESTORE: QBITTORRENT_${if (v2Only) "V2" else "HYBRID"} choices=verified lifecycle=verified")
            } finally {
                if (queueing != null && client.nativeQueue()?.queueing != queueing) setQueueing(client, queueing)
                client.torrents().filter { it.reportedBep52?.identity == identity }.forEach { client.remove(it.hash, deleteData = false) }
            }
        }
    }

    private suspend fun setQueueing(client: QBittorrentClient, on: Boolean) =
        client.setNativeQueue(requireNotNull(client.nativeQueue()), QueueField.QUEUEING, QueueTarget.Switch(on))
}
