package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.inspection.MediaByteStream
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.storage.RevocableFileDescriptor
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class RemoteFileHandoffTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = "remote-handoff-test"

    @After fun revoke() = LocalPayloadAccess.revokeAll(context)

    /** A flat in-memory folder that counts document opens. */
    private class Folder(val files: MutableMap<String, ByteArray>) : MappedTree {
        var opens = 0
        override fun root() = MappedTree.Node("root", "root", true, null, "content://t/root", null)
        override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit) =
            MappedTree.Listing(if (folder.id == "root")
                listOf(MappedTree.Node("Show", "Show", true, null, "content://t/Show", null))
            else files.map { (name, bytes) ->
                MappedTree.Node(name, name, false, bytes.size.toLong(), "content://t/$name", null)
            }, files.size, false)
        override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
            opens++
            return ByteArrayInputStream(files.getValue(file.id)).also { it.skip(offset) }
        }
    }

    private val first = ByteArray(900_001) { (it * 31 + it / 977).toByte() }
    private val second = ByteArray(3_000_017) { (it * 17 + it / 613).toByte() }

    private fun found(folder: Folder, piece: Int): List<MappingCheck.Found> = runBlocking {
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", listOf(
            TorrentMetainfoBuilder.Entry(listOf("a.mkv"), first.size.toLong()) { first.inputStream() },
            TorrentMetainfoBuilder.Entry(listOf("b.dat"), second.size.toLong()) { second.inputStream() }), pieceLength = piece))
        val row = ClientTorrent(fx.infoHashV1, "Show", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes, 0, 0, "/downloads")
        (RemotePathMapper.check("/downloads", folder, row, fx.torrent) as MappingCheck.Verified).files
    }

    @Test fun descriptorCreationReleasesItsGrantAndAnyOpenedSourceOnFailure() {
        val noStorage = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.STORAGE_SERVICE) null else super.getSystemService(name)
        }
        var released = 0
        var closed = 0
        assertThrows(FileNotFoundException::class.java) {
            RevocableFileDescriptor.open(context, 20, "Unavailable", { released++ }) { throw java.io.IOException("Unreadable") }
        }
        assertEquals(1, released)
        assertThrows(FileNotFoundException::class.java) {
            RevocableFileDescriptor.open(noStorage, 20, "Unavailable", { released++ }, waitingReaderName = "Fixture reader") {
                RevocableFileDescriptor.Reader(
                    current = { true }, read = { _, _, _ -> 0 }, close = { closed++ })
            }
        }
        assertEquals(2, released)
        assertEquals(1, closed)
    }

    @Test fun anyCompleteFileReadsSeeksAndEndsExactlyWithEveryPieceChecked() {
        for (piece in listOf(16 * 1024, 2 * 1024 * 1024)) {
            val folder = Folder(linkedMapOf("a.mkv" to first, "b.dat" to second))
            val file = found(folder, piece).single { it.path.endsWith("b.dat") }
            folder.opens = 0
            val source = requireNotNull(file.checkedBytes)(folder) { true }
            assertEquals(second.size.toLong(), source.size)
            // End first, then the start, as players do.
            assertArrayEquals(second.copyOfRange(second.size - 100, second.size), source.read(second.size - 100L, 4096))
            assertArrayEquals(second.copyOfRange(0, 131_072), source.read(0, 131_072))
            assertTrue("small pieces share one open: ${folder.opens}", folder.opens <= 4)
            assertEquals(0, source.read(second.size.toLong(), 10).size)
            val target = ByteArray(132) { 27 }
            val boundary = 2 * 1024 * 1024 - first.size
            assertEquals(128, source.readInto(boundary.toLong() - 64, target, 2, 128))
            assertArrayEquals(second.copyOfRange(boundary - 64, boundary + 64), target.copyOfRange(2, 130))
            assertEquals(27.toByte(), target[1])
            assertEquals(27.toByte(), target[130])
            assertEquals(sha(second), RemoteFileSave.digest(source) {})
        }
    }

    @Test fun continuedMediaStreamSkipsWithoutReadingAndRefusesUnverifiedLengths() {
        val requests = mutableListOf<Pair<Long, Int>>()
        val source = object : MediaByteSource {
            override val size = 10L
            override fun read(offset: Long, length: Int): ByteArray {
                requests += offset to length
                return ByteArray(length) { (offset + it).toByte() }
            }
        }
        val stream = MediaByteStream(source, 10)
        assertEquals(8L, stream.skip(8))
        assertTrue(requests.isEmpty())
        val tail = ByteArray(32)
        assertEquals(2, stream.read(tail, 0, tail.size))
        assertEquals(listOf(8L to 2), requests)
        assertArrayEquals(byteArrayOf(8, 9), tail.copyOf(2))
        assertEquals(-1, stream.read())
        assertThrows(IOException::class.java) { MediaByteStream(source, 11) }
        val oversized = object : MediaByteSource {
            override val size = source.size
            override fun read(offset: Long, length: Int) = ByteArray(length + 1)
        }
        assertThrows(IOException::class.java) { MediaByteStream(oversized, 10).read() }
        val inconsistentFill = object : MediaByteSource by source {
            override fun readInto(offset: Long, target: ByteArray, start: Int, length: Int) = length + 1
        }
        assertThrows(IOException::class.java) { MediaByteStream(inconsistentFill, 10).read() }
    }

    @Test fun changedBytesAndEndedAccessNeverReachTheReader() {
        val folder = Folder(linkedMapOf("a.mkv" to first, "b.dat" to second))
        val file = found(folder, 16 * 1024).single { it.path.endsWith("b.dat") }
        var live = true
        val source = requireNotNull(file.checkedBytes)(folder) { live }
        folder.files["b.dat"] = second.clone().also { it[2_900_000] = (it[2_900_000] + 1).toByte() }
        assertEquals(10, source.read(0, 10).size)
        assertThrows(IOException::class.java) { source.read(2_900_000, 10) }
        live = false
        assertThrows(IOException::class.java) { source.read(0, 10) }
    }

    @Test fun oneGrantFollowsPrivacyTheSavedFolderAndRevocation() {
        var mapped = true
        val bytes: (() -> Boolean) -> io.github.gamesbyian.chunks.media.inspection.MediaByteSource =
            { throw IOException("unused") }
        fun prepare() = LocalPayloadAccess.prepareRemote(context, "b.mkv", 10, scope, { mapped }, bytes)
        val prepared = requireNotNull(prepare())
        val uri = requireNotNull(LocalPayloadAccess.issue(context, prepared))
        assertNull("single use", LocalPayloadAccess.issue(context, prepared))
        val grant = requireNotNull(LocalPayloadAccess.lookup(context, uri))
        assertTrue(LocalPayloadAccess.current(context, uri, grant))

        // Reading keeps it alive; silence and the final limit end it.
        repeat(3) {
            ShadowSystemClock.advanceBy(Duration.ofMinutes(9))
            assertNotNull(LocalPayloadAccess.lookup(context, uri))
            LocalPayloadAccess.renew(grant)
        }
        assertTrue(grant.expires <= grant.issuedAt + LocalPayloadAccess.READING_MAX_MS)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(11))
        assertNull(LocalPayloadAccess.lookup(context, uri))
        LocalPayloadAccess.renew(grant)
        assertNull("an ended grant cannot be renewed", LocalPayloadAccess.lookup(context, uri))

        val second = requireNotNull(LocalPayloadAccess.issue(context, requireNotNull(prepare())))
        val open = requireNotNull(LocalPayloadAccess.lookup(context, second))
        mapped = false
        assertFalse(LocalPayloadAccess.current(context, second, open))
        mapped = true
        assertNull("losing the folder is final", LocalPayloadAccess.lookup(context, second))

        val third = requireNotNull(LocalPayloadAccess.issue(context, requireNotNull(prepare())))
        assertTrue(TransferPrivacyPolicyStore(context).setMode(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
        assertNull(LocalPayloadAccess.lookup(context, third))
        assertNull("a protected client is refused", prepare())
    }

    @Test fun aNinthFileEndsTheOneLongestUnreadAndNeverOneBeingRead() {
        fun open() = requireNotNull(LocalPayloadAccess.issue(context, requireNotNull(LocalPayloadAccess.prepareRemote(context, "b.mkv", 10, "handoff-many", { true }) {
            throw IOException("unused") })))
        val files = List(8) { open().also { ShadowSystemClock.advanceBy(Duration.ofSeconds(1)) } }
        val reading = requireNotNull(LocalPayloadAccess.acquire(context, files[0]))
        open()
        assertNotNull(LocalPayloadAccess.lookup(context, files[0]))
        assertNull(LocalPayloadAccess.lookup(context, files[1]))
        assertNotNull(LocalPayloadAccess.lookup(context, files[2]))
        LocalPayloadAccess.release(reading)
    }

    @Test fun savedNamesStayTypedAndSafe() {
        assertEquals("Show 1.mkv", RemoteFileSave.downloadsName("Show 1.mkv"))
        assertEquals("[Group] Caf\u00e9.mkv", RemoteFileSave.downloadsName("[Group] Caf\u00e9.mkv"))
        assertEquals("What_ [1].mkv".replace("[1]", "_1_"), RemoteFileSave.downloadsName("What? [1].mkv"))
        assertEquals("setup.bin", RemoteFileSave.downloadsName("setup.exe"))
        assertEquals("README.bin", RemoteFileSave.downloadsName("README"))
        assertEquals("Remote file.bin", RemoteFileSave.downloadsName("."))
        assertFalse(RemoteFileSave.hasRoom(100, 100))
    }

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
