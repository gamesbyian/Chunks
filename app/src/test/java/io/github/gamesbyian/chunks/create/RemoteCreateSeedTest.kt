package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.storage.LocalOpenSsh
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.SftpSeedUpload
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The production upload against a real OpenSSH server; the client checks the bytes that actually arrived. */
class RemoteCreateSeedTest {
    @get:Rule val temp = TemporaryFolder()

    private val first = ByteArray(700_001) { (it * 13 + it / 251).toByte() }
    private val second = ByteArray(90_000) { (it * 7).toByte() }
    private fun request(b: ByteArray = second, size: Int = second.size) = TorrentMetainfoBuilder.Request("My show", listOf(
        TorrentMetainfoBuilder.Entry(listOf("a.mkv"), first.size.toLong()) { first.inputStream() },
        TorrentMetainfoBuilder.Entry(listOf("Extras", "b.srt"), size.toLong()) { b.inputStream() },
        TorrentMetainfoBuilder.Entry(listOf("Extras", "empty"), 0) { ByteArray(0).inputStream() }), pieceLength = 32768)

    /** Its folder is [disk]; a check hashes whatever is there. */
    private inner class DiskClient(val seen: String, val disk: File,
                                   override val kind: TorrentClientKind = TorrentClientKind.TRANSMISSION) : TorrentClient {
        override val actionEnvironment = "profile"
        override val verifiesPayloadDeletionOnReturn = false
        override val provesNoSharedPayloadBeforeDelete = false
        override val observesRecheckCompletionOnReturn = false
        var row: ClientTorrent? = null
        var add: (ClientAddRequest) -> Unit = {}
        var starts = 0
        var runsToCheck = false
        private lateinit var torrent: ClientAddSource.TorrentFile
        override suspend fun session() = ClientSessionInfo(kind, "1", seen, ClientCapability.entries.toSet(), ClientFilePriority.entries.toSet())
        override suspend fun torrents() = listOfNotNull(row)
        override suspend fun torrent(hash: String) = row?.takeIf { it.hash == hash }
        override suspend fun files(hash: String) = emptyList<ClientFile>()
        override suspend fun add(request: ClientAddRequest) {
            assertFalse(request.startNow)
            torrent = request.source as ClientAddSource.TorrentFile
            add.invoke(request)
            row = ClientTorrent(torrent.infoHash, "x", ClientRunState.STOPPED, torrent.preview.sizeBytes, 0, 0, 0, request.directory)
        }
        override suspend fun recheck(hash: String) {
            val now = requireNotNull(row)
            val root = File(disk, requireNotNull(now.downloadDirectory).removePrefix(seen))
            val bytes = torrent.preview.files.map { File(root, it.path) }.map { if (it.isFile) it.readBytes() else ByteArray(0) }
                .fold(ByteArray(0)) { all, next -> all + next }
            val good = TorrentMetainfoBuilder.build(request()).torrent.contentEquals(torrent.bytes) &&
                MessageDigest.isEqual(MessageDigest.getInstance("SHA-1").digest(bytes),
                    MessageDigest.getInstance("SHA-1").digest(first + second))
            row = now.copy(completedBytes = if (good) now.totalBytes else 1,
                runState = if (runsToCheck) ClientRunState.SEEDING else now.runState)
        }
        override suspend fun setStarted(hash: String, started: Boolean) {
            starts++
            row = row?.copy(runState = ClientRunState.SEEDING)
        }
        override suspend fun remove(hash: String, deleteData: Boolean) = error("never")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("never")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("never")
    }

    private fun LocalOpenSsh.upload(root: File, name: String, current: () -> Boolean = { true }) = {
        SftpSeedUpload({ connection().also { live = it } }, root.path, name, listOf(20L, 50L, 100L), current)
    }
    private var live: net.schmizz.sshj.SSHClient? = null
    private fun LocalOpenSsh.connection() =
        SftpDelivery.connect("127.0.0.1", port, user, pin, { _, _, _ -> null }, login, { true }, false)

