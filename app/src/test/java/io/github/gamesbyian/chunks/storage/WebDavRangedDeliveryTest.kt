package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.State
import java.io.File
import java.io.IOException
import java.net.InetAddress
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O094: continuing a large WebDAV upload, against real servers. Apache accepts ranges
 * (CHUNKS_WEBDAV_APACHE_ROOT and _PORT); the WsgiDAV fixture refuses them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class WebDavRangedDeliveryTest {
    private val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private val payload = Random(94).nextBytes(9_000_001)
    private val small = Random(95).nextBytes(70_000)
    private fun member(path: String, bytes: ByteArray) = SftpFolderDelivery.Member(path.split('/'), bytes.size.toLong()) { use ->
        use(bytes.inputStream(), sha256(bytes))
    }
    private val members = listOf(member("Show/film é.mkv", payload), member("notes.txt", small))
    private var saved = State()

    private fun delivery(transport: WebDavLoopback, password: String, name: String) =
        WebDavFolderDelivery(WebDavDelivery({ listOf(pin) }, transport),
            requireNotNull(WebDavPlace.review("https://dav.interop.example/collection/", "fixture", password)), name, { true }) { saved = it }

    private fun assertDelivered(folder: File) {
        assertArrayEquals(payload, File(folder, "Show/film é.mkv").readBytes())
        assertArrayEquals(small, File(folder, "notes.txt").readBytes())
        assertEquals("nothing else is left there", 3, folder.walk().drop(1).count())
        assertEquals(setOf("Show/film é.mkv", "notes.txt"), saved.verified)
        assertEquals(null, saved.part)
    }

    private fun interrupted(transport: WebDavLoopback, password: String, name: String): Long {
        saved = State()
        transport.cutRangeAfter = 3_000_000
        assertThrows(IOException::class.java) { delivery(transport, password, name).run(members, State()) {} }
        assertTrue(saved.appends && saved.partOf == "Show/film é.mkv")
        Thread.sleep(500)
        return transport.uploaded
    }

    @Test fun apacheContinuesAnInterruptedFileOnlyFromMatchingBytes() {
        val root = System.getenv("CHUNKS_WEBDAV_APACHE_ROOT").orEmpty()
        val port = System.getenv("CHUNKS_WEBDAV_APACHE_PORT")?.toIntOrNull()
        assumeTrue("Only with the disposable Apache server", root.isNotEmpty() && port != null)
        val disk = File(root, "collection")
        val transport = WebDavLoopback(requireNotNull(port))
        val name = "ranged-" + System.nanoTime()
        interrupted(transport, "unused", name)
        val part = File(disk, "$name/${saved.part}")
        val held = part.length()
        assertTrue("$held", held > 1_100_000 && held < payload.size)
        transport.uploaded = 0
        delivery(transport, "unused", name).run(members, saved) {}
        assertDelivered(File(disk, name))
        assertEquals("only the missing bytes were sent", payload.size - held + small.size, transport.uploaded)
        assertFalse("DELETE" in transport.verbs)

        // Once ranges have worked, a passing error keeps the bytes already there.
        val busy = "busy-" + System.nanoTime()
        interrupted(transport, "unused", busy)
        val kept = File(disk, "$busy/${saved.part}")
        val before = kept.length()
        transport.rangeAnswer = 429
        assertThrows(IOException::class.java) { delivery(transport, "unused", busy).run(members, saved) {} }
        assertEquals(before, kept.length())
        transport.rangeAnswer = null
        delivery(transport, "unused", busy).run(members, saved) {}
        assertDelivered(File(disk, busy))
        assertFalse("DELETE" in transport.verbs)

        // Changed bytes there are never continued: that private file is removed and sent again.
        val damaged = "damaged-" + System.nanoTime()
        interrupted(transport, "unused", damaged)
        val old = File(disk, "$damaged/${saved.part}")
        java.io.RandomAccessFile(old, "rw").use { it.seek(500_000); it.write(payload[500_000].inc().toInt()) }
        transport.uploaded = 0
        delivery(transport, "unused", damaged).run(members, saved) {}
        assertDelivered(File(disk, damaged))
        assertEquals((payload.size + small.size).toLong(), transport.uploaded)
        assertEquals(1, transport.verbs.count { it == "DELETE" })

        // Ending it instead removes exactly the recorded file.
        val ended = "ended-" + System.nanoTime()
        interrupted(transport, "unused", ended)
        val bystander = File(disk, "$ended/.chunks-other.part").apply { writeText("keep") }
        delivery(transport, "unused", ended).discard(saved)
        assertEquals(setOf("Show", bystander.name), File(disk, ended).list()!!.toSet())
        println("CHUNKS_WEBDAV_RANGED: continued=true held=$held damaged=resent discarded=exact")
    }

    @Test fun aServerWithoutRangesStillReceivesTheWholeFile() {
        val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
        val password = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && password.isNotEmpty())
        val transport = WebDavLoopback()
        val name = "whole-" + System.nanoTime()
        delivery(transport, password, name).run(members, State()) {}
        assertDelivered(File(root, name))
        assertEquals("one refused probe", 1, transport.verbs.count { it == "PUT-RANGE" })
        for (answer in listOf(403, 502, 0)) {
            val behindProxy = WebDavLoopback().apply { rangeAnswer = answer }
            val folder = "whole-$answer-" + System.nanoTime()
            saved = State()
            delivery(behindProxy, password, folder).run(members, State()) {}
            assertDelivered(File(root, folder))
            assertEquals("answer $answer", 1, behindProxy.verbs.count { it == "PUT-RANGE" })
        }
    }
}
