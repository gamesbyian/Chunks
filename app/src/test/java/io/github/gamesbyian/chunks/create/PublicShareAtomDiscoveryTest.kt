package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.discovery.FeedParse
import io.github.gamesbyian.chunks.discovery.readPublicCollection
import io.github.gamesbyian.chunks.discovery.FeedParser
import java.io.ByteArrayInputStream
import java.time.Instant
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.net.URI
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.gamesbyian.chunks.discovery.canSubscribe
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Existing Discovery parser acts as an independent recipient; no intake or network actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PublicShareAtomDiscoveryTest {
    @Test fun recipientRequiresOneCompleteAnonymousSnapshotAndCurrentPermission() {
        var address = "https://feeds.example/public/share.atom"
        val digest = "a".repeat(40)
        val magnet = "magnet:?xt=urn:btih:$digest"
        val bytes = PublicShareAtom.encode(listOf(PublicShareAtom.Entry("urn:chunks:share:1:$digest:",
            "Example", "Checked", magnet, Instant.parse("2026-12-13T12:00:00Z"))))
        var active = true
        var payload = bytes
        var statusCode = 200
        var calls = 0
        var afterRead = {}
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("unexpected")
            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                calls++
                assertEquals(address, uri.toString())
                assertEquals(setOf("Accept", "Accept-Encoding", "Cache-Control"), headers.keys)
                return object : TorrentLinkHop {
                    override val status = statusCode
                    override val contentLength = payload.size.toLong()
                    override fun header(name: String): String? = null
                    override fun body() = payload.inputStream()
                    override fun close() = afterRead()
                }
            }
        }
        val reader = HostedAtom({ listOf(InetAddress.getByName("192.0.2.1")) }, transport)
        assertNull(reader.receive(address) { false })
        assertNull(reader.receive("$address?token=test") { true })
        assertEquals(0, calls)
        assertEquals(magnet, reader.receive(address) { active }?.single()?.magnet)
        statusCode = 302
        assertNull(reader.receive(address) { active })
        statusCode = 200
        payload = bytes.decodeToString().replace("magnet:?", "magnet:?tr=extra&amp;").encodeToByteArray()
        assertNull(reader.receive(address) { active })
        payload = bytes
        val checksum = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val revision = requireNotNull(PublicShareManifest.previews(bytes, checksum, atomOnly = true))
        assertEquals(checksum, revision.digest)
        assertNull(PublicShareManifest.previews(bytes, "0".repeat(64), atomOnly = true))
        assertTrue(revision.accepts(checksum.uppercase()))
        assertFalse(revision.accepts(checksum.take(63)))
        assertFalse(revision.accepts(checksum + "0"))
        assertTrue(revision.canSubscribe(address, checksum))
        assertFalse(revision.canSubscribe(address, checksum.take(63)))
        assertFalse(revision.canSubscribe("$address?key=x", ""))
        address = "https://feeds.example/public/chunks-$checksum.atom"
        assertFalse(revision.canSubscribe(address, checksum))
        assertEquals(magnet, reader.receive(address) { active }?.single()?.magnet)
        payload = bytes.decodeToString().replace("Example", "Revised").encodeToByteArray()
        assertEquals(magnet, PublicShareManifest.previews(payload.decodeToString())?.single()?.magnet)
        assertFalse(requireNotNull(PublicShareManifest.previews(payload.decodeToString())).accepts(checksum))
        assertNull(reader.receive(address) { active })
        assertEquals(HostedAtom.Check.Unconfirmed, reader.inspect(address, payload) { active })
        payload = bytes
        afterRead = { active = false }
        assertNull(reader.receive(address) { active })
        assertEquals(7, calls)
    }

    @Test fun createdPublicDefinitionsRoundTripThroughTheExistingDiscoveryReader() {
        val data = ByteArray(32769) { (it % 239).toByte() }
        val request = TorrentMetainfoBuilder.Request("source.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("source.bin"), data.size.toLong()) { ByteArrayInputStream(data) }
        ), trackerTiers = listOf(listOf("https://tracker.example/announce?passkey=fixture-secret")))
        val variants = listOf(TorrentMetainfoBuilder.build(request),
            TorrentMetainfoBuilder.buildForShare(request, true),
            TorrentMetainfoBuilder.build(request.copy(hybrid = true)))
        val reviews = variants.mapIndexed { index, result ->
            PublicShareManifest.review(result, false, "Public & shared café $index", "Reviewed description",
                Instant.parse("2026-12-13T12:00:00Z").plusSeconds(index.toLong()))
        }
        val bytes = PublicShareManifest.collectionBytes(reviews, PublicShareExportFormat.ATOM)
        fun atom(vararg entries: PublicShareManifest) =
            PublicShareManifest.collectionBytes(entries.toList(), PublicShareExportFormat.ATOM)
        for (format in PublicShareExportFormat.entries) {
            val content = PublicShareManifest.collectionBytes(reviews, format)
            val received = requireNotNull(readPublicCollection(content.inputStream()) { true })
            assertTrue(received.accepts(""))
            assertTrue(received.accepts(io.github.gamesbyian.chunks.storage.sha256(content)))
            assertEquals(received.digest, PublicShareManifest.previews(content.decodeToString())?.digest)
            assertEquals(reviews.map { it.title }, received.map { it.title })
            assertEquals(reviews.map { it.magnet }, received.map { it.magnet })
            assertEquals(reviews.map { it.description }, received.map { it.description })
            var active = true
            assertNull(readPublicCollection(content.inputStream()) { active.also { active = false } })
        }
        val xml = bytes.decodeToString()
        for (bad in listOf(xml.replace("magnet:?", "magnet:?tr=extra&amp;"),
            xml.replace("term=\"public\"", "term=\"private\""), xml.replace("<entry>", "<!DOCTYPE feed><entry>"),
            xml.dropLast(8), xml.replace("urn:chunks:share:", "urn:wrong:"))) {
            assertNull(PublicShareManifest.previews(bad))
        }
        assertNull(readPublicCollection(ByteArray(PublicShareManifest.MAX_INPUT + 1).inputStream()) { true })
        val original = reviews.first()
        val revised = original.revise("Updated", "Summary", original.reviewedAt.plusSeconds(30))
        val reader = HostedAtom()
        val changes = reader.changes(atom(original, reviews[1]), atom(revised, reviews[2])) as HostedAtom.Check.Changes
        assertEquals(setOf(reviews[1].shareId), changes.missing)
        assertEquals(setOf(reviews[2].shareId), changes.additional)
        assertEquals(mapOf(original.shareId to listOf("title", "description", "date")), changes.revised)
        val pair = changes.details.getValue(original.shareId)
        assertEquals("Public timestamp is later", pair.chronology())
        assertEquals("Public timestamp is earlier", HostedAtom.Difference(pair.published, pair.selected).chronology())
        assertEquals(original.description, pair.selected?.description)
        assertEquals("Updated", pair.published?.title)
        assertNull(changes.details.getValue(reviews[1].shareId).published)
        assertNull(changes.details.getValue(reviews[2].shareId).selected)
        assertFalse(changes.toString().contains("Updated"))
        val summaryOnly = original.revise(original.title, "New summary", original.reviewedAt)
        val textChange = reader.changes(atom(original), atom(summaryOnly)) as HostedAtom.Check.Changes
        assertEquals(mapOf(original.shareId to listOf("description")), textChange.revised)
        assertEquals("Text differs at the same timestamp", textChange.details.getValue(original.shareId).chronology())
        assertEquals(HostedAtom.Check.Different,
            reader.changes(bytes, xml.replace("term=\"public\"", "term=\"private\"").encodeToByteArray()))
        val moved = reader.changes(bytes, PublicShareManifest.collectionBytes(reviews.reversed(),
            PublicShareExportFormat.ATOM)) as HostedAtom.Check.Changes
        assertTrue(moved.revised.isEmpty() && moved.missing.isEmpty() && moved.additional.isEmpty())
        assertEquals(reviews.size, moved.details.getValue(original.shareId).published?.position)
        assertNull(moved.details.getValue(original.shareId).chronology())
        assertEquals(HostedAtom.Check.Different, reader.changes(bytes, "<!DOCTYPE feed>".encodeToByteArray()))
        val parsed = FeedParser.parse(bytes) as FeedParse.Parsed
        assertEquals("Chunks public shares", parsed.feedTitle)
        assertFalse(parsed.truncated)
        assertEquals(3, parsed.entries.size)
        parsed.entries.zip(reviews).forEach { (received, reviewed) ->
            assertEquals(reviewed.title, received.title)
            assertEquals(reviewed.magnet, received.magnet)
            assertEquals(reviewed.reviewedAt.toEpochMilli(), received.publishedAtMillis)
            assertTrue(received.addable)
            assertFalse(received.conflictingIdentity)
            assertNull(received.torrentLink)
            assertNull(received.seeders)
            assertFalse(requireNotNull(received.magnet).contains("fixture-secret"))
        }
        assertFalse(bytes.toString(Charsets.UTF_8).contains("tracker.example"))
    }

    @Test fun savedPublicCheckIsLocalExactAndCannotForgetANewerObservation() {
        val dir = java.nio.file.Files.createTempDirectory("atom-confirmation").toFile()
        val url = "https://example.org/share.atom"
        val digest = "a".repeat(64)
        val t = Instant.parse("2026-01-01T00:00:00Z")
        try {
            with(AtomMatchHistory) {
                assertTrue(remember(dir, url, digest, t))
                assertEquals(t, read(dir, url, digest))
                assertNull(read(dir, url + "x", digest))
                assertNull(read(dir, url, "b".repeat(64)))
                assertTrue(remember(dir, url, digest, t.plusSeconds(2)))
                assertFalse(remember(dir, url, digest, t))
                assertFalse(forget(dir, url, digest, t))
                assertTrue(forget(dir, url, digest, t.plusSeconds(2)))
                assertNull(read(dir, url, digest))
            }
        } finally { dir.deleteRecursively() }
    }
}
