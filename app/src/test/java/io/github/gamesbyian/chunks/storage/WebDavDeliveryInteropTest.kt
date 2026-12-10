package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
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
        val transport = object : TorrentLinkTransport {
            private fun send(uri: URI, verb: String, values: Map<String, String>, body: ByteArray? = null): TorrentLinkHop {
                require(uri.scheme == "https" && uri.host == host && uri.rawPath.startsWith("/collection/"))
                val local = URI("http://127.0.0.1:20896" + uri.rawPath)
                val request = HttpRequest.newBuilder(local).timeout(Duration.ofSeconds(5))
                values.forEach { (name, value) -> request.header(name, value) }
                requests += verb
                val response = http.send(request.method(verb, body?.let(HttpRequest.BodyPublishers::ofByteArray)
                    ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray())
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
            override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                              authorization: String, current: () -> Boolean): TorrentLinkHop {
                check(current())
                return send(uri, "PROPFIND", mapOf("Authorization" to authorization, "Depth" to "0", "Content-Type" to "application/xml"),
                    """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>""".encodeToByteArray())
            }
            override fun createDavObject(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                         authorization: String, bytes: ByteArray, current: () -> Boolean): TorrentLinkHop {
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
    }
}
