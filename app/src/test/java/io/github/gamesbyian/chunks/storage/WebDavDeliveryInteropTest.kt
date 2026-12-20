package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.DeliveryFolderCheck
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.create.AtomDelivery
import io.github.gamesbyian.chunks.create.HostedAtom
import io.github.gamesbyian.chunks.create.publicSnapshotAddress
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import io.github.gamesbyian.chunks.create.PublicShareCollectionStore
import io.github.gamesbyian.chunks.create.PublicShareExportFormat
import io.github.gamesbyian.chunks.create.PublicShareManifest
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.time.Instant
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebDavDeliveryInteropTest {
    @Test fun authenticatedCollectionCreatesOneIndependentCopyAndRefusesASecondWrite() {
        val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
        val password = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        assumeTrue("Only with the configured disposable WebDAV process", root.isNotEmpty() && password.isNotEmpty())
        val expected = "completed fixture bytes".encodeToByteArray()
        val name = "verified-delivery.bin"
        val destination = Path.of(root).resolve(name)
        val source = Path.of(root).resolve("existing-source.bin")
        Files.write(source, expected)
        val host = "dav.interop.example"
        val place = requireNotNull(WebDavPlace.review("https://$host/collection/", "fixture", password))
        val requests = ArrayList<String>()
        val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(3)).build()
        var loseResponse = false
        val transport = object : TorrentLinkTransport {
            private fun send(uri: URI, verb: String, values: Map<String, String>, body: ByteArray? = null): TorrentLinkHop {
                require(uri.scheme == "https" && uri.host == host && uri.rawPath.startsWith("/collection/"))
                val local = URI("http://127.0.0.1:20896" + uri.rawPath)
                val request = HttpRequest.newBuilder(local).timeout(Duration.ofSeconds(5))
                values.forEach { (name, value) -> request.header(name, value) }
                requests += verb
                val response = http.send(request.method(verb, body?.let(HttpRequest.BodyPublishers::ofByteArray)
                    ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray())
                if (loseResponse && verb == "PUT") throw java.io.IOException("Lost reply")
                return object : TorrentLinkHop {
                    override val status = response.statusCode()
                    override val contentLength = response.body().size.toLong()
                    override fun header(name: String): String? = response.headers().firstValue(name).orElse(null)
                    override fun body() = response.body().inputStream()
                    override fun close() = Unit
                }
            }

            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Missing authorization")
            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>) =
                send(uri, "GET", headers)
            override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String, current: () -> Boolean) =
                send(uri, "PROPFIND", mapOf("Authorization" to authorization, "Depth" to "0", "Content-Type" to "application/xml"),
                    """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>""".encodeToByteArray())
            override fun createDavObject(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                         authorization: String, bytes: ByteArray, progress: (Long) -> Unit, current: () -> Boolean): TorrentLinkHop {
                check(current())
                return send(uri, "PUT", mapOf("Authorization" to authorization, "If-None-Match" to "*"), bytes)
            }
        }
        val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val delivery = WebDavDelivery({ listOf(pin) }, transport)
        val unauthenticated = requireNotNull(WebDavPlace.review("https://$host/collection/", "fixture", "rejected"))
        assertTrue(runCatching { delivery.inspect(unauthenticated) { true } }.isFailure)
        val review = delivery.inspect(place) { true }
        assertFalse(Files.exists(destination))
        val tag = requireNotNull(delivery.create(review, name, expected) { true })
        assertTrue(delivery.verify(review, name, expected.size.toLong(), sha256(expected), tag) { true })
        assertArrayEquals(expected, Files.readAllBytes(destination))
        assertNull(delivery.create(review, name, byteArrayOf(1, 2, 3)) { true })
        assertArrayEquals(expected, Files.readAllBytes(destination))
        assertArrayEquals(expected, Files.readAllBytes(source))
        assertEquals(listOf("PROPFIND", "PROPFIND", "PUT", "GET", "PUT"), requests)

        // Independent provider tree, private app journal and a second payload spanning upload blocks.
        val folderReceipts = Files.createTempDirectory("folder-receipts")
        val secondName = "verified-folder.bin"
        val second = ByteArray(524291) { (it % 251).toByte() }
        val other = Path.of(root).resolve(secondName)
        val members = listOf(expected, second).mapIndexed { index, data ->
            val scope = sha256("member-$index".encodeToByteArray())
            val filename = if (index == 0) name else secondName
            val length = data.size.toLong()
            val intent = LocalWebDavReceiptJournal.Intent(scope, place.scope, filename, length, sha256(data))
            val log = LocalWebDavReceiptJournal(folderReceipts)
            requireNotNull(log.tryBegin((index + 1).toString().repeat(32), intent)).use {
                val version = if (index == 0) tag else requireNotNull(delivery.create(review, filename, data) { true })
                it.append(org.json.JSONObject().put("etag", version).toString())
                assertTrue(delivery.verify(review, filename, length, intent.digest, version) { true })
                it.append(LocalWebDavReceiptJournal.CONFIRMED)
            }
            DeliveryFolderCheck.Member(scope, length)
        }
        assertArrayEquals(second, Files.readAllBytes(other))
        val folder = DeliveryFolderCheck(LocalWebDavReceiptJournal(folderReceipts), place.scope)
        val rows = folder.plan(members)
        fun compare() = requireNotNull(folder.compare(rows, { true }, { member ->
            sha256(if (member == members.first()) Files.readAllBytes(source) else second)
        }) { receipt ->
            delivery.readback(review, receipt.name, receipt.size, receipt.digest, receipt.etag) { true }
        })
        requests.clear()
        assertEquals(listOf(true, true), compare().map { it.matched })
        // Change only the disposable provider side. The comparison must never repair or replace it.
        Files.write(other, byteArrayOf(42))
        val changed = compare()
        assertTrue(changed.first().matched)
        assertFalse(changed.last().matched)
        assertTrue(changed.last().message.contains(WebDavDelivery.Readback.VERSION.description))
        assertEquals(List(4) { "GET" }, requests)
        assertArrayEquals(byteArrayOf(42), Files.readAllBytes(other))
        assertArrayEquals(expected, Files.readAllBytes(destination))
        assertArrayEquals(expected, Files.readAllBytes(source))

        val store = PublicShareCollectionStore(object : PublicShareCollectionStore.Storage {
            var saved: String? = null
            override fun read() = saved
            override fun commit(value: String): Boolean { saved = value; return true }
        }, PublicShareCollectionStore.Authority())
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("example.bin",
            listOf(TorrentMetainfoBuilder.Entry(listOf("example.bin"), expected.size.toLong()) { expected.inputStream() })))
        val entry = PublicShareManifest.review(torrent, false, "Public example", "Description", Instant.EPOCH)
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            store.addNew(requireNotNull(store.observe()), entry) { true })
        val snapshot = requireNotNull(store.observe())
        val ids = setOf(entry.shareId)
        val journal = Files.createTempDirectory("atom-receipts")
        fun plan() = requireNotNull(AtomDelivery.review(store, snapshot, ids, review))
        val first = plan()
        requests.clear()
        assertEquals(AtomDelivery.Result.STALE, first.run(journal, true) { false })
        assertTrue(requests.isEmpty())
        loseResponse = true
        assertTrue(runCatching { first.run(journal, true) { true } }.exceptionOrNull() is java.io.IOException)
        assertArrayEquals(entry.bytes(PublicShareExportFormat.ATOM), Files.readAllBytes(Path.of(root).resolve(first.name)))
        assertEquals(AtomDelivery.Result.MATCH, plan().run(journal, true) { true })
        assertEquals(AtomDelivery.Result.MATCH, plan().run(journal, false) { true })
        assertEquals(listOf("PUT", "GET", "GET"), requests)
        loseResponse = false
        val revised = entry.revise("Public example 2", "Description", Instant.ofEpochSecond(2))
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            store.revise(snapshot, entry.shareId, revised) { true })
        assertEquals(AtomDelivery.Result.STALE, first.run(journal, true) { true })
        val next = requireNotNull(AtomDelivery.review(store, requireNotNull(store.observe()), ids, review))
        assertFalse(first.name == next.name)
        assertEquals(AtomDelivery.Result.MATCH, next.run(journal, true) { true })
        assertArrayEquals(entry.bytes(PublicShareExportFormat.ATOM), Files.readAllBytes(Path.of(root).resolve(first.name)))
        assertArrayEquals(revised.bytes(PublicShareExportFormat.ATOM), Files.readAllBytes(Path.of(root).resolve(next.name)))
        assertEquals(listOf("PUT", "GET", "GET", "PUT", "GET"), requests)

        // A separate, anonymous reader exposes only the two delivered snapshots over loopback.
        val publicFolder = "https://public.interop.example/shares/"
        val oldUrl = requireNotNull(publicSnapshotAddress(publicFolder, first.name))
        val newUrl = requireNotNull(publicSnapshotAddress(publicFolder, next.name))
        val substitute = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/shares/") { request ->
            request.use {
                val file = when (it.requestURI.path) {
                    "/shares/" + first.name -> if (substitute.get()) next.name else first.name
                    "/shares/" + next.name -> next.name
                    else -> error("Unexpected publication path")
                }
                require(it.requestMethod == "GET" && it.requestURI.rawQuery == null &&
                    it.requestHeaders.getFirst("Authorization") == null && it.requestHeaders.getFirst("Cookie") == null)
                val body = Files.readAllBytes(Path.of(root).resolve(file))
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        try {
            val reads = mutableListOf<String>()
            val reader = HostedAtom({ listOf(pin) }, object : TorrentLinkTransport {
                override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Missing headers")
                override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                    headers: Map<String, String>): TorrentLinkHop {
                    require(uri.toString() in setOf(oldUrl, newUrl) && addresses == listOf(pin))
                    reads.add(uri.toString())
                    val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:" + server.address.port + uri.rawPath))
                        .timeout(Duration.ofSeconds(5))
                    headers.forEach { (key, value) -> builder.header(key, value) }
                    val result = http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofByteArray())
                    return object : TorrentLinkHop {
                        override val status = result.statusCode()
                        override val contentLength = result.body().size.toLong()
                        override fun header(name: String): String? = result.headers().firstValue(name).orElse(null)
                        override fun body() = result.body().inputStream()
                        override fun close() = Unit
                    }
                }
            })
            assertNull(reader.receive(oldUrl) { false })
            assertTrue(reads.isEmpty())
            assertEquals(HostedAtom.Check.Exact, reader.inspect(oldUrl, entry.bytes(PublicShareExportFormat.ATOM)) { true })
            val received = requireNotNull(reader.receive(oldUrl) { true }).single()
            assertEquals(entry.title, received.title)
            assertEquals(entry.magnet, received.magnet)
            assertEquals(revised.title, requireNotNull(reader.receive(newUrl) { true }).single().title)
            substitute.set(true)
            assertNull(reader.receive(oldUrl) { true })
            assertEquals(listOf(oldUrl, oldUrl, newUrl, oldUrl), reads)
        } finally {
            server.stop(0)
        }
    }
}
