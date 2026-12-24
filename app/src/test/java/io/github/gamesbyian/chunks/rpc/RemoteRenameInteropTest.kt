package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * O103/O140 on REAL loopback daemons that share this machine's disk: a file, its subtitle and the top folder of a
 * seeding transfer get new names, its bytes stay the same, and an unrelated file is never replaced.
 * Skipped unless CHUNKS_INTEROP_<BACKEND>_URL/_PASS are set. Never prints endpoints or names.
 */
class RemoteRenameInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)

    private fun journey(kind: RemoteBackendKind) = runBlocking {
        assumeTrue("Only with an explicitly configured real client",
            env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val client: TorrentClient = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            else -> DelugeClient(credentials, env(kind, "DAEMON_ID").ifBlank {
                DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() })
        }
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 250)
        val place = File(requireNotNull(client.session().defaultDownloadDirectory))
        val name = "chunks-rename-" + System.nanoTime().toString(36)
        val random = SecureRandom()
        val payload = mapOf("one [a].mkv" to ByteArray(40_000).also(random::nextBytes), "one [a].en.srt" to ByteArray(900).also(random::nextBytes))
        val root = File(place, name)
        val renamed = File(place, "$name film")
        val stranger = File(root, "stranger.mkv")
        val metainfo = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            payload.map { (file, bytes) -> TorrentMetainfoBuilder.Entry(listOf(file), bytes.size.toLong()) { bytes.inputStream() } },
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        val hash = metainfo.infoHashV1
        try {
            assertTrue(root.mkdirs())
            payload.forEach { (file, bytes) -> File(root, file).writeBytes(bytes) }
            stranger.writeText("stranger")
            // Daemons in CI can run under another account than this test.
            root.setWritable(true, false)
            assertTrue(ops.add(ClientAddRequest(ClientAddSource.TorrentFile(metainfo.torrent), null, startNow = false))
                is ClientOperationOutcome.Verified)
            ops.recheck(hash)
            var files = client.files(hash)
            for (attempt in 1..80) {
                if (files.isNotEmpty() && files.all { it.completedBytes == it.sizeBytes }) break
                delay(250); files = client.files(hash)
            }
            assertTrue("payload was not verified", files.all { it.completedBytes == it.sizeBytes })
            val video = files.single { it.path.endsWith(".mkv") }
            val onto = ops.rename(hash, files, listOf(ClientRename.named(video.index, video.path, "stranger.mkv")))
            assertTrue("$onto", onto is ClientOperationOutcome.Refused)
            assertEquals("stranger", stranger.readText())
            if (client.renameProblem() != null) {
                assertEquals(RemoteBackendKind.QBITTORRENT, kind)
                assertEquals(payload.keys + "stranger.mkv", root.list()!!.toSet())
                println("CHUNKS_RENAME_INTEROP: ${kind.name} refused_without_folder_listing")
                return@runBlocking
            }
            val subtitle = files.single { it.path.endsWith(".srt") }
            val both = ops.rename(hash, files, listOf(ClientRename.named(video.index, video.path, "Two é [b].mkv"),
                ClientRename.named(subtitle.index, subtitle.path, "Two é [b].en.srt")))
            assertTrue("$both", both is ClientOperationOutcome.Verified)
            files = client.files(hash)
            val folder = ops.rename(hash, files, listOf(ClientRename.named(null, name, renamed.name)))
            assertTrue("$folder", folder is ClientOperationOutcome.Verified)
            assertArrayEquals(payload.getValue("one [a].mkv"), File(renamed, "Two é [b].mkv").readBytes())
            assertArrayEquals(payload.getValue("one [a].en.srt"), File(renamed, "Two é [b].en.srt").readBytes())
            assertEquals(1, listOf(stranger, File(renamed, "stranger.mkv")).count { it.isFile && it.readText() == "stranger" })
            println("CHUNKS_RENAME_INTEROP: ${kind.name} files_and_folder=verified unrelated_file=kept")
        } finally {
            ops.remove(hash, deleteData = false)
            listOf(root, renamed).forEach { it.deleteRecursively() }
        }
    }
}
