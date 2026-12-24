package io.github.gamesbyian.chunks.engine

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalSftpDelivery
import io.github.gamesbyian.chunks.LocalWebDavDelivery
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.MAX_DAV_STREAM_BYTES
import io.github.gamesbyian.chunks.MAX_DAV_UPLOAD_BYTES
import io.github.gamesbyian.chunks.SftpRetrieval
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavLoopback
import io.github.gamesbyian.chunks.storage.WebDavPlace
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** O094/O157: a file too large to hold, through a REAL OpenSSH server (tools/interop/start_sftp_fixture.sh) and,
 * when it is also running, a REAL WebDAV server (tools/interop/start_webdav_fixture.py). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalSftpLargeDeliveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    private val root = File(System.getenv("CHUNKS_SFTP_ROOT").orEmpty())
    private val password = System.getenv("CHUNKS_SFTP_KEY").orEmpty()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun place(folder: String) = SftpDelivery("sftp://127.0.0.1:${System.getenv("CHUNKS_SFTP_PORT")}$root/$folder",
        "chunksfixture", System.getenv("CHUNKS_SFTP_PIN").orEmpty())

    private fun files(folder: String) = File(root, folder).listFiles().orEmpty().toList()
    private fun stages() = context.cacheDir.listFiles().orEmpty().filter { it.name.endsWith(".part") }

    private fun source(v2: Boolean, bytes: ByteArray): Pair<File, LocalWebDavDelivery.Source> {
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder())).also { it.start(); engines += it }
        val save = temp.newFolder()
        val file = File(save, if (v2) "large-v2.bin" else "large-v1.bin").apply { writeBytes(bytes) }
        val torrent = org.libtorrent4j.TorrentBuilder().path(file).pieceSize(262144)
            .flags(if (v2) org.libtorrent4j.TorrentBuilder.V2_ONLY else org.libtorrent4j.TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val id = if (v2) io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity else null
        val added = ((if (id != null) engine.addStoppedChecked(torrent, save, id)
            else engine.addStoppedChecked(torrent, save)) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
        val row = requireNotNull(if (id != null) engine.exactStatus(id) else engine.exactStatus(added.infoHash))
        return file to LocalWebDavDelivery.reviewSources(engine, row, MAX_DAV_STREAM_BYTES).single()
    }

    @Test fun aLargeFileResumesInBothDirectionsAndIsRelayed() {
        assumeTrue("Only with the disposable OpenSSH process", password.isNotEmpty() && root.isDirectory)
        for (folder in listOf("one", "two", "three")) files(folder).forEach { it.delete() }
        for (v2 in listOf(false, true)) {
            val bytes = ByteArray(3 * MAX_DAV_UPLOAD_BYTES + 70_001).also { Random(if (v2) 15L else 16L).nextBytes(it) }
            val (file, source) = source(v2, bytes)
            val one = place("one")
            fun review(to: SftpDelivery = one) = LocalSftpDelivery.review(context, source, to)

            // An upload that stops keeps its exact partial, and the next attempt writes only the rest.
            var live = true
            val stopped = runCatching {
                LocalSftpDelivery.deliver(context, review(), password, true, null, { phase, count ->
                    if (phase == SftpDelivery.Phase.WRITE && count > 10_000_000) live = false
                }) { live }
            }.exceptionOrNull()
            val cut = files("one").singleOrNull() ?: throw AssertionError("No partial was left", stopped)
            assertTrue(cut.length() in 1L until bytes.size)
            assertArrayEquals(bytes.copyOf(cut.length().toInt()), cut.readBytes())
            val seen = requireNotNull(LocalSftpDelivery.progress(context, review(), password) { true })
            // Writes past a refused one may have landed, so the last unanswered megabyte or so is never relied on.
            val settled = cut.length() - 34 * 32_768
            assertEquals(settled, seen.matched)
            RandomAccessFile(cut, "rw").use { it.seek(settled + 5); it.write(ByteArray(40_000)) }
            var kept = 0L
            var written = 0L
            assertTrue(LocalSftpDelivery.deliver(context, review(), password, true, null, { phase, count ->
                if (phase == SftpDelivery.Phase.PREFIX) kept = count
                if (phase == SftpDelivery.Phase.WRITE) written = count
            }) { true })
            assertEquals(settled, kept)
            assertEquals(bytes.size.toLong(), kept + written)
            val saved = files("one").single { it.name.startsWith("copy-") }
            assertArrayEquals(bytes, saved.readBytes())
            val reviewed = review()
            val record = LocalSftpDelivery.history(context, reviewed).single()
            assertTrue(LocalSftpDelivery.recheck(context, reviewed, record, password) { true })

            // A retrieval that stops keeps its private partial, and the next asks only for the rest.
            fun sibling(active: () -> Boolean = { true }) = SftpRetrieval.siblingFile(context,
                LocalSftpDelivery.FromSftp(reviewed, record) { true }, password, "test", active)
            assertNull(runCatching { sibling { stages().none { it.length() > 5_000_000 } } }.getOrNull())
            val partial = stages().single()
            assertTrue("${partial.length()}", partial.length() in 1L until bytes.size)
            assertArrayEquals(bytes.copyOf(partial.length().toInt()), partial.readBytes())
            val received = requireNotNull(sibling())
            assertArrayEquals(bytes, received.readBytes())

            // Kept bytes that are wrong can never verify; they are dropped and the next attempt starts over.
            received.writeBytes(ByteArray(1024 * 1024))
            assertNull(sibling())
            assertTrue(stages().isEmpty())

            // The server's copy changed: nothing private or published is left from it.
            RandomAccessFile(saved, "rw").use { val old = it.read(); it.seek(0); it.write(old xor 1) }
            assertNull(sibling())
            assertTrue(stages().isEmpty())
            assertTrue(runCatching { LocalSftpDelivery.recheck(context, reviewed, record, password) { true } }.isFailure)
            RandomAccessFile(saved, "rw").use { val old = it.read(); it.seek(0); it.write(old xor 1) }

            // A second folder on the same account gets the bytes that came from the first.
            assertTrue(LocalSftpDelivery.deliver(context, review(place("two")), password, true,
                LocalSftpDelivery.FromSftp(reviewed, record) { true }) { true })
            assertArrayEquals(bytes, files("two").single().readBytes())
            assertFalse(LocalSftpDelivery.deliver(context, review(place("two")), password, true,
                LocalSftpDelivery.FromSftp(reviewed, record) { true }) { true })
            assertTrue(stages().isEmpty())

            relayThroughWebDav(source, reviewed, record, bytes)

            // A damaged source is refused before anything is sent.
            files("two").forEach { it.delete() }
            file.writeBytes(bytes.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() })
            assertFalse(runCatching { LocalSftpDelivery.recheck(context, reviewed, record, password) { true } }.getOrDefault(false))
            assertTrue(files("two").isEmpty())
            files("one").forEach { it.delete() }
            println("CHUNKS_SFTP_LARGE: identity=${if (v2) "v2" else "v1"} bytes=${bytes.size} kept=$kept verified=true")
        }
    }

    private fun relayThroughWebDav(source: LocalWebDavDelivery.Source, reviewed: LocalSftpDelivery.Review,
                                   record: LocalWebDavReceiptJournal.Pending, bytes: ByteArray) {
        val key = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        val shared = File(System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty())
        if (key.isEmpty() || !shared.isDirectory) return
        val delivery = WebDavDelivery({ listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) },
            WebDavLoopback())
        val name = "sftp-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        assertTrue(File(shared, name).mkdirs())
        val dav = delivery.inspect(requireNotNull(
            WebDavPlace.review("https://dav.interop.example/collection/$name/", "fixture", key))) { true }
        val sent = SftpRetrieval.relay(context, reviewed, record, password, dav) { true }
        assertTrue("$sent", sent is LocalWebDavDelivery.Outcome.Verified)
        val copy = File(shared, name).listFiles().orEmpty().single()
        assertArrayEquals(bytes, copy.readBytes())
        assertTrue(stages().isEmpty())
        // And back: a new SFTP folder receives the WebDAV copy.
        val back = File(root, "two")
        back.listFiles().orEmpty().forEach { it.delete() }
        val receipt = LocalWebDavReceiptJournal(context).verified(source.scope, dav.place.scope).single()
        val target = LocalSftpDelivery.review(context, source, place("three"))
        assertNotNull(target)
        assertTrue(LocalSftpDelivery.deliver(context, target, password, true,
            LocalSftpDelivery.FromDav(source, dav, receipt) { true }) { true })
        assertArrayEquals(bytes, files("three").single().readBytes())
        files("three").forEach { it.delete() }
        assertTrue(stages().isEmpty())
        copy.delete()
        File(shared, name).delete()
        println("CHUNKS_SFTP_LARGE: relayed to and from WebDAV")
    }
}