    @Test fun aDroppedConnectionContinuesInTheSameFilesAndAGoneServerLeavesNothingClaimed() = runBlocking {
        LocalOpenSsh(temp.root).use { server ->
            val disk = temp.newFolder("disk")
            server.untilReady { server.upload(disk, "probe")().close() }
            val made = TorrentMetainfoBuilder.build(request())
            val client = DiskClient("/downloads", disk)
            suspend fun run(name: String, progress: (RemoteCreateSeed.Step, Long) -> Unit) = RemoteCreateSeed.run(request(), made,
                "/downloads", name, server.upload(disk, name), ops(client), { true }, pollMillis = 5, progress = progress)
            val asked = mutableListOf<Pair<TransferActionKind, TransferActionResult>>()
            val before = TransferActionLog.sink
            TransferActionLog.sink = object : TransferActionLog.Sink {
                override fun requested(environment: String, identity: String, kind: TransferActionKind, origin: TransferActionOrigin): Long {
                    assertEquals(listOf("profile", TransferActionOrigin.PERSON), listOf(environment, origin))
                    asked += kind to TransferActionResult.REQUESTED
                    return asked.lastIndex.toLong()
                }
                override fun settled(id: Long, result: TransferActionResult) { asked[id.toInt()] = asked[id.toInt()].first to result }
            }
            val drops = ArrayDeque(listOf(200_000L, 600_000L, 710_000L))
            var latest = 0L
            assertEquals(RemoteCreateSeed.Outcome.Started("/downloads/dropped", true), run("dropped") { step, sent ->
                latest = sent
                if (step == RemoteCreateSeed.Step.UPLOADING && drops.isNotEmpty() && sent > drops.first()) {
                    drops.removeFirst()
                    live!!.disconnect()
                }
            })
            TransferActionLog.sink = before
            assertTrue("every drop happened, last progress $latest", drops.isEmpty())
            assertEquals(listOf(TransferActionKind.ADD, TransferActionKind.RECHECK, TransferActionKind.START), asked.map { it.first })
            assertEquals(listOf(TransferActionResult.VERIFIED, TransferActionResult.ACCEPTED, TransferActionResult.VERIFIED), asked.map { it.second })
            assertArrayEquals(first, File(disk, "dropped/My show/a.mkv").readBytes())
            assertArrayEquals(second, File(disk, "dropped/My show/Extras/b.srt").readBytes())

            client.row = null
            var closed = false
            val gone = run("gone") { _, sent -> if (sent > 300_000 && !closed) { closed = true; server.close(); live!!.disconnect() } }
            assertTrue("$gone", gone is RemoteCreateSeed.Outcome.Refused && gone.leftover == "/downloads/gone")
            assertNull("nothing was added", client.row)
        }
    }

    private fun ops(client: TorrentClient) = ClientOperations(client, readbackAttempts = 20, readbackDelayMillis = 50)

