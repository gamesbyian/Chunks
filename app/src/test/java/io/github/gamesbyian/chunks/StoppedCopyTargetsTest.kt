package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientMagnets
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O013: a job copied from any client to aria2 or BiglyBT, where Chunks may only add. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoppedCopyTargetsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val receipts = ProtocolOperationReceiptOwner()

    @Before @After fun clear() {
        context.getSharedPreferences("chunks_transfer_moves_v1", Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Refuses a read before its session, as the real Add clients do. */
    private class Fake(override val kind: TorrentClientKind, private val sources: Map<String, ClientAddSource> = emptyMap(),
                       private val bound: Boolean = false) : TorrentClient {
        val jobs = sources.keys.associateWith { ClientRunState.DOWNLOADING }.toMutableMap()
        val adds = mutableListOf<ClientAddRequest>()
        private var opened = false
        override suspend fun session(): ClientSessionInfo {
            opened = true
            return ClientSessionInfo(kind, "1", "/d", if (!bound) ClientCapability.entries.toSet() else setOf(ClientCapability.ADD_TORRENT_FILE,
                ClientCapability.ADD_MAGNET, ClientCapability.ADD_STOPPED, ClientCapability.ADD_TO_DIRECTORY))
        }
        override suspend fun torrents() = jobs.keys.mapNotNull { torrent(it) }
        override suspend fun torrent(hash: String): ClientTorrent? {
            check(opened || !bound) { "read before its session" }
            return jobs[hash]?.let { ClientTorrent(hash, "Job", it, 1, 0, 0, 0, "/d") }
        }
        override suspend fun files(hash: String) = emptyList<ClientFile>()
        override suspend fun add(request: ClientAddRequest) {
            check(!request.startNow)
            adds += request
            jobs[request.source.infoHash] = ClientRunState.STOPPED
        }
        override suspend fun setStarted(hash: String, started: Boolean) = error("never started")
        override suspend fun remove(hash: String, deleteData: Boolean) { check(!deleteData); jobs -= hash }
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
        override suspend fun transferSource(hash: String) = sources[hash]
    }

    private fun profile(backend: RemoteBackendKind, id: String, add: () -> ClientOperations) = CombinedReadOnlyProtocolProfile(
        id, backend, "The $backend", 1, addOnly = add, inspect = { error("unused") })

    private fun copy(connections: Map<String, ProtocolMoveTarget>, target: ProtocolMoveTarget, hash: String, start: Boolean = true) =
        mutableListOf<ClientBatchResult>().also { lines -> runBlocking {
            copyClientJobs(context, receipts, listOf(ClientBatchJob(UnifiedTransferKey.of(EnvironmentId("source"), hash), "Job", true)),
                connections, target, start, { true }) { lines += it }
        } }

    @Test fun aRunningJobIsAddedStoppedAndMovedOnlyWhileTheCopyIsThere() {
        for (backend in listOf(RemoteBackendKind.ARIA2, RemoteBackendKind.BIGLYBT)) {
            clear()
            val hash = "ab".repeat(20)
            val source = Fake(TorrentClientKind.QBITTORRENT, mapOf(hash to ClientMagnets.build(hash, "Job", emptyList())))
            val held = Fake(TorrentClientKind.valueOf(backend.name), bound = true)
            val profiles = listOf(profile(backend, "add-only") { ClientOperations(held, 2, 1) },
                CombinedReadOnlyProtocolProfile("full", RemoteBackendKind.DELUGE, "Full", 1, operations = { error("unused") }, inspect = { error("unused") }))
            fun targets(allowed: Set<EnvironmentId>) = stoppedCopyTargets(profiles, allowed, emptyMap()) { true }
            assertTrue("a client this screen may not show is not offered", targets(emptySet()).isEmpty())
            val target = targets(setOf(EnvironmentId("add-only"), EnvironmentId("full"))).single()
            val connections = mapOf("source" to ProtocolMoveTarget("source", "Source") { ClientOperations(source, 2, 1) }, target.id to target)

            assertEquals(listOf("Copied to ${target.label}"), copy(connections, target, hash).map { it.text })
            assertEquals("only BiglyBT must be told its own folder", if (backend == RemoteBackendKind.BIGLYBT) "/d" else null,
                held.adds.single().directory)
            assertEquals("Not changed. Already on ${target.label}", copy(connections, target, hash).single().text)
            assertEquals(1, held.adds.size)

            val moves = finishableClientMoves(TransferMoveStore(context), connections)
            assertEquals(TransferMove.Stage.TARGET_VERIFIED, moves.single().first.stage)
            fun finish() = mutableListOf<ClientBatchResult>().also { lines -> runBlocking {
                finishClientMoves(context, receipts, reviewClientMoves(moves), { true }) { lines += it } } }
            held.jobs.clear()
            assertTrue(!finish().single().done && hash in source.jobs)
            held.jobs[hash] = ClientRunState.STOPPED
            assertTrue(finish().single().done && source.jobs.isEmpty())

            val back = ClientBatchJob(UnifiedTransferKey.of(EnvironmentId(target.id), hash), "Job", false)
            assertEquals("Its client cannot give its torrents to another one",
                clientBatchRefusal(back, connections, connections.getValue("source"), receipts))
        }
    }

    /** aria2 1.37.0 from CHUNKS_INTEROP_ARIA2_URL/SECRET. */
    @Test fun aLiveAria2ReceivesTheExactTorrentPausedAndLetsTheMoveFinish() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        assumeTrue("Only with an explicitly configured real client", url.isNotBlank())
        val login = RemoteCredentials(url, "", System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty())
        val rpc = Aria2Rpc(url, login.password)
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("chunks-copy-" + System.nanoTime().toString(36),
            listOf(TorrentMetainfoBuilder.Entry(listOf("a.bin"), 20_000) { ByteArray(20_000).inputStream() },
                TorrentMetainfoBuilder.Entry(listOf("in", "b.bin"), 5_000) { ByteArray(5_000).inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        val hash = built.infoHashV1
        val source = Fake(TorrentClientKind.TRANSMISSION, mapOf(hash to ClientAddSource.TorrentFile(built.torrent)))
        val id = RemoteBackendIdentity.of(RemoteBackendKind.ARIA2, url, "", null).value
        val target = stoppedCopyTargets(listOf(profile(RemoteBackendKind.ARIA2, id) {
            ClientOperations(Aria2Rpc(url, login.password).AddClient(id) { true }) }), setOf(EnvironmentId(id)), emptyMap()) { true }.single()
        val connections = mapOf("source" to ProtocolMoveTarget("source", "Source") { ClientOperations(source, 2, 1) }, id to target)
        try {
            assertEquals(listOf("Copied to ${target.label}"), copy(connections, target, hash).map { it.text })
            val job = rpc.inspectForCatalog().snapshot.torrents.single { it.infoHash == hash }
            assertEquals(Aria2Rpc.State.PAUSED, job.state)
            assertEquals(io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(built.torrent).name, job.name)
            assertEquals("Not changed. Already on ${target.label}", copy(connections, target, hash).single().text)
            val done = mutableListOf<ClientBatchResult>()
            finishClientMoves(context, receipts, reviewClientMoves(finishableClientMoves(TransferMoveStore(context), connections)), { true }) { done += it }
            assertTrue("$done", done.single().done && source.jobs.isEmpty())
            println("CHUNKS_ARIA2_COPY_TARGET: copied=paused repeated=false moved=true")
        } finally {
            rpc.inspectForCatalog().snapshot.torrents.filter { it.infoHash == hash }.forEach { discard(url, login.password, it.gid) }
        }
    }

    /** Only the job this test added. */
    private fun discard(url: String, secret: String, gid: String) = listOf("aria2.forceRemove", "aria2.removeDownloadResult").forEach { method ->
        val connection = java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write("""{"jsonrpc":"2.0","id":"1","method":"$method","params":["token:$secret","$gid"]}""".toByteArray()) }
        connection.responseCode
        Thread.sleep(300)
    }
}
