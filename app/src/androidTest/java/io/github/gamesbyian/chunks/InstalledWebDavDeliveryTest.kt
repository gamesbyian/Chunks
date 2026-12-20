package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class InstalledWebDavDeliveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun lostWriteResponseHoldsTheCopyUntilAReviewedReadbackAfterReopening() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "webdav-delivery").toFile()
        val bytes = Random(root.name.hashCode()).nextBytes(65_537)
        val source = root.resolve("seed-file.bin").apply { writeBytes(bytes) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        val destination = root.resolve("provider-object")
        val collection = URI("https://dav.example/owned/")
        val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val inspectionCount = AtomicInteger()
        val writeCount = AtomicInteger()
        val readCount = AtomicInteger()
        val objectUri = AtomicReference<URI>()
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Missing exact sign-in")

            override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                              authorization: String, current: () -> Boolean): TorrentLinkHop {
                assertEquals(collection, uri)
                assertEquals(listOf(pin), addresses)
                assertTrue(authorization.startsWith("Basic "))
                inspectionCount.incrementAndGet()
                return hop(207, """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/owned/</D:href>
                    <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>
                    <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>""".encodeToByteArray())
            }

            override fun createDavObject(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                         authorization: String, bytes: ByteArray, progress: (Long) -> Unit, current: () -> Boolean): TorrentLinkHop {
                assertTrue(current())
                assertEquals(collection, uri.resolve("."))
                assertEquals(1, writeCount.incrementAndGet())
                objectUri.set(uri)
                destination.writeBytes(bytes)
                throw IOException("Disposable provider committed the bytes, then lost the response")
            }

            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                assertEquals(objectUri.get(), uri)
                assertTrue(headers.getValue("Authorization").startsWith("Basic "))
                assertEquals(null, headers["If-Match"])
                readCount.incrementAndGet()
                return hop(200, destination.readBytes(), "\"test-object-generation\"")
            }
        }
        try {
            engine.start()
            val torrent = TorrentBuilder().path(source).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()
            val added = (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
            compose.waitUntil(30_000) { engine.status(added.infoHash)?.state == LocalTransferState.SEEDING }
            val ready = requireNotNull(engine.status(added.infoHash))
            compose.setContent {
                ChunksTheme {
                    LocalWebDavDeliveryEntry(ready, { engine }, enabled = true) { WebDavDelivery({ listOf(pin) }, transport) }
                }
            }
            fun press(label: String) = LazyComposeActions.activateOnce(compose, hasText(label) and hasClickAction())
            fun label(text: String) = compose.waitUntil(35_000) {
                compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().size == 1
            }
            fun review() {
                press("Deliver to WebDAV…")
                val fields = listOf(
                    "HTTPS collection address ending in /" to collection.toString(),
                    "WebDAV username" to "fixture",
                    "WebDAV password" to "temporary-fixture-key"
                )
                fields.forEach { (name, value) ->
                    compose.onNode(hasSetTextAction() and hasText(name)).performTextInput(value)
                }
                press("Review destination")
                label("seed-file.bin ·")
            }
            review()
            assertEquals(1, inspectionCount.get())
            assertEquals(0, writeCount.get())
            press("Create WebDAV copy")
            label("Delivery needs readback")
            assertArrayEquals(bytes, destination.readBytes())
            assertEquals(0, readCount.get())
            press("Close")
            review()
            label("Pending WebDAV copy ·")
            label("compare with saved SHA-256")
            assertTrue(compose.onAllNodes(hasText("Create WebDAV copy")).fetchSemanticsNodes().isEmpty())
            assertEquals(1, writeCount.get())
            assertEquals(0, readCount.get())
            press("Check a prior delivery")
            label("Verified at the destination")
            assertEquals(1, readCount.get())
            assertEquals(2, inspectionCount.get())
            assertArrayEquals(bytes, source.readBytes())
            assertEquals(added.nativeReviewToken, engine.status(added.infoHash)?.nativeReviewToken)
            assertEquals(LocalTransferState.SEEDING, engine.status(added.infoHash)?.state)
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }

    private fun hop(code: Int, bytes: ByteArray, etag: String? = null) = object : TorrentLinkHop {
        override val status = code
        override val contentLength = bytes.size.toLong()
        override fun header(name: String): String? = etag.takeIf { name == "ETag" }
        override fun body() = bytes.inputStream()
        override fun close() = Unit
    }
}