    @Test fun filesArriveInANewFolderAndOnlyACompleteCheckIsStarted() = runBlocking {
        LocalOpenSsh(temp.root).use { server ->
            val disk = temp.newFolder("disk")
            val kept = File(disk, "My show").apply { mkdir() }.resolve("a.mkv").apply { writeText("someone else's") }
            server.untilReady { server.upload(disk, "probe")().close() }
            val made = TorrentMetainfoBuilder.build(request())
            val client = DiskClient("/downloads", disk)
            suspend fun run(name: String, request: TorrentMetainfoBuilder.Request = request(), current: () -> Boolean = { true },
                            progress: (RemoteCreateSeed.Step, Long) -> Unit = { _, _ -> }) =
                RemoteCreateSeed.run(request, made, "/downloads", name, server.upload(disk, name, current), ops(client), current,
                    pollMillis = 5, progress = progress)

            assertEquals(RemoteCreateSeed.Outcome.Started("/downloads/one", true), run("one"))
            assertArrayEquals(first, File(disk, "one/My show/a.mkv").readBytes())
            assertArrayEquals(second, File(disk, "one/My show/Extras/b.srt").readBytes())
            assertEquals(0L, File(disk, "one/My show/Extras/empty").length())
            assertEquals("a registered torrent is never added again", RemoteCreateSeed.Outcome.Refused(
                "This torrent is already in that client."), run("two"))
            assertFalse(File(disk, "two").exists())

            // The folder name is taken: nothing inside it is touched.
            client.row = null
            File(disk, "taken").mkdir()
            File(disk, "taken/x").writeText("keep")
            assertTrue(run("taken") is RemoteCreateSeed.Outcome.Refused)
            assertEquals(listOf("x"), File(disk, "taken").list()?.toList())

            // Changed, shorter and stopped uploads never reach the client, or never start there.
            assertTrue(run("short", request(second.copyOf(10))) is RemoteCreateSeed.Outcome.Refused)
            assertFalse(File(disk, "short").exists())
            var go = true
            assertTrue(run("stopped", current = { go }) { _, sent -> if (sent > 300_000) go = false } is RemoteCreateSeed.Outcome.Refused)
            assertFalse(File(disk, "stopped").exists())
            assertNull(client.row)
            assertTrue(run("changed", request(second.clone().also { it[5]++ })) is RemoteCreateSeed.Outcome.Review)
            assertEquals(ClientRunState.STOPPED, client.row?.runState)
            assertEquals(1, client.starts)

            // A refused Add tidies up. A lost reply keeps the files and says so.
            client.row = null
            client.add = { throw ClientRefusedException("No room") }
            assertEquals(RemoteCreateSeed.Outcome.Refused("No room"), run("refused"))
            assertFalse(File(disk, "refused").exists())
            client.add = { throw ClientWriteUncertainException("lost") }
            assertTrue(run("lost") is RemoteCreateSeed.Outcome.Review)
            assertArrayEquals(first, File(disk, "lost/My show/a.mkv").readBytes())
            assertEquals(1, client.starts)
            assertEquals("someone else's", kept.readText())
        }
    }

    /** Deluge and qBittorrent run a stopped job to check it, and stop it again only after the check has finished. */
    @Test fun onlyAClientThatRunsAJobToCheckItMayLeaveAJobRunningFromItsOwnCheckAndOnlyForAMoment() = runBlocking {
        LocalOpenSsh(temp.root).use { server ->
            val disk = temp.newFolder("disk")
            server.untilReady { server.upload(disk, "probe")().close() }
            val made = TorrentMetainfoBuilder.build(request())
            val stopped = ClientRunState.STOPPED
            val seeding = ClientRunState.SEEDING
            var folder = 0
            /** The job runs after its check. [then] is what each later read says, and whether it is complete; the last one stays. */
            suspend fun run(kind: TorrentClientKind, limit: Long, vararg then: Pair<ClientRunState, Boolean>): Pair<RemoteCreateSeed.Outcome, Int> {
                val client = DiskClient("/downloads", disk, kind).apply { runsToCheck = true }
                val name = "run${folder++}"
                var reads = 0
                val outcome = RemoteCreateSeed.run(request(), made, "/downloads", name, server.upload(disk, name), ops(client),
                    { true }, pollMillis = 5, runOnLimitMillis = limit) { step, _ ->
                    // The first report precedes the check; each later one follows a read.
                    if (step == RemoteCreateSeed.Step.CHECKING && reads++ > 0) {
                        val (state, whole) = then[minOf(reads - 2, then.size - 1)]
                        client.row = client.row?.let { it.copy(runState = state, completedBytes = if (whole) it.totalBytes else 1) }
                    }
                }
                return outcome to client.starts
            }
            fun reason(result: Pair<RemoteCreateSeed.Outcome, Int>): String {
                assertEquals("no Start was sent", 0, result.second)
                return (result.first as RemoteCreateSeed.Outcome.Review).reason
            }
            val deluge = TorrentClientKind.DELUGE
            for (kind in listOf(deluge, TorrentClientKind.QBITTORRENT)) {
                val started = RemoteCreateSeed.Outcome.Started("/downloads/run$folder", true) to 1
                assertEquals("many quick reads are still only a moment, and late figures are waited for", started, run(kind, 60_000,
                    seeding to true, seeding to true, seeding to true, seeding to true, stopped to false, stopped to false, stopped to true))
            }
            assertTrue("started by something else" in reason(run(deluge, 50, seeding to true)))
            val incomplete = reason(run(deluge, 60_000, ClientRunState.DOWNLOADING to false, stopped to false))
            assertTrue(incomplete, "did not confirm every piece" in incomplete && "nothing was downloaded" !in incomplete && "is stopped" !in incomplete)
            assertTrue("no other client runs a job to check it",
                "started by something else" in reason(run(TorrentClientKind.TRANSMISSION, 60_000, stopped to true)))
        }
    }

