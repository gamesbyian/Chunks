package io.github.gamesbyian.chunks.storage

import java.io.File
import java.io.IOException
import java.net.InetAddress
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O160: a new torrent's files uploaded to a REAL WebDAV server (tools/interop/start_webdav_fixture.py). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebDavSeedUploadTest {
    private val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
    private val password = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
    private val transport = WebDavLoopback()
    private val server = WebDavDelivery({ listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) },
        transport)

    private fun bytes(seed: Int, size: Int) = Random(seed).nextBytes(size)
    private fun parts(vararg files: Pair<List<String>, ByteArray>) =
        files.map { (path, data) -> SeedUpload.Part(path, data.size.toLong()) { data.inputStream() } }

    /** Apache accepts ranged uploads (tools/interop/start_apache_dav.sh). */
    @Test fun seedSourcesRequireSuccessfulConsumptionAndAnExactEnd() {
        val bytes = byteArrayOf(1, 2, 3)
        fun part(size: Long) = SeedUpload.Part(listOf("file"), size) { bytes.inputStream() }
        org.junit.Assert.assertArrayEquals(bytes, part(3).readExact { it.readBytes() })
        org.junit.Assert.assertThrows(SeedUpload.SourceChanged::class.java) { part(4).readExact { it.readBytes() } }
        org.junit.Assert.assertThrows(SeedUpload.SourceChanged::class.java) { part(2).readExact { it.readBytes() } }
        org.junit.Assert.assertThrows(SeedUpload.SourceChanged::class.java) { part(3).readExact { it.read() } }
        org.junit.Assert.assertNull(part(4).readExact<Unit> { null })
    }

    @Test fun aLargeFileContinuesAfterEachCutAndDamagedBytesAreSentAgain() {
        val apache = System.getenv("CHUNKS_WEBDAV_APACHE_ROOT").orEmpty()
        val port = System.getenv("CHUNKS_WEBDAV_APACHE_PORT")?.toIntOrNull()
        assumeTrue("Only with the disposable Apache server", apache.isNotEmpty() && port != null)
        val transport = WebDavLoopback(requireNotNull(port))
        val server = WebDavDelivery({ listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) }, transport)
        val place = requireNotNull(WebDavPlace.review("https://dav.interop.example/collection/", "fixture", "unused"))
        val large = bytes(3, 9_000_001)
        val name = "chunks-seed-" + System.nanoTime()
        fun folder(suffix: String) = File(apache, "collection/$name$suffix")

        // More cuts than the retries allowed without progress: each one gets further.
        var opened = 0
        val source = SeedUpload.Part(listOf("film.mkv"), large.size.toLong()) {
            if (opened++ in 0..3) transport.cutRangeAfter = 1_500_000
            large.inputStream()
        }
        WebDavSeedUpload(server, place, name, listOf(600L, 600L)) { true }.send(listOf(source)) {}
        assertArrayEquals(large, File(folder(""), "film.mkv").readBytes())
        assertEquals(listOf("film.mkv"), folder("").list()!!.toList())
        assertEquals("the first megabyte was sent once", 1, transport.verbs.count { it == "PUT" })
        assertTrue(transport.verbs.none { it == "DELETE" })
        assertEquals(5, opened)

        // Bytes changed on the server are not continued.
        transport.verbs.clear()
        opened = 0
        val damaged = SeedUpload.Part(listOf("film.mkv"), large.size.toLong()) {
            if (opened++ == 0) transport.cutRangeAfter = 1_500_000
            else if (opened == 2) java.io.RandomAccessFile(folder("-damaged").listFiles()!!.single(), "rw").use {
                it.seek(700_000); it.write(large[700_000].inc().toInt())
            }
            large.inputStream()
        }
        WebDavSeedUpload(server, place, "$name-damaged", listOf(600L)) { true }.send(listOf(damaged)) {}
        assertArrayEquals(large, File(folder("-damaged"), "film.mkv").readBytes())
        assertEquals(1, folder("-damaged").list()!!.size)
        assertEquals(1, transport.verbs.count { it == "DELETE" })
        println("CHUNKS_WEBDAV_SEED_RANGED: continued=4 damaged=resent")
    }

    @Test fun aNewFolderIsFilledResentAfterACutAndOnlyItsOwnFilesAreRemoved() {
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && password.isNotEmpty())
        val place = requireNotNull(WebDavPlace.review("https://dav.interop.example/collection/", "fixture", password))
        val name = "chunks-seed-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val main = bytes(1, 300_000)
        val small = bytes(2, 9_000)
        val set = parts(listOf("Sh\u00f6w & (1)", "one #1.mkv") to main,
            listOf("Sh\u00f6w & (1)", "Subs", "en.srt") to small, listOf("Sh\u00f6w & (1)", "empty") to ByteArray(0))
        val folder = File(root, name)
        try {
            var seen = 0L
            val upload = WebDavSeedUpload(server, place, name, listOf(20L, 50L)) { true }
            transport.cutUploadAfter = 100_000
            upload.send(set) { seen = it }
            assertEquals(309_000L, seen)
            assertArrayEquals(main, File(folder, "Sh\u00f6w & (1)/one #1.mkv").readBytes())
            assertArrayEquals(small, File(folder, "Sh\u00f6w & (1)/Subs/en.srt").readBytes())
            assertEquals(1, transport.verbs.count { it == "DELETE" })

            // A name that is already taken is refused before anything is written into it.
            transport.verbs.clear()
            assertThrows(IOException::class.java) { WebDavSeedUpload(server, place, name, listOf(20L)) { true }.send(set) {} }
            assertTrue(transport.verbs.none { it == "PUT" || it == "DELETE" })

            // Cleanup removes this upload's files only; a folder is never deleted.
            File(folder, "Sh\u00f6w & (1)/theirs.txt").writeText("keep")
            assertFalse(upload.discard())
            assertEquals(listOf("theirs.txt"), folder.walk().filter { it.isFile }.map { it.name }.toList())

            // A file someone else puts where this upload was going is neither replaced nor removed.
            val raced = "$name-raced"
            val other = File(root, "$raced/x")
            val second = WebDavSeedUpload(server, place, raced, listOf(20L)) { true }
            assertThrows(IOException::class.java) {
                second.send(parts(listOf("x") to main)) { if (it > 0 && !other.exists()) other.writeText("theirs") }
            }
            assertFalse(second.discard())
            assertEquals(listOf("theirs"), File(root, raced).listFiles()!!.map { it.readText() })

            // Signed out, cleanup sends nothing.
            var signedIn = true
            val left = WebDavSeedUpload(server, place, "$name-left", listOf(20L), { signedIn }) { true }
            left.send(parts(listOf("x") to small)) {}
            signedIn = false
            transport.verbs.clear()
            assertFalse(left.discard())
            assertTrue(transport.verbs.isEmpty())
            assertArrayEquals(small, File(root, "$name-left/x").readBytes())

            // A source that no longer matches the torrent stops at once.
            val short = WebDavSeedUpload(server, place, "$name-short", listOf(20L)) { true }
            assertThrows(IOException::class.java) {
                short.send(listOf(SeedUpload.Part(listOf("x"), 10) { bytes(3, 4).inputStream() })) {}
            }
            println("CHUNKS_WEBDAV_SEED: resent=true taken_refused=true own_files_only=true raced_kept=true")
        } finally {
            folder.deleteRecursively()
            for (suffix in listOf("-short", "-raced", "-left")) File(root, name + suffix).deleteRecursively()
        }
    }
}
