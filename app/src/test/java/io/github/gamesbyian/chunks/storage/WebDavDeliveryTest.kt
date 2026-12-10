package io.github.gamesbyian.chunks.storage

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.net.InetAddress
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebDavDeliveryTest {
    private val bytes = "verified fixture bytes".encodeToByteArray()
    private val etag = "\"object-generation-a\""
    private val uri = URI("https://dav.example/collection/")
    private val place get() = requireNotNull(WebDavPlace.review(uri.toString(), "account", "fixture-key"))
    private val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))

    private fun collection(href: String) = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>$href</d:href>
        <d:propstat><d:prop><d:resourcetype><d:collection /></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status>
        </d:propstat></d:response></d:multistatus>""".encodeToByteArray()

    @Test fun onlyAnExactCollectionQualifiesAndNoCredentialCanBeEmbeddedInTheAddress() {
        assertTrue(WebDavDelivery.matchesCollection(uri, collection("/collection/")))
        assertFalse(WebDavDelivery.matchesCollection(uri, collection("https://different.example/collection/")))
        assertFalse(WebDavDelivery.matchesCollection(uri, collection("/other/")))
        assertFalse(WebDavDelivery.matchesCollection(uri, "<!DOCTYPE a>".encodeToByteArray() + collection("/collection/")))
        listOf("http://dav.example/collection/", "https://user:key@dav.example/collection/", "https://dav.example/%2e%2e/",
            "https://dav.example/collection/?secret=key", "https://dav.example/c%2follection/").forEach {
            assertNull(WebDavPlace.review(it, "account", "fixture-key"))
        }
        assertFalse(place.toString().contains("fixture-key"))
    }

    @Test fun serverAcknowledgementRequiresIndependentSameObjectReadback() {
        val seen = ArrayList<String>()
        var current = true
        var responseBytes = bytes
        var responseTag = etag
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Missing exact authorization")
            override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String): TorrentLinkHop {
                assertEquals(this@WebDavDeliveryTest.uri, uri)
                assertEquals(place.authorization, authorization)
                assertEquals(listOf(ip), addresses)
                seen += "inspect"
                return hop(207, collection("/collection/"))
            }

            override fun createDavObject(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                                         bytes: ByteArray): TorrentLinkHop {
                assertEquals(place.objectUri("fixture-copy.bin"), uri)
                assertEquals(place.authorization, authorization)
                assertTrue(bytes.contentEquals(this@WebDavDeliveryTest.bytes))
                seen += "create"
                return hop(201, ByteArray(0), etag)
            }

            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                assertEquals(place.objectUri("fixture-copy.bin"), uri)
                assertEquals(etag, headers["If-Match"])
                assertEquals(place.authorization, headers["Authorization"])
                seen += "readback"
                return hop(200, responseBytes, responseTag)
            }
        }
        val delivery = WebDavDelivery({ listOf(ip) }, transport)
        val review = delivery.inspect(place) { current }
        assertEquals(listOf("inspect"), seen)
        val actual = delivery.create(review, "fixture-copy.bin", bytes) { current }
        assertEquals(etag, actual)
        assertEquals(listOf("inspect", "create"), seen)
        fun verify() = delivery.verify(review, "fixture-copy.bin", bytes.size.toLong(), sha256(bytes), etag) { current }
        assertTrue(verify())
        responseBytes = bytes.copyOf().apply { this[0] = 0 }
        assertFalse(verify())
        responseBytes = bytes
        responseTag = "\"changed-generation\""
        assertFalse(verify())
        current = false
        assertTrue(runCatching { verify() }.isFailure)
        assertEquals(listOf("inspect", "create", "readback", "readback", "readback"), seen)
    }

    @Test fun unresolvedReceiptSurvivesReopenAndRequiresAnIndependentObservation() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val source = sha256("source".encodeToByteArray())
        val intent = LocalWebDavReceiptJournal.Intent(source, place.scope, "fixture-copy.bin", bytes.size.toLong(), sha256(bytes))
        val first = "a".repeat(32)
        val next = "b".repeat(32)
        val journal = LocalWebDavReceiptJournal(context)
        requireNotNull(journal.tryBegin(first, intent)).use { it.append("""{"etag":"\"object-generation-a\""}""") }
        val reopened = LocalWebDavReceiptJournal(context)
        val pending = requireNotNull(reopened.findPending(source, place.scope))
        assertEquals(etag, pending.etag)
        assertEquals(first, pending.id)
        assertNull(reopened.tryBegin(next, intent))
        assertTrue(reopened.confirm(pending))
        assertNull(LocalWebDavReceiptJournal(context).findPending(source, place.scope))
        val later = LocalWebDavReceiptJournal(context).tryBegin(next, intent)
        assertNotNull(later)
        later?.close()
    }

    private fun hop(code: Int, value: ByteArray, etag: String? = null) = object : TorrentLinkHop {
        override val status = code
        override val contentLength = value.size.toLong()
        override fun header(name: String): String? = etag.takeIf { name == "ETag" }
        override fun body() = value.inputStream()
        override fun close() = Unit
    }
}
