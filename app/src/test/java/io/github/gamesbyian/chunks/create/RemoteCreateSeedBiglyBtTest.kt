package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.storage.LocalOpenSsh
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.SftpSeedUpload
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** O160: a real BiglyBT checks and starts an upload. Separate, because the hosted clients do not include BiglyBT. */
class RemoteCreateSeedBiglyBtTest {
    @get:Rule val temp = TemporaryFolder()
    private val first = ByteArray(700_001) { (it * 13 + it / 251).toByte() }
    private val second = ByteArray(90_000) { (it * 7).toByte() }
    private val entries = listOf(
        TorrentMetainfoBuilder.Entry(listOf("a.mkv"), first.size.toLong()) { first.inputStream() },
        TorrentMetainfoBuilder.Entry(listOf("Extras", "b.srt"), second.size.toLong()) { second.inputStream() })

    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_BIGLYBT_$name").orEmpty()
    private fun upload(server: LocalOpenSsh, root: File, name: String) = {
        SftpSeedUpload({ SftpDelivery.connect("127.0.0.1", server.port, server.user, server.pin, { _, _, _ -> null }, server.login,
            { true }, false) }, root.path, name, listOf(20L, 50L, 100L)) { true }
    }

    /** A BiglyBT queue may let the finished job wait for a place, so either running state is right. */
    @Test fun biglybtChecksTheUploadAndStartsIt(): Unit = runBlocking {
        assumeTrue("Real BiglyBT not configured", env("URL").isNotBlank())
        val rpc = io.github.gamesbyian.chunks.rpc.BiglyBtRpc(
            RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val disk = temp.newFolder("bigly").canonicalFile
        val named = TorrentMetainfoBuilder.Request("Show " + java.lang.Long.toString(System.nanoTime(), 36),
            entries, listOf(listOf("http://127.0.0.1:9/announce")), pieceLength = 32768)
        val made = TorrentMetainfoBuilder.build(named)
        LocalOpenSsh(temp.root).use { server ->
            server.untilReady { upload(server, disk, "probe")().close() }
            try {
                val outcome = RemoteCreateSeed.run(named, made, disk.path, "seed", upload(server, disk, "seed"),
                    ClientOperations(rpc.AddClient(null) { true }, 60, 500), { true }, pollMillis = 300) { _, _ -> }
                assertTrue("$outcome", outcome is RemoteCreateSeed.Outcome.Started && outcome.folder == "$disk/seed")
                val source = requireNotNull(createdPeerSource(rpc.AddClient(null) { true }, made, "BiglyBT", "127.0.0.1"))
                assertFalse(source.isPrivate)
                println("CHUNKS_CREATE_SEED: BIGLYBT uploaded=true verified=true seeding=${(outcome as RemoteCreateSeed.Outcome.Started).seeding}")
            } finally {
                suspend fun job() = rpc.transfers().let { now -> now.jobs.singleOrNull { it.catalogIdentity?.v1 == made.infoHashV1 }
                    ?.let { ClientOperations(io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient(rpc.Reports(now), it), 60, 500) } }
                kotlinx.coroutines.withContext(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence { true } +
                    io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary {}) {
                    job()?.setStarted(made.infoHashV1, false)
                    job()?.remove(made.infoHashV1, deleteData = false)
                }
            }
        }
    }
}