    @Test fun seedProbeStopsAtItsDeadlineAndCancellationClosesThePeer() = runBlocking {
        val address = InetAddress.getLoopbackAddress()
        val hash = "ab".repeat(20)
        for (cancel in listOf(false, true)) {
            ServerSocket(0, 1, address).use { listener ->
                listener.soTimeout = 6_000
                val introduced = CompletableDeferred<Unit>()
                val closed = async(Dispatchers.IO) {
                    listener.accept().use { peer ->
                        peer.soTimeout = 6_000
                        val input = DataInputStream(peer.getInputStream())
                        val greeting = ByteArray(68).also(input::readFully)
                        peer.getOutputStream().write(greeting)
                        introduced.complete(Unit)
                        input.read() == -1
                    }
                }
                val check = async {
                    SeedHandshake.ask(address, listener.localPort, hash, 10, if (cancel) 10_000 else 1_500)
                }
                withTimeout(5_000) {
                    introduced.await()
                    if (cancel) check.cancelAndJoin()
                    else assertEquals(SeedHandshake.Answer.SERVES, check.await())
                    assertTrue("The peer received EOF after the observation retired", closed.await())
                }
            }
        }
    }

    @Test fun seedProbeReadsTheCompleteBitfieldAndIgnoresSpareBits() = runBlocking {
        val address = InetAddress.getLoopbackAddress()
        for ((end, expected) in listOf(0xc0 to SeedHandshake.Answer.WHOLE, 0x80 to SeedHandshake.Answer.PARTIAL)) {
            ServerSocket(0, 1, address).use { listener ->
                listener.soTimeout = 6_000
                val peer = async(Dispatchers.IO) {
                    listener.accept().use { socket ->
                        socket.soTimeout = 6_000
                        val greeting = ByteArray(68).also(DataInputStream(socket.getInputStream())::readFully)
                        DataOutputStream(socket.getOutputStream()).apply {
                            write(greeting)
                            writeInt(0)
                            writeInt(2)
                            writeByte(1)
                            writeByte(7)
                            writeInt(3)
                            writeByte(5)
                            writeByte(0xff)
                            writeByte(end)
                            flush()
                        }
                    }
                }
                assertEquals(expected, SeedHandshake.ask(address, listener.localPort, "ab".repeat(20), 10))
                peer.await()
            }
        }
    }

    @Test fun aRealTransmissionVerifiesAndSeedsTheUpload(): Unit = runBlocking {
        val binary = File("/usr/bin/transmission-daemon")
        assumeTrue("Needs transmission-daemon", binary.canExecute())
        LocalOpenSsh(temp.root).use { server ->
            val disk = temp.newFolder("disk")
            val rpc = ServerSocket(0).use { it.localPort }
            val peer = ServerSocket(0).use { it.localPort }
            val daemon = ProcessBuilder(binary.path, "-f", "-g", temp.newFolder("daemon").path, "-w", disk.path, "-p", "$rpc",
                "-r", "127.0.0.1", "-P", "$peer", "-O", "-Y", "-M", "-u", "u", "-v", "p", "-t")
                .redirectErrorStream(true).redirectOutput(File(temp.root, "daemon.log")).start()
            try {
                val client = TransmissionClient(RemoteCredentials("http://127.0.0.1:$rpc/transmission/rpc", "u", "p"))
                server.untilReady { runBlocking { client.session() } }
                val made = TorrentMetainfoBuilder.build(request())
                val steps = LinkedHashSet<RemoteCreateSeed.Step>()
                val outcome = RemoteCreateSeed.run(request(), made, disk.path, "real", server.upload(disk, "real"), ops(client), { true },
                    pollMillis = 200) { step, _ -> steps += step }
                assertEquals(RemoteCreateSeed.Outcome.Started("${disk.path}/real", true), outcome)
                assertEquals(RemoteCreateSeed.Step.entries.toSet(), steps)
                val row = requireNotNull(client.torrent(made.infoHashV1))
                assertEquals(ClientRunState.SEEDING, row.runState)
                assertEquals(made.totalBytes, row.completedBytes)
                val here = java.net.InetAddress.getByName("127.0.0.1")
                val hash = made.infoHashV1.lowercase()
                assertEquals(SeedHandshake.Answer.WHOLE, SeedHandshake.ask(here, peer, hash, made.pieceCount))
                assertEquals("another torrent is not served", SeedHandshake.Answer.NONE,
                    SeedHandshake.ask(here, peer, "ab".repeat(20), made.pieceCount, 2_000))
                assertEquals("SSH is not a peer", SeedHandshake.Answer.OTHER, SeedHandshake.ask(here, server.port, hash, made.pieceCount, 2_000))
                val target = RemoteSeedTarget("t", "Transmission", { true }, { true }, { ops(client) }) {
                    createdPeerSource(client, it, "Transmission", "127.0.0.1") }
                val said = askSeed(made, target)
                assertTrue(said, said.startsWith("Transmission answered this device at 127.0.0.1:$peer and offers every piece"))
                client.setStarted(made.infoHashV1, false)
                server.untilReady { runBlocking { if (askSeed(made, target).contains("not running")) true else null } }
            } finally { daemon.destroy(); daemon.waitFor(10, TimeUnit.SECONDS) }
        }
    }

