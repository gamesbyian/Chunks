package io.github.gamesbyian.chunks.create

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
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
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
    private inner class DiskClient(val seen: String, val disk: File) : TorrentClient {
        override val kind = TorrentClientKind.TRANSMISSION
        override val verifiesPayloadDeletionOnReturn = false
        override val provesNoSharedPayloadBeforeDelete = false
        override val observesRecheckCompletionOnReturn = false
        var row: ClientTorrent? = null
        var add: (ClientAddRequest) -> Unit = {}
        var starts = 0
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
            row = now.copy(completedBytes = if (good) now.totalBytes else 1)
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
        SftpSeedUpload(SftpDelivery.connect("127.0.0.1", port, user, pin, { _, _, _ -> null }, login, { true }, false),
            root.path, name, current)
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

    @Test fun aRealTransmissionVerifiesAndSeedsTheUpload() = runBlocking {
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
            } finally { daemon.destroy(); daemon.waitFor(10, TimeUnit.SECONDS) }
        }
    }
}
