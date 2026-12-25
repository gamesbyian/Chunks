package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ClientBatchResult
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O122 against a real aria2. Hosted interop has no aria2, so this runs only where one is configured. */
class Aria2BackupRestoreInteropTest {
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
        val link = ByteArray(20).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.LOCAL, built.map { (name, second, torrent) ->
                SnapshotManifestV1.Item(torrent.infoHashV1, name, SnapshotManifestV1.Recovery.METAINFO,
                    settings = SnapshotManifestV1.Settings(filePriorities = listOf(SnapshotFilePriorities.Level.SKIP, second)))
            }.plus(SnapshotManifestV1.Item(link, "chunks-backup-link", SnapshotManifestV1.Recovery.MAGNET,
                "magnet:?xt=urn:btih:$link&dn=chunks-backup-link&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce")).sortedBy { it.infoHashV1 }), built.associate { it.third.infoHashV1 to it.third.torrent }))
        val hashes = built.map { it.third.infoHashV1 } + link
        suspend fun jobs() = rpc.inspectForCatalog().snapshot.torrents
        val before = jobs().map { it.gid }.toSet()
        try {
            val plan = ClientBackupPlan.read(archive, ops)
            assertEquals(hashes.toSet(), plan.missing.map { it.first }.toSet())
            val lines = mutableListOf<ClientBatchResult>()
            restoreBackupTo(ProtocolOperationReceiptOwner(), ops, "c".repeat(64), plan, hashes, requireNotNull(plan.defaultDirectory),
                { _, _ -> true }, { true }) { lines += it }
            assertEquals(listOf("Added stopped with its file choices",
                "Added stopped. Its file choices were not restored. Check them before starting it",
                "Added stopped as a magnet. It has no file list until you start it"), lines.map { it.text })
            val added = jobs().filter { it.gid !in before }
            assertEquals(hashes.toSet(), added.map { it.infoHash }.toSet())
            assertTrue(added.all { it.state == Aria2Rpc.State.PAUSED })
            assertEquals(listOf(false, true), rpc.inspectFiles(added.single { it.infoHash == hashes[0] }).map { it.wanted })
            assertTrue(ClientBackupPlan.read(archive, ops).missing.isEmpty())
            println("CHUNKS_BACKUP_RESTORE: ARIA2 definitions=2 magnets=1 state=stopped choices=verified")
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
}
