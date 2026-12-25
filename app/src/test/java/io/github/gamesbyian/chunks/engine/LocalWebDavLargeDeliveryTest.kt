package io.github.gamesbyian.chunks.engine

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalWebDavDelivery
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.MAX_DAV_STREAM_BYTES
import io.github.gamesbyian.chunks.MAX_DAV_UPLOAD_BYTES
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.net.InetAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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

/** O094: a file too large to hold is delivered and read back through a REAL WebDAV server
 * (tools/interop/start_webdav_fixture.py). Loopback stands in for the pinned HTTPS connection only. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalWebDavLargeDeliveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    /** An ordinary v1 pack: files in folders, with pieces that hold the end of one file and the start of the next. */
    @Test fun oneFileOfAnOrdinaryV1PackIsDelivered() {
        val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
        val key = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && key.isNotEmpty())
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder())).also { it.start(); engines += it }
        val save = temp.newFolder()
        val pack = File(save, "Show (2026)")
        val entries = listOf("Season 1/e01.srt" to 1_237, "Season 1/e02.mkv" to MAX_DAV_UPLOAD_BYTES + 70_001, "Season 2/e01.mkv" to MAX_DAV_UPLOAD_BYTES + 90_011,
            "note.txt" to 13).mapIndexed { n, (path, size) ->
            val file = File(pack, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(size).also { Random(n + 20L).nextBytes(it) }) }
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(path.split('/'), size.toLong()) { file.inputStream() }
        }
        val torrent = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request("Show (2026)", entries, pieceLength = 262144)).torrent
        val added = (engine.addStoppedChecked(torrent, save) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
        val sources = LocalWebDavDelivery.reviewSources(engine, requireNotNull(engine.exactStatus(added.infoHash)), MAX_DAV_STREAM_BYTES)
        assertEquals(4, sources.size)
        val transport = io.github.gamesbyian.chunks.storage.WebDavLoopback()
        val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val delivery = WebDavDelivery({ listOf(pin) }, transport)
        val place = delivery.inspect(requireNotNull(
            WebDavPlace.review("https://dav.interop.example/collection/", "fixture", key))) { true }
        // Both share pieces at both ends.
        for (name in listOf("Season 1/e02.mkv", "Season 2/e01.mkv")) {
            val source = sources.single { it.memberPath == "Show (2026)/$name" }
            val sent = LocalWebDavDelivery.send(context, source, delivery, place, true, { true })
            assertTrue("$sent", sent is LocalWebDavDelivery.Outcome.Verified)
            assertArrayEquals("Only this file's bytes are sent", File(pack, name).readBytes(),
                File(root, (sent as LocalWebDavDelivery.Outcome.Verified).name).readBytes())
        }
        // With a damaged neighbour the shared piece cannot be proven, so nothing is sent.
        File(pack, "note.txt").writeBytes(ByteArray(13))
        val held = File(root).list().orEmpty().size
        assertTrue(LocalWebDavDelivery.send(context, sources.single { it.memberPath.endsWith("Season 2/e01.mkv") }, delivery, place, true,
            { true }) is LocalWebDavDelivery.Outcome.Refused)
        assertEquals(held, File(root).list().orEmpty().size)
        println("CHUNKS_WEBDAV_SHARED_PIECES: delivered=2 damaged_neighbour=refused")
    }

    @Test fun aLargeFileIsStreamedReadBackAndCompared() {
        val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
        val key = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && key.isNotEmpty())
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder())).also { it.start(); engines += it }
        for (v2 in listOf(false, true)) {
            val save = temp.newFolder()
            val name = if (v2) "large-v2.bin" else "large-v1.bin"
            val bytes = ByteArray(MAX_DAV_UPLOAD_BYTES + 70_001).also { Random(if (v2) 5L else 6L).nextBytes(it) }
            val file = File(save, name).apply { writeBytes(bytes) }
            val torrent = org.libtorrent4j.TorrentBuilder().path(file).pieceSize(262144).apply {
                if (v2) flags(org.libtorrent4j.TorrentBuilder.V2_ONLY) else flags(org.libtorrent4j.TorrentBuilder.V1_ONLY)
            }.generate().entry().bencode()
            val id = if (v2) io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity else null
            val added = ((if (id != null) engine.addStoppedChecked(torrent, save, id)
                else engine.addStoppedChecked(torrent, save)) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val row = requireNotNull(if (id != null) engine.exactStatus(id) else engine.exactStatus(added.infoHash))
            assertTrue("held-in-memory routes never see it",
                LocalWebDavDelivery.reviewSources(engine, row).isEmpty())
            val source = LocalWebDavDelivery.reviewSources(engine, row, MAX_DAV_STREAM_BYTES).single()
            assertNull(runCatching { LocalWebDavDelivery.read(source) { true } }.getOrNull())
            assertEquals(sha256(bytes), LocalWebDavDelivery.localDigest(source) { true })

            val transport = io.github.gamesbyian.chunks.storage.WebDavLoopback()
            val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
            val delivery = WebDavDelivery({ listOf(pin) }, transport)
            val place = delivery.inspect(requireNotNull(
                WebDavPlace.review("https://dav.interop.example/collection/", "fixture", key))) { true }
            val sent = LocalWebDavDelivery.send(context, source, delivery, place, false, { true })
            assertTrue("$sent", sent is LocalWebDavDelivery.Outcome.Verified)
            val saved = File(root, (sent as LocalWebDavDelivery.Outcome.Verified).name)
            assertArrayEquals(bytes, saved.readBytes())
            val record = LocalWebDavReceiptJournal(context).verified(source.scope, place.place.scope).single()
            assertEquals(bytes.size.toLong(), record.size)
            assertEquals(sha256(bytes), record.digest)
            assertEquals(listOf("PROPFIND", "PUT", "GET"), transport.verbs)

            val compared = LocalWebDavDelivery.recheck(context, source, delivery, place, listOf(record), true, { true })
            assertTrue("$compared", compared is LocalWebDavDelivery.Outcome.Comparison &&
                "Local bytes match receipt" in compared.report && "Verified against receipt" in compared.report)

            // A copy to another folder goes through private cache and is read back there.
            val second = "relay-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
            assertTrue(File(root, second).mkdirs())
            val other = delivery.inspect(requireNotNull(WebDavPlace.review(
                "https://dav.interop.example/collection/$second/", "fixture", key))) { true }
            val relayed = LocalWebDavDelivery.relay(context, source, place, record, other, current = { true })
            assertTrue((relayed as? LocalWebDavDelivery.Outcome.Refused)?.message ?: relayed.toString(), relayed is LocalWebDavDelivery.Outcome.Verified)
            val copy = File(root, "$second/${(relayed as LocalWebDavDelivery.Outcome.Verified).name}")
            assertArrayEquals(bytes, copy.readBytes())
            assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
            copy.delete(); File(root, second).delete()

            // Retrieval keeps the staged file only when the server still returns the delivered bytes.
            val stage = File(temp.newFolder(), "stage.part")
            fun fetch() = io.github.gamesbyian.chunks.WebDavRetrieval.download(context, source, place, record, stage, {}, { true })
            assertTrue(fetch())
            assertArrayEquals(bytes, stage.readBytes())
            val original = saved.readBytes()
            val written = java.nio.file.Files.getLastModifiedTime(saved.toPath())
            saved.writeBytes(original.copyOf().also { it[0] = (it[0] + 1).toByte() })
            assertTrue(!fetch() && !stage.exists())
            saved.writeBytes(original)
            // The server's version tag includes the time, and this is the delivered version again.
            java.nio.file.Files.setLastModifiedTime(saved.toPath(), written)

            // A dropped connection keeps what arrived, and the next attempt asks only for the rest.
            transport.cutDownloadAfter = 3 * 1024 * 1024
            assertTrue(runCatching { fetch() }.getOrDefault(false).not())
            assertArrayEquals(bytes.copyOf(3 * 1024 * 1024), stage.readBytes())
            transport.ranges.clear()
            assertTrue(fetch())
            assertEquals(listOf("bytes=${3 * 1024 * 1024}-"), transport.ranges)
            assertArrayEquals(bytes, stage.readBytes())

            // Kept bytes that are wrong can never verify; they are dropped and the next attempt starts over.
            stage.writeBytes(ByteArray(1024 * 1024))
            assertTrue(!fetch() && !stage.exists())
            transport.ranges.clear()
            assertTrue(fetch() && transport.ranges.isEmpty())

            // Folder review takes a large member beside a small one instead of failing the page.
            val folder = io.github.gamesbyian.chunks.DeliveryFolderCheck(LocalWebDavReceiptJournal(context), place.place.scope)
            val rows = folder.plan(listOf(io.github.gamesbyian.chunks.DeliveryFolderCheck.Member(source.scope, source.size),
                io.github.gamesbyian.chunks.DeliveryFolderCheck.Member("0".repeat(64), 10L)))
            assertEquals(record, rows.first().receipt)
            assertTrue(rows.last().missing)

            // A damaged source is refused before anything is sent.
            file.writeBytes(bytes.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() })
            transport.verbs.clear()
            val refused = LocalWebDavDelivery.send(context, source, delivery, place, false, { true })
            assertTrue("$refused", refused is LocalWebDavDelivery.Outcome.Refused)
            assertTrue(transport.verbs.isEmpty())
            saved.delete()
            println("CHUNKS_WEBDAV_LARGE: identity=${if (v2) "v2" else "v1"} bytes=${bytes.size} verified=true")
        }
    }
}
