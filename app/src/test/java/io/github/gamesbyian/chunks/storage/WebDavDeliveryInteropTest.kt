package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.DeliveryFolderCheck
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.create.AtomDelivery
import io.github.gamesbyian.chunks.create.AtomWithdrawal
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
import org.junit.Assert.assertSame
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
            override fun davCommand(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String, method: String,
                                    headers: Map<String, String>, current: () -> Boolean): TorrentLinkHop {
                check(current())
                return send(uri, method, mapOf("Authorization" to authorization) + headers)
            }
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

        val secondName = "verified-folder.bin"
        val second = ByteArray(524291) { (it % 251).toByte() }
        val other = Path.of(root).resolve(secondName)
        val secondTag = requireNotNull(delivery.create(review, secondName, second) { true })
        assertArrayEquals(second, Files.readAllBytes(other))
        fun compare() = listOf(
            delivery.readback(review, name, expected.size.toLong(), sha256(expected), tag) { true },
            delivery.readback(review, secondName, second.size.toLong(), sha256(second), secondTag) { true })
        requests.clear()
        assertEquals(listOf(WebDavDelivery.Readback.MATCH, WebDavDelivery.Readback.MATCH), compare())
        Files.write(other, byteArrayOf(42))
        assertEquals(listOf(WebDavDelivery.Readback.MATCH, WebDavDelivery.Readback.VERSION), compare())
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
        val selection = requireNotNull(AtomDelivery.ReviewedRevision.select(store, snapshot, ids))
        fun plan() = requireNotNull(AtomDelivery.review(selection, review))
        val first = plan()
        val staged = requireNotNull(first.revision.currentPayload()?.bytes)
        assertSame(staged, first.revision.currentPayload()?.bytes)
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
        assertNull(first.revision.currentPayload()?.bytes)
        val nextSelection = requireNotNull(AtomDelivery.ReviewedRevision.select(store, requireNotNull(store.observe()), ids))
        val next = requireNotNull(AtomDelivery.review(nextSelection, review))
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
        // O109: an older snapshot is found and taken down by its own digest. Everything else in the folder stays.
        val bystanders = Files.list(Path.of(root)).use { it.map(Path::toString).toList() }.toSet()
        val listed = AtomWithdrawal.list(review) { true }
        assertEquals(setOf(first.name, next.name), listed.map { it.name }.toSet())
        assertEquals(WebDavDelivery.Removal.REMOVED, AtomWithdrawal.remove(review, listed.single { it.name == first.name }) { true })
        assertEquals(bystanders - Path.of(root).resolve(first.name).toString(),
            Files.list(Path.of(root)).use { it.map(Path::toString).toList() }.toSet())
    }
}

