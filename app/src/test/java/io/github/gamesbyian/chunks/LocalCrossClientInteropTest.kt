package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * Local ↔ remote job-only Move with REAL engines on both sides and real
 * piece-verified bytes crossing between them:
 *
 *  1. Local libtorrent verifies an existing payload, seeds it;
 *  2. Copy (exported metainfo) → the real remote client downloads every piece
 *     from Local via the loopback tracker; the separate retirement removes
 *     only the Local job (files kept);
 *  3. Move back: a fresh Local engine re-creates the job from the remote
 *     client's own export (or trackers magnet), downloads every piece from the
 *     remote client, and the remote job is retired (its files kept).
 *
 * Skipped per backend unless CHUNKS_INTEROP_<BACKEND>_URL/_PASS and
 * CHUNKS_INTEROP_TRACKER are set (tools/interop/start_local_clients.sh).
 * Transmission never dials a 127.0.0.0/8 peer, so its Local → remote download
 * needs separate addresses: tools/interop/separate_transmission.sh, which sets
 * CHUNKS_INTEROP_LOCAL_ADDRESS. Registration and source retirement do not need
 * a peer and have their own test.
 *
 * Prints no endpoint, credential, path or name. Plain JVM (real org.json),
 * so the engine's JVM no-follow read probe applies as in LocalTorrentEngineTest.
 */
class LocalCrossClientInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    @Test fun transmission(): Unit = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent(): Unit = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge(): Unit = journey(RemoteBackendKind.DELUGE)
    @Test fun rtorrent(): Unit = journey(RemoteBackendKind.RTORRENT)

    private fun env(kind: RemoteBackendKind, name: String) =
        System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    private fun remote(kind: RemoteBackendKind): TorrentClient {
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        return when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            RemoteBackendKind.DELUGE -> DelugeClient(credentials, env(kind, "DAEMON_ID").ifBlank {
                val ids = runBlocking { DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds() }
                require(ids.size == 1) { "Select one exact Deluge daemon" }
                ids.single()
            })
            RemoteBackendKind.BIGLYBT, RemoteBackendKind.ARIA2 -> error("Inventory-only client")
            RemoteBackendKind.RTORRENT -> RTorrentClientAdapter(RTorrentRemote(credentials))
        }
    }

    private class Device(val engine: LocalTorrentEngine, val place: File,
                         val fence: LocalScreenObservationRevision, val client: LocalTorrentClient,
                         val ops: ClientOperations) {
        fun observe() { fence.acceptObservation(fence.snapshot(), engine.list()) }
    }

    private fun device(name: String, existingPlace: File? = null): Device {
        val engine = LocalTorrentEngine(LocalEngineConfig(
            listenInterfaces = System.getenv("CHUNKS_INTEROP_LOCAL_ADDRESS").orEmpty().ifEmpty { "127.0.0.1" } + ":0",
            allowMultipleConnectionsPerIp = true
        )).also { it.start(); engines += it }
        val place = existingPlace ?: temp.newFolder(name).canonicalFile
        val fence = LocalScreenObservationRevision()
        val client = LocalTorrentClient({ engine }, places = object : LocalClientPlaces {
            override fun defaultDirectory() = place.path
            override fun resolve(directory: String?) =
                if (directory == null) place else LocalClientPlaces.within(listOf(place), directory)
        }, fence = LocalWriteFence.of(fence))
        // A magnet Start-on-Add is verified only after metadata arrives and payload starts.
        return Device(engine, place, fence, client, ClientOperations(client, 120, 500))
    }

    private suspend fun waitFor(what: String, timeoutMs: Long = 180_000, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!runCatching { condition() }.getOrDefault(false)) {
            check(System.currentTimeMillis() < deadline) { "Timed out: $what" }
            delay(250)
        }
    }

    private fun stage(kind: RemoteBackendKind, text: String) = println("CHUNKS_LOCAL_INTEROP: ${kind.name} $text")

    /** O013: the Move itself. No tracker, peer or payload takes part, so nothing here waits for a download. */
    @Test fun transmissionRegistersTheJobAndOnlyASeparateStepRetiresTheLocalOne(): Unit = runBlocking {
        val kind = RemoteBackendKind.TRANSMISSION
        val payloadDir = env(kind, "PAYLOAD_DIR")
        assumeTrue("Real ${kind.name} client not configured",
            env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank() && File(payloadDir).isDirectory)
        val remote = remote(kind)
        val remoteOps = ClientOperations(remote, 60, 500)
        for (start in listOf(false, true)) {
            val local = device("local-$start")
            val name = "chunks-local-move-" + System.nanoTime().toString(36)
            val files = linkedMapOf("one.bin" to ByteArray(260_000), "two/three.bin" to ByteArray(70_001))
            files.values.forEach(SecureRandom()::nextBytes)
            val root = File(local.place, name)
            for ((path, bytes) in files) File(root, path).apply { parentFile.mkdirs(); writeBytes(bytes) }
            val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()
            val hash = ClientAddSource.TorrentFile(torrent).infoHash
            fun sourceFilesKept() {
                assertEquals(files.keys, root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).path }.toSet())
                for ((path, bytes) in files) assertArrayEquals(bytes, File(root, path).readBytes())
            }
            try {
                val added = local.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent), null, startNow = false))
                assertTrue("$added", added is ClientOperationOutcome.Verified)
                local.observe()
                assertNull(remote.torrent(hash))
                val move = ClientJobTransfer(local.ops, local.client, remoteOps, remote, "local", "remote")

                // Registration: the exact job, in the chosen folder and run state, with none of the payload.
                val directory = File(payloadDir).canonicalPath
                val copied = move.copy(hash, directory, startOnTarget = start)
                assertTrue("$copied", copied is ClientJobTransfer.CopyResult.Copied)
                copied as ClientJobTransfer.CopyResult.Copied
                assertTrue(copied.viaMetainfo)
                val registered = requireNotNull(remote.torrent(hash))
                assertEquals(hash, registered.hash.lowercase())
                assertEquals(name, registered.name)
                assertEquals(directory, File(requireNotNull(registered.downloadDirectory)).canonicalPath)
                assertEquals(files.values.sumOf { it.size.toLong() }, registered.totalBytes)
                assertEquals(files.entries.map { "$name/${it.key}" to it.value.size.toLong() }.toSet(),
                    remote.files(hash).map { it.path to it.sizeBytes }.toSet())
                assertEquals(if (start) ClientRunState.DOWNLOADING else ClientRunState.STOPPED, registered.runState)
                assertEquals("no payload was handed over", 0L, registered.completedBytes)
                stage(kind, "registered start=$start remote_bytes=0")

                // Copy retires nothing, and only this Copy's own receipt can.
                assertNotNull("Copy alone keeps the Local job", local.client.torrent(hash))
                sourceFilesKept()
                val other = ClientJobTransfer(local.ops, local.client, remoteOps, remote, "local", "remote")
                assertTrue(other.retireSource(hash, copied) is ClientOperationOutcome.Refused)
                assertNotNull(local.client.torrent(hash))

                val retired = move.retireSource(hash, copied)
                assertTrue("$retired", retired is ClientOperationOutcome.Verified)
                assertNull(local.client.torrent(hash))
                sourceFilesKept()
                assertEquals("the remote job stays, still without payload", 0L, remote.torrent(hash)?.completedBytes)
                stage(kind, "Local job retired start=$start source_files=kept")
            } finally {
                runCatching { remoteOps.remove(hash, deleteData = true) }
                File(payloadDir, name).deleteRecursively()
            }
        }
    }

    private fun journey(kind: RemoteBackendKind): Unit = runBlocking {
        val tracker = System.getenv("CHUNKS_INTEROP_TRACKER").orEmpty()
        val payloadDir = env(kind, "PAYLOAD_DIR")
        assumeTrue("Real ${kind.name} client not configured",
            env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank() && tracker.isNotBlank() &&
                payloadDir.isNotBlank() && File(payloadDir).isDirectory)
        val remote = remote(kind)
        val remoteOps = ClientOperations(remote, 60, 500)
        val remoteCaps = remoteOps.session().capabilities

        // A unique random payload: its hash cannot collide with any existing job.
        val random = SecureRandom()
        val name = "chunks-local-interop-" + System.currentTimeMillis().toString(36) + "-" +
            Integer.toHexString(random.nextInt())
        val files = linkedMapOf(
            "one.bin" to ByteArray(260_000).also(random::nextBytes),
            "two/three.bin" to ByteArray(70_001).also(random::nextBytes))
        val remoteRoot = File(payloadDir, name)
        for ((path, bytes) in files) File(remoteRoot, path).apply { parentFile.mkdirs(); writeBytes(bytes) }
        val torrent = TorrentBuilder().path(remoteRoot).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker(tracker).generate().entry().bencode()
        val hash = ClientAddSource.TorrentFile(torrent).infoHash
        var remoteHasJob = false
        try {
            // 1. The real remote client hash-checks the payload already in its folder and seeds it.
            val seeded = remoteOps.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent),
                File(payloadDir).canonicalPath, startNow = true))
            remoteHasJob = seeded !is ClientOperationOutcome.Refused
            assertTrue("$seeded", seeded is ClientOperationOutcome.Verified || seeded is ClientOperationOutcome.Pending)
            waitFor("remote verified its payload and seeds") {
                val row = remote.torrent(hash)
                row?.runState == ClientRunState.SEEDING && row.completedBytes == row.totalBytes
            }
            stage(kind, "remote seeding verified")

            // 2. remote → Local job Move: Local downloads every piece from the remote client.
            val local = device("local")
            val inbound = ClientJobTransfer(remoteOps, remote, local.ops, local.client, "remote-" + kind.name, "local")
            val copied = inbound.copy(hash, null, startOnTarget = true)
            assertTrue("$copied", copied is ClientJobTransfer.CopyResult.Copied)
            local.observe()
            waitFor("Local downloaded every piece from the remote client") {
                local.client.torrent(hash)?.runState == ClientRunState.SEEDING
            }
            assertTrue(local.engine.flushCompletedForLibraryRead(hash))
            for ((path, bytes) in files) assertArrayEquals("bytes from the remote client",
                bytes, File(local.place, "$name/$path").readBytes())
            stage(kind, "Local completed all pieces from remote")
            assertNotNull("Copy alone keeps the remote job", remote.torrent(hash))
            val remoteRetired = inbound.retireSource(hash, copied as ClientJobTransfer.CopyResult.Copied)
            assertTrue("$remoteRetired", remoteRetired is ClientOperationOutcome.Verified)
            remoteHasJob = false
            assertNull(remote.torrent(hash))
            for ((path, bytes) in files) assertArrayEquals("job-only retirement keeps remote files",
                bytes, File(remoteRoot, path).readBytes())
            stage(kind, "remote job retired, its files kept")

            // 3. Local → remote job Move: the remote client re-downloads every piece from Local.
            // On loopback Transmission and rTorrent never dial; only the Local side can, and
            // the first engine remembers this remote endpoint as a seed (seeds don't dial
            // seeds). A fresh Local engine re-adds the job over the files it downloaded,
            // verifies every piece, seeds, and is the Move source.
            local.observe()
            assertTrue(local.ops.remove(hash, deleteData = false) is ClientOperationOutcome.Verified)
            val seeder = device("local-seeder", existingPlace = local.place)
            val reverified = seeder.ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent), null, startNow = false))
            assertTrue("$reverified", reverified is ClientOperationOutcome.Verified)
            seeder.observe()
            assertEquals("every existing piece verified", seeder.client.torrent(hash)?.totalBytes,
                seeder.client.torrent(hash)?.completedBytes)
            assertTrue(seeder.ops.setStarted(hash, true) is ClientOperationOutcome.Verified)
            seeder.observe()
            assertTrue(remoteRoot.deleteRecursively())
            val outbound = ClientJobTransfer(seeder.ops, seeder.client, remoteOps, remote, "local", "remote-" + kind.name)
            val back = outbound.copy(hash, File(payloadDir).canonicalPath, startOnTarget = true)
            assertTrue("$back", back is ClientJobTransfer.CopyResult.Copied)
            remoteHasJob = true
            assertTrue("Local exports its own metainfo", (back as ClientJobTransfer.CopyResult.Copied).viaMetainfo)
            var probes = 0
            waitFor("remote downloaded every piece from Local") {
                val row = remote.torrent(hash)
                if (probes++ % 40 == 0) stage(kind, "probe remote=${row?.runState}/${row?.completedBytes}/${row?.totalBytes} " +
                    "local=${seeder.engine.status(hash)?.let { "${it.state} peers=${it.peers} up=${it.payloadUploadedBytes}" }}")
                row != null && row.totalBytes != null && row.completedBytes == row.totalBytes
            }
            waitFor("remote payload flushed", 60_000) {
                files.all { (path, bytes) -> File(remoteRoot, path).let { it.isFile && it.readBytes().contentEquals(bytes) } }
            }
            stage(kind, "remote completed all pieces from Local")
            val localRetired = outbound.retireSource(hash, back)
            assertTrue("$localRetired", localRetired is ClientOperationOutcome.Verified)
            assertNull(seeder.client.torrent(hash))
            for ((path, bytes) in files) assertArrayEquals("job-only retirement keeps Local files",
                bytes, File(local.place, "$name/$path").readBytes())
            stage(kind, "Local job retired, its files kept")
        } finally {
            if (remoteHasJob) runCatching {
                remoteOps.remove(hash, deleteData = ClientCapability.REMOVE_WITH_DATA in remoteCaps)
            }
            remoteRoot.deleteRecursively()
        }
    }
}
