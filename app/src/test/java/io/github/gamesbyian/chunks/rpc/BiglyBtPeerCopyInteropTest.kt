package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.ServerToLocalCopy
import java.io.File
import java.net.InetAddress
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * O204: a finished job of a real BiglyBT gives its files to this device, and stays as it is.
 * O027/O130/O186: while it runs, another job is added, confirmed and started, stopped and removed, its files kept.
 */
class BiglyBtPeerCopyInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_BIGLYBT_$name").orEmpty()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()

    @Test fun aFinishedBiglyBtJobIsCopiedToThisDevice(): Unit = runBlocking {
        assumeTrue("Only with an explicitly configured real client", env("URL").isNotBlank())
        val rpc = BiglyBtRpc(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        suspend fun <T> asOwner(block: suspend () -> T) =
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) { block() }
        // BiglyBT keeps a finished job queued unless it just downloaded it, so it first downloads from a seed announced here.
        val seed = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true))
        seed.start()
        val tracker = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        tracker.createContext("/") { exchange ->
            val port = seed.listenPort()
            val body = "d8:completei1e10:incompletei0e8:intervali60e5:peers6:".toByteArray() +
                byteArrayOf(127, 0, 0, 1, (port shr 8).toByte(), port.toByte()) + "e".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        tracker.start()
        val tiers = listOf(listOf("http://127.0.0.1:${tracker.address.port}/announce"))
        val name = "chunks-bigly-" + System.nanoTime()
        val files = listOf("a.bin" to 96 * 1024, "b.bin" to 70 * 1024 + 5)
            .associate { (file, size) -> file to ByteArray(size).also(SecureRandom()::nextBytes) }
        val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            files.map { (f, b) -> TorrentMetainfoBuilder.Entry(listOf(f), b.size.toLong()) { b.inputStream() } },
            trackerTiers = tiers, pieceLength = 16 * 1024))
        val hash = made.infoHashV1
        val parent = temp.newFolder("bigly")
        val origin = temp.newFolder("origin")
        File(origin, name).mkdirs()
        files.forEach { (f, b) -> File(origin, "$name/$f").writeBytes(b) }
        assertTrue(seed.addStopped(made.torrent, origin) !is LocalAddResult.Refused)
        seed.resume(hash)
        suspend fun client() = rpc.transfers().let { now ->
            BiglyBtLifecycleClient(rpc.Reports(now), now.jobs.single { it.catalogIdentity?.v1 == hash }) }
        suspend fun plan() = client().let { bigly -> ClientPeerCopy.plan(bigly, hash, "BiglyBT", "127.0.0.1",
            privacy = { bigly.privateTorrent(hash) }) { listOf(InetAddress.getByName(it)) } }
        val add = ClientOperations(rpc.AddClient(requireNotNull(rpc.transfers().instance)) { true }, 20, 250)
        val added = asOwner { add.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), parent.canonicalPath, false)) }
        assertTrue("$added", added is ClientOperationOutcome.Verified)
        try {
            assertTrue("an unfinished job cannot send", plan() is ServerToLocalCopy.Refused)
            val began = asOwner { ClientOperations(client(), 40, 500).setStarted(hash, true) }
            println("CHUNKS_DIAGNOSTIC: bigly_start ${began::class.simpleName} ${(began as? ClientOperationOutcome.Pending)?.reason}")
            assertTrue("$began", began is ClientOperationOutcome.Verified || began is ClientOperationOutcome.Pending)
            var planned = plan()
            for (i in 0 until 90) { if (planned is ServerToLocalCopy.Ready) break; delay(500); planned = plan() }
            assertTrue("$planned", planned is ServerToLocalCopy.Ready)
            // From here only BiglyBT has the files.
            seed.close()
            assertEquals(made.totalBytes, (planned as ServerToLocalCopy.Ready).bytes)
            val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true))
            engine.start()
            engine.use {
                val place = temp.newFolder("copy")
                assertTrue(engine.addMagnet(planned.magnet, place, autoStartAfterMetadata = true) !is LocalAddResult.Refused)
                for (i in 0 until 360) {
                    if (engine.status(hash)?.let { it.metadataKnown && it.progressPpm == 1_000_000 } == true) break
                    delay(250)
                }
                engine.flushCompletedForLibraryRead(hash)
                files.forEach { (f, b) -> assertTrue("$f bytes", File(place, "$name/$f").readBytes().contentEquals(b)) }
            }
            assertEquals(ClientRunState.SEEDING, client().torrent(hash)?.runState)
            // Beside the running seed: one document is added stopped, confirmed, then started by its own Add.
            val other = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("$name-2",
                listOf(TorrentMetainfoBuilder.Entry(listOf("$name-2"), 50_000L) { ByteArray(50_000) { 7 }.inputStream() }),
                trackerTiers = tiers, pieceLength = 16 * 1024))
            val second = ClientOperations(rpc.AddClient(requireNotNull(rpc.transfers().instance)) { true }, 40, 250)
            val begun = asOwner { second.add(ClientAddRequest(ClientAddSource.TorrentFile(other.torrent), parent.canonicalPath, true)) }
            println("CHUNKS_DIAGNOSTIC: bigly_add_start $begun ${(begun as? ClientOperationOutcome.Pending)?.reason}")
            assertTrue("$begun", begun is ClientOperationOutcome.Verified)
            suspend fun next() = rpc.transfers().let { now ->
                BiglyBtLifecycleClient(rpc.Reports(now), now.jobs.single { it.catalogIdentity?.v1 == other.infoHashV1 }) }
            assertEquals(ClientRunState.DOWNLOADING, next().torrent(other.infoHashV1)?.runState)
            val stopped = asOwner { ClientOperations(next(), 40, 250).setStarted(other.infoHashV1, false) }
            assertTrue("$stopped", stopped is ClientOperationOutcome.Verified)
            val removed = asOwner { ClientOperations(next(), 40, 250).remove(other.infoHashV1, deleteData = false) }
            assertTrue("$removed", removed is ClientOperationOutcome.Verified)
            assertEquals(ClientRunState.SEEDING, client().torrent(hash)?.runState)
            // Deleting files: a job that shares them is refused, the last one takes its files with it.
            val stoppedSeed = asOwner { ClientOperations(client(), 40, 250).setStarted(hash, false) }
            assertTrue("$stoppedSeed", stoppedSeed is ClientOperationOutcome.Verified)
            val folder = requireNotNull(client().torrent(hash)?.downloadDirectory)
            assertTrue(File(parent, "$name/a.bin").exists())
            val sharing = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                files.map { (f, b) -> TorrentMetainfoBuilder.Entry(listOf(f), b.size.toLong()) { b.inputStream() } },
                trackerTiers = tiers, pieceLength = 32 * 1024))
            val third = ClientOperations(rpc.AddClient(requireNotNull(rpc.transfers().instance)) { true }, 40, 250)
            val shared = asOwner { third.add(ClientAddRequest(ClientAddSource.TorrentFile(sharing.torrent), parent.canonicalPath, false)) }
            println("CHUNKS_DIAGNOSTIC: bigly_add_shared $shared")
            if (shared is ClientOperationOutcome.Verified) {
                val refused = asOwner { ClientOperations(client(), 40, 250).removeReviewedPayload(hash, folder) }
                assertEquals(ClientPayloadOverlap.SHARED, (refused as? ClientOperationOutcome.Refused)?.reason)
                val again = rpc.transfers()
                val copy = BiglyBtLifecycleClient(rpc.Reports(again), again.jobs.single { it.catalogIdentity?.v1 == sharing.infoHashV1 })
                assertTrue(asOwner { ClientOperations(copy, 40, 250).remove(sharing.infoHashV1, false) } is ClientOperationOutcome.Verified)
            }
            assertTrue("kept with the job that is left", File(parent, "$name/a.bin").exists())
            val deleted = asOwner { ClientOperations(client(), 40, 250).removeReviewedPayload(hash, folder) }
            assertTrue("$deleted", deleted is ClientOperationOutcome.Pending && deleted.registrationAbsent)
            for (i in 0 until 40) { if (!File(parent, "$name/a.bin").exists()) break; delay(250) }
            assertTrue(files.keys.none { File(parent, "$name/$it").exists() })
            println("CHUNKS_BIGLYBT_DELETE: shared_refused=${shared is ClientOperationOutcome.Verified} files_deleted=true")
            println("CHUNKS_BIGLYBT_BESIDE_RUNNING: added=true started=true stopped=true removed=true")
            println("CHUNKS_BIGLYBT_PEER_COPY: peer=${planned.peer} bytes_identical=true source_kept=true")
        } finally {
            if (rpc.transfers().jobs.any { it.catalogIdentity?.v1 == hash }) {
                asOwner { ClientOperations(client(), 20, 250).setStarted(hash, false) }
                asOwner { ClientOperations(client(), 20, 250).remove(hash, deleteData = false) }
            }
            tracker.stop(0)
            seed.close()
        }
    }
}