/** Host JVM journal path. A second, independent HTTP reader checks a real provider without Android OS shadows. */
class WebDavFolderInteropTest {
    @Test fun reopenedFolderReadsOnlyMatchingLocalReceipts() {
        val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
        val key = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && key.isNotEmpty())
        val journal = Files.createTempDirectory("folder-receipts")
        val place = sha256("loopback collection".encodeToByteArray())
        val payloads = listOf("first", "second").map { it.encodeToByteArray() }
        val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        val auth = "Basic " + java.util.Base64.getEncoder().encodeToString("fixture:$key".encodeToByteArray())
        val names = mutableListOf<String>()
        fun read(name: String, tag: String?): HttpResponse<ByteArray> {
            require(name in setOf("check-0.bin", "check-1.bin", "check-2.bin"))
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:20896/collection/$name"))
                .timeout(Duration.ofSeconds(5)).header("Authorization", auth)
            if (tag != null) request.header("If-Match", tag)
            names += name
            return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray())
        }
        val members = payloads.mapIndexed { index, bytes ->
            val name = "check-$index.bin"
            val scope = sha256(name.encodeToByteArray())
            val size = bytes.size.toLong()
            val intent = LocalWebDavReceiptJournal.Intent(scope, place, name, size, sha256(bytes))
            val log = LocalWebDavReceiptJournal(journal)
            requireNotNull(log.tryBegin((index + 1).toString().repeat(32), intent)).use {
                Files.write(Path.of(root).resolve(name), bytes, java.nio.file.StandardOpenOption.CREATE_NEW)
                val response = read(name, null)
                assertEquals(200, response.statusCode())
                assertArrayEquals(bytes, response.body())
                // Simulate process death before verification, with one response lost before even recording its ETag.
                if (index == 1) it.append(org.json.JSONObject().put("etag", response.headers().firstValue("ETag").get()).toString())
            }
            DeliveryFolderCheck.Member(scope, size)
        }
        val folder = DeliveryFolderCheck(LocalWebDavReceiptJournal(journal), place)
        fun local(member: DeliveryFolderCheck.Member) = sha256(payloads[members.indexOf(member)])
        fun remote(receipt: LocalWebDavReceiptJournal.Pending): WebDavDelivery.Readback {
            val response = read(receipt.name, receipt.etag)
            return when (response.statusCode()) {
                412 -> WebDavDelivery.Readback.VERSION
                200 -> {
                    receipt.etag?.let { assertEquals(it, response.headers().firstValue("ETag").get()) }
                    assertEquals(receipt.digest, sha256(response.body()))
                    WebDavDelivery.Readback.MATCH
                }
                else -> error("Unexpected response")
            }
        }
        names.clear()
        val held = folder.plan(members)
        assertTrue(held.all { it.pending != null && it.receipt == null })
        val recovered = requireNotNull(folder.recover(held, { true }, ::local, ::remote))
        assertEquals(held.map { it.pending }, recovered.map { it.recovered })
        assertEquals(listOf("check-0.bin", "check-1.bin"), names)
        assertNull(folder.recover(held, { true }, { error("stale") }) { error("repeat") })
        val rows = DeliveryFolderCheck(LocalWebDavReceiptJournal(journal), place).plan(members)
        fun compare(review: List<DeliveryFolderCheck.Plan> = rows) =
            requireNotNull(folder.compare(review, { true }, ::local, ::remote))
        names.clear()
        assertEquals(listOf(true, true), compare().map { it.matched })
        val changed = Path.of(root).resolve("check-1.bin")
        Files.write(changed, byteArrayOf(42))
        assertEquals(listOf(true, false), compare().map { it.matched })
        assertEquals(listOf("check-0.bin", "check-1.bin", "check-0.bin", "check-1.bin"), names)
        val extra = "check-2.bin"
        val member = members.last()
        val intent = LocalWebDavReceiptJournal.Intent(member.scope, place, extra, member.size, sha256(payloads.last()))
        requireNotNull(LocalWebDavReceiptJournal(journal).tryBegin("3".repeat(32), intent)).use {
            Files.write(Path.of(root).resolve(extra), payloads.last(), java.nio.file.StandardOpenOption.CREATE_NEW)
            val response = read(extra, null)
            assertEquals(200, response.statusCode())
            assertArrayEquals(payloads.last(), response.body())
            it.append(org.json.JSONObject().put("etag", response.headers().firstValue("ETag").get()).toString())
        }
        names.clear()
        val mixed = folder.plan(members)
        val checked = requireNotNull(folder.recoverSelection(mixed, true, { true }, ::local, ::remote))
        assertEquals(listOf("check-0.bin", extra), names)
        assertEquals(listOf(null, extra), checked.map { it.recovered?.name })
        val updated = requireNotNull(folder.afterRecovery(mixed, checked))
        val manifest = requireNotNull(io.github.gamesbyian.chunks.matchedFolderReceipts(updated, checked))
        assertEquals(names, manifest.map { it.name })
        assertNull(folder.afterRecovery(mixed, checked.reversed()))
        names.clear()
        assertNull(folder.compare(rows, { true }, { error("Local") }) { error("Remote") })
        val fresh = folder.plan(members)
        val second = fresh.last()
        assertNull(second.receipt)
        val picked = second.choose(second.choices.single { it.name == extra })
        assertEquals(listOf(true, true), compare(listOf(fresh.first(), picked)).map { it.matched })
        assertEquals(listOf("check-0.bin", extra), names)
        assertArrayEquals(byteArrayOf(42), Files.readAllBytes(changed))
    }
}
