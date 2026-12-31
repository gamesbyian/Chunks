package io.github.gamesbyian.chunks.create

import java.io.ByteArrayInputStream
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicShareManifestTest {
    private val instant = Instant.parse("2026-01-01T12:00:00Z")
    private val bytes = ByteArray(32_769) { (it % 239).toByte() }
    private fun request(privateTorrent: Boolean = false, hybrid: Boolean = false) =
        TorrentMetainfoBuilder.Request("Local source name.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("Local source name.bin"), bytes.size.toLong()) {
                ByteArrayInputStream(bytes)
            }
        ), trackerTiers = listOf(listOf("https://tracker.example/announce?passkey=fixture-secret")),
            private = privateTorrent, hybrid = hybrid)

    private fun entry(review: PublicShareManifest): JSONObject {
        val root = JSONObject(review.bytes().toString(Charsets.UTF_8))
        assertEquals("chunks-public-share-manifest", root.getString("format"))
        assertEquals(1, root.getInt("version"))
        assertEquals(1, root.getJSONArray("entries").length())
        return root.getJSONArray("entries").getJSONObject(0)
    }

    @Test fun exportsOnlyReviewedTextAndExactPublicTopicsForAllThreeFormats() {
        val variants = listOf(
            TorrentMetainfoBuilder.build(request()),
            TorrentMetainfoBuilder.build(request(hybrid = true)),
            TorrentMetainfoBuilder.buildForShare(request(), true)
        )
        variants.forEach { result ->
            assertTrue(requireNotNull(result.magnet).contains("fixture-secret"))
            val review = PublicShareManifest.review(result, false, "Café \"series\" 😀", "Line 1\nLine 2", instant)
            val item = entry(review)
            val topics = mutableListOf<String>()
            (result as? TorrentMetainfoBuilder.Result)?.let { topics += "xt=urn:btih:" + it.infoHashV1 }
            result.infoHashV2?.let { topics += "xt=urn:btmh:1220" + it }
            assertEquals("magnet:?" + topics.joinToString("&"), item.getString("magnet"))
            assertEquals("Café \"series\" 😀", item.getString("title"))
            assertEquals("Line 1\nLine 2", item.getString("description"))
            assertEquals(instant.toString(), item.getString("reviewedAt"))
            assertEquals("public", item.getString("visibility"))
            assertEquals("chunks-create", item.getString("provenance"))
            assertEquals("export-only", item.getString("publication"))
            assertEquals("unverified", item.getString("availability"))
            val json = review.bytes().toString(Charsets.UTF_8)
            val preview = requireNotNull(PublicShareManifest.previews(json)).single()
            assertEquals(review.title, preview.title)
            assertEquals(review.description, preview.description)
            assertEquals(review.magnet, preview.magnet)
            assertFalse(json.contains("fixture-secret"))
            assertFalse(json.contains("tracker.example"))
            assertFalse(json.contains("Local source name"))
            assertFalse(item.getString("magnet").contains("dn="))
            assertFalse(item.getString("magnet").contains("xl="))
        }
    }

    @Test fun identityIsStableAcrossRevisionsButDifferentForDistinctFullTopicSets() {
        val v1 = TorrentMetainfoBuilder.build(request())
        val hybrid = TorrentMetainfoBuilder.build(request(hybrid = true))
        val v2 = TorrentMetainfoBuilder.buildForShare(request(), true)
        val first = PublicShareManifest.review(v1, false, "First", "", instant)
        val later = PublicShareManifest.review(v1, false, "Revised", "new description", instant.plusSeconds(5))
        assertEquals(first.shareId, later.shareId)
        assertEquals(first.magnet, later.magnet)
        assertEquals("Revised", entry(later).getString("title"))
        assertEquals(instant.plusSeconds(5).toString(), entry(later).getString("reviewedAt"))
        assertEquals(3, setOf(first.shareId,
            PublicShareManifest.review(hybrid, false, "Hybrid", "", instant).shareId,
            PublicShareManifest.review(v2, false, "V2", "", instant).shareId).size)
    }

    @Test fun refusesPrivateMissingAndMismatchedTopics() {
        val privateResult = TorrentMetainfoBuilder.build(request(privateTorrent = true))
        val publicResult = TorrentMetainfoBuilder.build(request())
        assertFalse(PublicShareManifest.available(privateResult, true))
        assertFalse(PublicShareManifest.available(privateResult, false))
        assertFalse(PublicShareManifest.available(publicResult, true))
        assertThrows(IllegalArgumentException::class.java) {
            PublicShareManifest.review(privateResult, false, "Private", "", instant)
        }
        val wrong = TorrentMetainfoBuilder.Result(
            publicResult.torrent, publicResult.infoHashV1, publicResult.pieceLength, publicResult.pieceCount,
            publicResult.totalBytes, "magnet:?xt=urn:btih:" + "a".repeat(40)
        )
        assertFalse(PublicShareManifest.available(wrong, false))
        val hybrid = TorrentMetainfoBuilder.build(request(hybrid = true))
        val missingTopic = TorrentMetainfoBuilder.Result(
            hybrid.torrent, hybrid.infoHashV1, hybrid.pieceLength, hybrid.pieceCount, hybrid.totalBytes,
            "magnet:?xt=urn:btih:" + hybrid.infoHashV1, hybrid.paddingBytes, hybrid.infoHashV2
        )
        assertFalse(PublicShareManifest.available(missingTopic, false))
    }

    @Test fun rejectsInvalidPublicTextWithoutReplacingTheReviewedValue() {
        val result = TorrentMetainfoBuilder.build(request())
        listOf("", "   ", "a".repeat(257), "bad\u0000name", "bad\nname", "name\n", "bad\uD800").forEach { name ->
            assertThrows(IllegalArgumentException::class.java) {
                PublicShareManifest.review(result, false, name, "", instant)
            }
        }
        listOf("a".repeat(1025), "bad\u0000description", "bad\uDC00").forEach { description ->
            assertThrows(IllegalArgumentException::class.java) {
                PublicShareManifest.review(result, false, "Name", description, instant)
            }
        }
        val reviewed = PublicShareManifest.review(result, false, "  Name  ", "  Detail  ", instant)
        assertEquals("Name", entry(reviewed).getString("title"))
        assertEquals("Detail", entry(reviewed).getString("description"))
    }

    @Test fun recipientRejectsEntireCollectionOnAmbiguousOrChangedTopics() {
        val first = PublicShareManifest.review(TorrentMetainfoBuilder.build(request()), false, "A", "", instant)
        val last = PublicShareManifest.review(TorrentMetainfoBuilder.build(request(hybrid = true)), false, "B", "", instant)
        val json = PublicShareManifest.collectionBytes(listOf(first, last)).decodeToString()
        assertEquals(listOf(first.magnet, last.magnet), PublicShareManifest.previews(json)?.map { it.magnet })
        assertTrue(PublicShareManifest.previews(byteArrayOf(0xc3.toByte(), 0x28)) == null)
        for (invalid in listOf(
            json.replace(last.magnet, first.magnet),
            json.replace(last.magnet, last.magnet + "&tr=private"),
            json.replaceFirst("{", "{\"version\":1,"),
            json.replace("export-only", "published"),
            json.replace("\"A\"", "\"A\u202e\""),
            json + "x", " ".repeat(PublicShareManifest.MAX_INPUT) + json
        )) assertTrue(PublicShareManifest.previews(invalid) == null)
    }
}
