package io.github.gamesbyian.chunks.engine

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalWebDavDelivery
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.MAX_DAV_STREAM_BYTES
import io.github.gamesbyian.chunks.MAX_DAV_UPLOAD_BYTES
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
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

    private class Loopback : TorrentLinkTransport {
        val verbs = mutableListOf<String>()
        private fun open(uri: URI, verb: String, headers: Map<String, String>) =
            (URI("http://127.0.0.1:20896" + uri.rawPath).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = verb
                headers.forEach(::setRequestProperty)
                verbs += verb
            }
        private fun hop(connection: HttpURLConnection) = object : TorrentLinkHop {
            override val status = connection.responseCode
            override val contentLength = connection.contentLengthLong
            override fun header(name: String): String? = connection.getHeaderField(name)
            override fun body(): InputStream = if (status >= 400) connection.errorStream else connection.inputStream
            override fun close() = connection.disconnect()
        }
        override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Missing authorization")
        override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>) =
            hop(open(uri, "GET", headers))
        override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                          authorization: String, current: () -> Boolean): TorrentLinkHop {
            val http = java.net.http.HttpClient.newHttpClient()
            val response = http.send(java.net.http.HttpRequest.newBuilder(URI("http://127.0.0.1:20896" + uri.rawPath))
                .header("Authorization", authorization).header("Depth", "0")
                .method("PROPFIND", java.net.http.HttpRequest.BodyPublishers.ofString(
                    """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>""")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofByteArray())
            return object : TorrentLinkHop {
                override val status = response.statusCode()
                override val contentLength = response.body().size.toLong()
                override fun header(name: String): String? = response.headers().firstValue(name).orElse(null)
                override fun body() = response.body().inputStream()
                override fun close() = Unit
            }
        }
        override fun createDavStream(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                                     size: Long, source: InputStream, progress: (Long) -> Unit,
                                     current: () -> Boolean): TorrentLinkHop {
            check(current())
            val connection = open(uri, "PUT", mapOf("Authorization" to authorization, "If-None-Match" to "*"))
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(size)
            connection.outputStream.use { source.copyTo(it) }
            return hop(connection)
        }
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

            val transport = Loopback()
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
            assertEquals(listOf("PUT", "GET"), transport.verbs)

            val compared = LocalWebDavDelivery.recheck(context, source, delivery, place, listOf(record), true, { true })
            assertTrue("$compared", compared is LocalWebDavDelivery.Outcome.Comparison &&
                "Local bytes match receipt" in compared.report && "Verified against receipt" in compared.report)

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
