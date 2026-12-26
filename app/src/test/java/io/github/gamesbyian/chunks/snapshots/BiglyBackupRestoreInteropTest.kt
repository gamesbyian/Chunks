package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ClientBatchResult
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O122 against a real BiglyBT. Hosted interop has none, so this runs only where one is configured. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class BiglyBackupRestoreInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_BIGLYBT_$name").orEmpty()

    /** BiglyBT takes no file choices with a new job, so a skipped file is reported as not restored. */
    @Test fun biglybt(): Unit = runBlocking {
        assumeTrue("Only with an explicitly configured real client", env("URL").isNotBlank())
        val rpc = BiglyBtRpc(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val ops = ClientOperations(BiglyBackupClient(rpc) { true }, readbackAttempts = 40, readbackDelayMillis = 250)
        val normal = SnapshotFilePriorities.Level.NORMAL
        val built = listOf(normal, SnapshotFilePriorities.Level.SKIP).map { first ->
            val name = "chunks-backup-" + System.nanoTime().toString(36)
            Triple(name, first, TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, listOf("a.bin", "b.bin").map { file ->
                TorrentMetainfoBuilder.Entry(listOf(file), 20_000) { ByteArray(20_000) { it.toByte() }.inputStream() }
            }, trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024)))
        }
        val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.LOCAL, built.map { (name, first, torrent) ->
                SnapshotManifestV1.Item(torrent.infoHashV1, name, SnapshotManifestV1.Recovery.METAINFO,
                    settings = SnapshotManifestV1.Settings(filePriorities = listOf(first, normal)))
            }.sortedBy { it.infoHashV1 }), built.associate { it.third.infoHashV1 to it.third.torrent }))
        val hashes = built.map { it.third.infoHashV1 }
        suspend fun mine() = rpc.transfers().let { now -> now to now.jobs.filter { it.catalogIdentity?.v1 in hashes } }
        val before = rpc.transfers().jobs.map { it.catalogIdentity }.toSet()
        try {
            val plan = ClientBackupPlan.read(archive, ops)
            assertEquals(hashes.toSet(), plan.missing.map { it.first }.toSet())
            val lines = mutableListOf<ClientBatchResult>()
            restoreBackupTo(ProtocolOperationReceiptOwner(), ops, "c".repeat(64), plan, hashes, requireNotNull(plan.defaultDirectory),
                { _, _ -> true }, { true }) { lines += it }
            println("CHUNKS_BACKUP_RESTORE: BIGLYBT ${lines.map { it.text }}")
            assertEquals(2, lines.size)
            assertTrue(lines.all { it.text.startsWith("Added stopped") })
            assertTrue(lines[1].text, "not restored" in lines[1].text)
            assertEquals(hashes.toSet(), mine().second.map { it.catalogIdentity?.v1 }.toSet())
            assertTrue(mine().second.all { it.notRunning })
            assertTrue(ClientBackupPlan.read(archive, ops).missing.isEmpty())
        } finally {
            for (hash in hashes) mine().let { (now, rows) ->
                rows.singleOrNull { it.catalogIdentity?.v1 == hash }?.let { row ->
                    withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                        BiglyBtLifecycleClient(rpc.Reports(now), row).remove(hash, deleteData = false)
                    }
                }
            }
        }
        assertEquals(before, rpc.transfers().jobs.map { it.catalogIdentity }.toSet())
    }
}