    private fun env(kind: String, name: String) = System.getenv("CHUNKS_INTEROP_${kind}_$name").orEmpty()

    @Test fun qbittorrentSeedsTheUploadAndAnswersAsAPeer() = interop("QBITTORRENT") {
        io.github.gamesbyian.chunks.rpc.QBittorrentClient(it) }
    @Test fun delugeSeedsTheUploadAndAnswersAsAPeer() = interop("DELUGE") {
        io.github.gamesbyian.chunks.rpc.DelugeClient(it, env("DELUGE", "DAEMON_ID").ifBlank {
            io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc(it, "unselected").registeredDaemonIds().single() }) }
    @Test fun rtorrentSeedsTheUploadAndAnswersAsAPeer() = interop("RTORRENT") {
        io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(io.github.gamesbyian.chunks.rpc.RTorrentRemote(it)) }

    /** The daemons of tools/interop/start_local_clients.sh; skipped when they are not running. */
    private fun interop(kind: String, connect: suspend (RemoteCredentials) -> TorrentClient): Unit = runBlocking {
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank() && env(kind, "PAYLOAD_DIR").isNotBlank())
        val disk = File(env(kind, "PAYLOAD_DIR")).canonicalFile
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val client = connect(credentials)
        val named = request().let { base -> TorrentMetainfoBuilder.Request("Show " + java.lang.Long.toString(System.nanoTime(), 36),
            base.entries, listOf(listOf("http://127.0.0.1:9/announce")), pieceLength = 32768) }
        val made = TorrentMetainfoBuilder.build(named)
        val folder = "seed-" + made.infoHashV1.take(8)
        LocalOpenSsh(temp.root).use { server ->
            server.untilReady { server.upload(disk, "probe")().close() }
            try {
                val outcome = RemoteCreateSeed.run(named, made, disk.path, folder, server.upload(disk, folder),
                    ClientOperations(client, 60, 500), { true }, pollMillis = 300) { _, _ -> }
                // The hosted log drops assertion messages, and only the client's own answer says which step stopped.
                println("CHUNKS_DIAGNOSTIC: create_seed $kind outcome=$outcome")
                assertEquals(RemoteCreateSeed.Outcome.Started("$disk/$folder", true), outcome)
                val target = RemoteSeedTarget("t", kind, { true }, { true }, { ops(client) }) { created ->
                    if (kind == "RTORRENT") io.github.gamesbyian.chunks.rpc.RTorrentRemote(credentials).peerSource(made.infoHashV1)
                    else createdPeerSource(client, created, kind, "127.0.0.1") }
                val said = askSeed(made, target)
                assertTrue(said, said.contains("offers every piece"))
                println("CHUNKS_CREATE_SEED: $kind uploaded=true verified=true answers_as_whole_seed=true")
            } finally {
                ClientOperations(client, 60, 500).remove(made.infoHashV1, deleteData = false)
                File(disk, folder).deleteRecursively()
            }
        }
    }
}
