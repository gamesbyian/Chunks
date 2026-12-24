package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** F03 on a real rTorrent (tools/interop/start_local_clients.sh): files moved on the server are found again and verified. */
class RTorrentFolderInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()

    @Test fun severalFiles() = journey(listOf(listOf("a.bin") to 30_000, listOf("sub", "b.bin") to 10_000))
    @Test fun oneFile() = journey(null)

    private fun journey(files: List<Pair<List<String>, Int>>?): Unit = runBlocking {
        assumeTrue("Real rTorrent not configured", env("URL").isNotBlank() && env("PAYLOAD_DIR").isNotBlank())
        val remote = RTorrentRemote(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val client = RTorrentClientAdapter(remote)
        val name = "chunks-folder-" + System.nanoTime().toString(36)
        val root = File(env("PAYLOAD_DIR"), "$name-places")
        val (old, new, wrong) = listOf("old", "new", "wrong").map { File(root, it) }
        val parts = (files ?: listOf(listOf(name) to 40_000)).map { (path, size) -> path to ByteArray(size).also(SecureRandom()::nextBytes) }
        val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            parts.map { (path, bytes) -> TorrentMetainfoBuilder.Entry(path, bytes.size.toLong()) { bytes.inputStream() } },
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        fun files(place: File) = parts.map { (path, _) -> File(if (files == null) place else File(place, name), path.joinToString("/")) }
        parts.zip(files(old)).forEach { (part, file) -> file.parentFile!!.mkdirs(); file.writeBytes(part.second) }
        new.mkdirs()
        fun open() = root.walkTopDown().forEach { it.setReadable(true, false); it.setWritable(true, false); if (it.isDirectory) it.setExecutable(true, false) }
        open()
        suspend fun row() = remote.listTransfers().singleOrNull { it.hash.equals(made.infoHashV1, ignoreCase = true) }
        suspend fun settled(complete: Boolean): RemoteTransfer {
            for (i in 0 until 60) { row()?.let { if (it.completedBytes == (if (complete) it.sizeBytes else 0L)) return it }; delay(250) }
            return requireNotNull(row())
        }
        suspend fun set(editor: RTorrentFolderEditor, from: RTorrentFolder, to: File) =
            withContext(RemoteWriteOwnerFence { true }) { editor.set(from, to.path) }
        try {
            client.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), old.path, startNow = false))
            for (i in 0 until 40) { if (row() != null) break; delay(250) }
            remote.requestHashRecheck(made.infoHashV1, name, requireNotNull(row()).directory)
            val job = settled(complete = true)
            assertEquals(job.sizeBytes, job.completedBytes)

            client.setStarted(job.hash, true)
            for (i in 0 until 40) { if (row()?.started == true) break; delay(250) }
            val running = requireNotNull(RTorrentFolderEditor(remote, requireNotNull(row())).read())
            assertTrue("a running transfer is refused", set(RTorrentFolderEditor(remote, job), running, new) is SettingEditOutcome.Refused)
            client.setStarted(job.hash, false)
            for (i in 0 until 40) { if (RTorrentFolderEditor(remote, job).read()?.stopped == true) break; delay(250) }

            // The person moves the files, not Chunks.
            val moved = name
            assertTrue(File(old, moved).renameTo(File(new, moved)))
            val editor = RTorrentFolderEditor(remote, job)
            val reviewed = requireNotNull(editor.read())
            val missing = set(editor, reviewed, wrong) as SettingEditOutcome.Verified
            assertTrue(editor.check(missing.observed))
            assertEquals("nothing is there", 0L, settled(complete = false).completedBytes)
            assertFalse("a wrong folder creates nothing", wrong.exists())
            assertNull("the earlier review no longer applies", editor.read())
            assertTrue("and sends nothing", set(editor, reviewed, new) is SettingEditOutcome.ChangedSinceReview)

            val again = RTorrentFolderEditor(remote, requireNotNull(row()))
            // The torrent's own folder works as well as the folder around it.
            val chosen = if (files == null) new else File(new, name)
            val found = set(again, requireNotNull(again.read()), chosen) as SettingEditOutcome.Verified
            assertEquals(if (files == null) new.path else File(new, name).path, found.observed.directory)
            assertTrue(again.check(found.observed))
            assertEquals("every piece is verified in the new folder", job.sizeBytes, settled(complete = true).completedBytes)
            parts.zip(files(new)).forEach { (part, file) -> assertTrue(part.second.contentEquals(file.readBytes())) }
            println("CHUNKS_RTORRENT_FOLDER: files=${parts.size} moved=verified wrong=corrected running=refused")
        } finally {
            runCatching { client.remove(made.infoHashV1, deleteData = false) }
            root.deleteRecursively()
        }
    }
}
