package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.discovery.FeedParse
import io.github.gamesbyian.chunks.discovery.FeedParser
import java.io.ByteArrayInputStream
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Existing Discovery parser acts as an independent recipient; no intake or network actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PublicShareAtomDiscoveryTest {
    @Test fun createdPublicDefinitionsRoundTripThroughTheExistingDiscoveryReader() {
        val data = ByteArray(32769) { (it % 239).toByte() }
        val request = TorrentMetainfoBuilder.Request("source.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("source.bin"), data.size.toLong()) { ByteArrayInputStream(data) }
        ), trackerTiers = listOf(listOf("https://tracker.example/announce?passkey=fixture-secret")))
        val variants = listOf(TorrentMetainfoBuilder.build(request),
            TorrentMetainfoBuilder.buildForShare(request, true),
            TorrentMetainfoBuilder.build(request.copy(hybrid = true)))
        val reviews = variants.mapIndexed { index, result ->
            PublicShareManifest.review(result, false, "Public & shared $index", "Reviewed description",
                Instant.parse("2026-12-13T12:00:00Z").plusSeconds(index.toLong()))
        }
        val bytes = PublicShareManifest.collectionBytes(reviews, PublicShareExportFormat.ATOM)
        fun atom(vararg entries: PublicShareManifest) =
            PublicShareManifest.collectionBytes(entries.toList(), PublicShareExportFormat.ATOM)
        val original = reviews.first()
        val revised = original.revise("Updated", "Summary", original.reviewedAt.plusSeconds(30))
        val reader = HostedAtom()
        assertEquals(HostedAtom.Check.Changes(1, 1, 1),
            reader.changes(atom(original, reviews[1]), atom(revised, reviews[2])))
        assertEquals(HostedAtom.Check.Changes(0, 0, 0),
            reader.changes(bytes, PublicShareManifest.collectionBytes(reviews.reversed(), PublicShareExportFormat.ATOM)))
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
}
