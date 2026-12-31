package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.FolderDelivery.State
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O094: folder delivery to a real Nextcloud (CHUNKS_NEXTCLOUD_DATA, _PORT and _KEY, account "fixture"). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class WebDavPieceDeliveryTest {
    private val key = System.getenv("CHUNKS_NEXTCLOUD_KEY").orEmpty()
    private val port = System.getenv("CHUNKS_NEXTCLOUD_PORT")?.toIntOrNull() ?: 0
    private val data = File(System.getenv("CHUNKS_NEXTCLOUD_DATA").orEmpty(), "fixture")
    private val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private val transport by lazy { WebDavLoopback(port) }
    private val large = Random(41).nextBytes(23_000_001)
    private val small = Random(42).nextBytes(70_000)
    private fun member(path: String, bytes: ByteArray) = FolderDelivery.Member(path.split('/'), bytes.size.toLong()) { use ->
        use(bytes.inputStream(), sha256(bytes))
    }
    private val members = listOf(member("Show/film é & more.mkv", large), member("notes.txt", small))
    private var saved = State()
    private val name = "pieces-" + System.nanoTime()

    private fun place(address: String = "https://cloud.example/remote.php/dav/files/fixture/", password: String = key) =
        requireNotNull(WebDavPlace.review(address, "fixture", password))

    private fun delivery(folder: String = name, to: WebDavPlace = place()) =
        WebDavFolderDelivery(WebDavDelivery({ listOf(pin) }, transport), to, folder, { true }) { saved = it }

    private fun pieces(part: String? = saved.part) = File(data, "uploads/" + requireNotNull(part).removePrefix(".").removeSuffix(".partial"))

    private fun assertDelivered(folder: String = name) {
        val at = File(data, "files/$folder")
        assertArrayEquals(large, File(at, "Show/film é & more.mkv").readBytes())
        assertArrayEquals(small, File(at, "notes.txt").readBytes())
        assertEquals("nothing else is left there", 3, at.walk().drop(1).count())
        assertEquals(members.map { it.key }.toSet(), saved.verified)
        assertNull(saved.part)
    }

    /** The second of three pieces is lost. */
    private fun interrupted(folder: String): State {
        saved = State()
        transport.cutPiece = "00002"
        assertThrows(IOException::class.java) { delivery(folder).run(members, State()) {} }
        assertTrue(saved.pieces && saved.partOf == members[0].key)
        assertEquals(listOf("00001"), pieces().list()!!.toList())
        transport.uploaded = 0
        return saved
    }

    @Test fun anInterruptedFileContinuesFromItsPieces() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        val before = interrupted(name)
        var last = 0L
        delivery().run(members, before) { last = it }
        assertDelivered()
        assertEquals((large.size + small.size).toLong(), last)
        assertEquals("only the missing pieces were sent", large.size - WebDavPieceUpload.PIECE + small.size, transport.uploaded)
        assertFalse(pieces(before.part).exists())

        // A piece of the wrong size is sent again.
        val short = "short-$name"
        val cut = interrupted(short)
        val http = HttpClient.newHttpClient()
        val target = URI("http://127.0.0.1:$port/remote.php/dav/uploads/fixture/${pieces().name}/00002")
        assertEquals(201, http.send(HttpRequest.newBuilder(target).header("Authorization", place().authorization)
            .PUT(HttpRequest.BodyPublishers.ofByteArray(ByteArray(1_000))).build(), HttpResponse.BodyHandlers.discarding()).statusCode())
        delivery(short).run(members, cut) {}
        assertDelivered(short)
        assertEquals(large.size - WebDavPieceUpload.PIECE + small.size, transport.uploaded)
        println("CHUNKS_NEXTCLOUD: continued=true short=resent")
    }

    @Test fun aDamagedPieceNeverGetsTheFilesName() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        val before = interrupted(name)
        val piece = File(pieces(), "00001")
        java.io.RandomAccessFile(piece, "rw").use { it.seek(5_000_000); it.write(large[5_000_000] + 1) }
        val named = mutableListOf<String>()
        delivery().run(members, before) { if (File(data, "files/$name/Show/film é & more.mkv").exists()) named += saved.sent.getValue(members[0].key) }
        assertDelivered()
        assertTrue(named.all { it == sha256(large) })
        assertEquals("all of it was sent again", 2L * large.size - WebDavPieceUpload.PIECE + small.size, transport.uploaded)
        assertFalse(pieces(before.part).exists())
    }

    @Test fun aLostJoinAnswerAndExpiredPiecesBothRecover() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        val learnedSource = FolderDelivery.Member(members[0].path, large.size.toLong()) { use ->
            use(large.inputStream(), "")
        }
        val learnedMembers = listOf(learnedSource, members[1])
        saved = State()
        transport.loseJoin = true
        assertThrows(IOException::class.java) { delivery().run(learnedMembers, State()) {} }
        assertEquals(large.size.toLong(), File(data, "files/$name/${saved.part}").length())
        transport.uploaded = 0
        delivery().run(learnedMembers, saved) {}
        assertDelivered()
        assertEquals(sha256(large), saved.sent[members[0].key])
        assertEquals("it was already there", small.size.toLong(), transport.uploaded)

        val expired = "expired-$name"
        val before = interrupted(expired)
        val gone = pieces()
        assertTrue(WebDavDelivery({ listOf(pin) }, transport).delete(requireNotNull(place().uploadArea()), listOf(gone.name)) { true })
        delivery(expired).run(members, before) {}
        assertDelivered(expired)
        assertEquals((large.size + small.size).toLong(), transport.uploaded)
    }

    @Test fun aForgottenUploadStartsAgainAndABusyServerIsAskedLater() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        val before = interrupted(name)
        transport.failPieces = 1
        delivery().run(members, before) {}
        assertDelivered()
        assertEquals("sent again in pieces", (large.size + small.size).toLong(), transport.uploaded)
        assertFalse(pieces(before.part).exists())

        // A first piece that fails for now is not a server without pieces.
        for (answer in listOf(503, 423)) {
            val busy = "busy-$answer-$name"
            saved = State()
            transport.pieceAnswer = answer
            transport.failPieces = 1
            assertThrows(IOException::class.java) { delivery(busy).run(members, State()) {} }
            assertTrue(saved.pieces && pieces().isDirectory)
            transport.verbs.clear()
            delivery(busy).run(members, saved) {}
            assertDelivered(busy)
            assertEquals("three pieces and the small file", 4, transport.verbs.count { it == "PUT" })
        }

        // The folder was opened although the answer said otherwise.
        saved = State()
        transport.gatewayOnOpen = true
        assertThrows(IOException::class.java) { delivery("gateway-$name").run(members, State()) {} }
        assertTrue(saved.pieces && pieces().isDirectory)
        transport.verbs.clear()
        delivery("gateway-$name").run(members, saved) {}
        assertDelivered("gateway-$name")
        assertEquals(4, transport.verbs.count { it == "PUT" })
        assertFalse("the opened folder was used", "MKCOL" in transport.verbs.dropLastWhile { it != "MOVE" }.takeWhile { it != "PUT" })
    }

    @Test fun aServerThatFailsHalfwayGetsTheWholeFile() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        // It takes the folder but no piece.
        for (answer in listOf(500, 302)) {
            saved = State()
            transport.pieceAnswer = answer
            transport.failPieces = 1
            delivery("piece-$answer-$name").run(members, State()) {}
            assertDelivered("piece-$answer-$name")
        }
        // It takes every piece but cannot join them, for example without room for a second copy.
        for (answer in listOf(500, 507)) {
            val full = "full-$answer-$name"
            saved = State()
            transport.joinAnswer = answer
            assertThrows(IOException::class.java) { delivery(full).run(members, State()) {} }
            val left = pieces()
            assertEquals("kept for one more try", 3, left.list()!!.size)
            delivery(full).run(members, saved) {}
            assertDelivered(full)
            assertFalse(left.exists())
        }
        transport.joinAnswer = null

        // Its folder is there, but the pieces cannot be listed any more.
        val before = interrupted("lost-$name")
        transport.listAnswer = 500
        delivery("lost-$name").run(members, before) {}
        assertDelivered("lost-$name")
        transport.listAnswer = null
        assertFalse(pieces(before.part).exists())
    }

    @Test fun aPieceThatArrivedLateIsNoReasonToStartAgain() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        val before = interrupted(name)
        transport.pieceArrives = true
        assertThrows(IOException::class.java) { delivery().run(members, before) {} }
        assertEquals(listOf("00001", "00002"), pieces().list()!!.sorted())
        delivery().run(members, saved) {}
        assertDelivered()
        assertEquals("each missing piece was sent once", large.size - WebDavPieceUpload.PIECE + small.size, transport.uploaded)
    }

    @Test fun aFileContinuedByRangesIsNotMistakenForPieces() {
        val root = System.getenv("CHUNKS_WEBDAV_APACHE_ROOT").orEmpty()
        val apache = System.getenv("CHUNKS_WEBDAV_APACHE_PORT")?.toIntOrNull()
        assumeTrue("Only with the disposable Apache server", root.isNotEmpty() && apache != null)
        // Apache behind an address like Nextcloud's, without an upload area.
        val files = File(root, "collection/remote.php/dav/files/fixture").apply { mkdirs() }
        generateSequence(files) { it.parentFile }.take(4).forEach { it.setWritable(true, false) }
        val ranged = WebDavLoopback(requireNotNull(apache)).apply { cutRangeAfter = 3_000_000 }
        fun run(from: State) = WebDavFolderDelivery(WebDavDelivery({ listOf(pin) }, ranged),
            place("https://cloud.example/collection/remote.php/dav/files/fixture/", "unused"), name, { true }) { saved = it }.run(members, from) {}
        assertThrows(IOException::class.java) { run(State()) }
        assertTrue(saved.appends && !saved.pieces)
        Thread.sleep(500)
        val held = File(files, "$name/${saved.part}").length()
        assertTrue("$held", held > 1_100_000)
        ranged.uploaded = 0
        run(saved)
        assertArrayEquals(large, File(files, "$name/${members[0].key}").readBytes())
        assertEquals("only the missing bytes were sent", large.size - held + small.size, ranged.uploaded)

        // It got its name, but the answer was lost, and the upload area only fails.
        val named = saved
        ranged.refusePieces = 500
        run(named.copy(verified = named.verified - members[0].key, part = ".chunks-${"0".repeat(32)}.partial", partOf = members[0].key, appends = true))
        assertEquals(named, saved)
    }

    @Test fun anEarlierJoinIsNeitherRepeatedNorForgotten() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        val before = interrupted(name).copy(joining = true)
        transport.joinedBefore = true
        delivery().run(members, before) {}
        assertDelivered()
        assertEquals("nothing was sent twice", large.size - WebDavPieceUpload.PIECE + small.size, transport.uploaded)

        // The join finished after the pieces were asked for again.
        val again = interrupted("again-$name")
        File(data, "files/again-$name/${again.part}").apply { writeBytes(large) }.setWritable(true, false)
        delivery("again-$name").run(members, again) {}
        assertDelivered("again-$name")
        assertEquals(small.size.toLong(), transport.uploaded)
        assertFalse(pieces(again.part).exists())

        // Its member is no longer wanted: the name is remembered until a second look.
        val changed = interrupted("changed-$name").copy(joining = true)
        saved = changed
        assertThrows(IOException::class.java) { delivery("changed-$name").run(members.drop(1), changed) {} }
        assertEquals(changed.part, saved.part)
        assertFalse(pieces().exists())
        // The join finished after all.
        File(data, "files/$name/notes.txt").copyTo(File(data, "files/changed-$name/${saved.part}")).setWritable(true, false)
        delivery("changed-$name").run(members.drop(1), saved) {}
        assertNull(saved.part)
        assertEquals(setOf("Show", "notes.txt"), File(data, "files/changed-$name").list()!!.toSet())
    }

    @Test fun endingRemovesOnlyItsOwnPieces() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        val other = interrupted("other-$name")
        val mine = interrupted(name)
        delivery().discard(mine)
        assertFalse(pieces(mine.part).exists())
        assertEquals(listOf("00001"), pieces(other.part).list()!!.toList())
        assertEquals(listOf("Show"), File(data, "files/$name").list()!!.toList())
        delivery("other-$name").run(members, other) {}
        assertDelivered("other-$name")

        // Pieces the server was asked to join are only called gone on a second look.
        val joining = interrupted("joining-$name").copy(joining = true)
        assertThrows(IOException::class.java) { delivery("joining-$name").discard(joining) }
        assertFalse(pieces(joining.part).exists())
        delivery("joining-$name").discard(joining)
    }

    @Test fun withoutPiecesTheWholeFileIsSent() {
        assumeTrue("Only with the disposable Nextcloud", key.isNotEmpty())
        for (answer in listOf(403, 405, 302, 500)) {
            transport.refusePieces = answer
            saved = State()
            delivery("$answer-$name").run(members, State()) {}
            assertDelivered("$answer-$name")
        }
        transport.refusePieces = null
        // The older address has no upload area beside it.
        val legacy = place("https://cloud.example/remote.php/webdav/")
        saved = State()
        delivery("legacy-$name", legacy).run(members, State()) {}
        assertDelivered("legacy-$name")
        assertThrows(WebDavDelivery.SignInRefused::class.java) {
            delivery("refused-$name", place(password = "wrong")).run(members, State()) {}
        }
    }

    @Test fun onlyNextcloudAddressesHaveAnUploadArea() {
        fun area(address: String) = place(address, "pw").uploadArea()?.collection?.toString()
        assertEquals("https://c.example:8443/nc/remote.php/dav/uploads/a%20b/",
            area("https://c.example:8443/nc/remote.php/dav/files/a%20b/Films/2026/"))
        for (other in listOf("https://c.example/remote.php/webdav/", "https://c.example/dav/files/a/", "https://c.example/remote.php/dav/files/"))
            assertNull(other, area(other))
        val limit = 64L shl 30
        assertEquals(WebDavPieceUpload.PIECE, WebDavPieceUpload.pieceSize(1))
        assertTrue(limit / WebDavPieceUpload.pieceSize(limit) <= 2_000)
    }
}
