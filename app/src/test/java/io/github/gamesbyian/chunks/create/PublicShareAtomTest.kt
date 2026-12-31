package io.github.gamesbyian.chunks.create

import java.time.Instant
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.w3c.dom.Element

/** Independent JDK XML reader, not an assertion over the encoder's own representation. */
class PublicShareAtomTest {
    private val now = Instant.parse("2026-12-13T12:00:00Z")
    private val h1 = "a".repeat(40)
    private val h2 = "b".repeat(64)
    private val ns = "http://www.w3.org/2005/Atom"
    private val v1 = reviewedAtomEntry(h1, null, "Public <one> & \"quoted\" 😀", "literal & <tag>\nline", now)
    private val v2 = reviewedAtomEntry(null, h2, "Pure v2", "", now.plusSeconds(1))
    private val hybrid = reviewedAtomEntry(h1, h2, "Hybrid", "", now.plusSeconds(2))

    private fun parse(entries: List<PublicShareManifest>) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(PublicShareAtom.encode(entries).inputStream())

    @Test fun independentReaderRecoversExactTopicsAndEscapedText() {
        val document = parse(listOf(v1, v2, hybrid))
        assertEquals(ns, document.documentElement.namespaceURI)
        val rows = document.getElementsByTagNameNS(ns, "entry")
        assertEquals(3, rows.length)
        listOf(v1, v2, hybrid).forEachIndexed { index, entry ->
            val row = rows.item(index) as Element
            fun value(name: String) = row.getElementsByTagNameNS(ns, name).item(0).textContent
            assertEquals(entry.shareId, value("id"))
            assertEquals(entry.title, value("title"))
            assertEquals(entry.description, value("summary"))
            assertEquals(entry.reviewedAt.toString(), value("updated"))
            assertEquals(entry.magnet, (row.getElementsByTagNameNS(ns, "link").item(0) as Element)
                .getAttribute("href"))
            assertEquals("availability-unverified",
                (row.getElementsByTagNameNS(ns, "category").item(2) as Element).getAttribute("term"))
        }
        assertFalse(PublicShareAtom.encode(listOf(hybrid)).toString(Charsets.UTF_8).contains("tr="))
    }

    @Test fun feedIdentityTracksMembershipNotOrderingOrDescriptiveRevisions() {
        fun feedId(entries: List<PublicShareManifest>) =
            parse(entries).getElementsByTagNameNS(ns, "id").item(0).textContent
        assertEquals(feedId(listOf(v1, v2, hybrid)),
            feedId(listOf(hybrid, v1.revise("Revised", v1.description, now), v2)))
        assertNotEquals(feedId(listOf(v1, v2, hybrid)), feedId(listOf(v1, v2)))
    }

    @Test fun rejectsDuplicateOrOversizedCollectionsAndInvalidReviewedText() {
        val large = List(33) {
            reviewedAtomEntry(it.toString(16).padStart(40, '0'), null, "Title", "", now)
        }
        listOf(emptyList(), listOf(v1, v1), large).forEach { entries ->
            assertThrows(IllegalArgumentException::class.java) { PublicShareAtom.encode(entries) }
        }
        listOf("bad\uFFFF", "bad\uD800", "bad\u0000").forEach { text ->
            assertThrows(IllegalArgumentException::class.java) { v1.revise(v1.title, text, now) }
        }
    }
}

internal fun reviewedAtomEntry(v1: String?, v2: String?, title: String, description: String, time: Instant): PublicShareManifest {
    val topics = listOfNotNull(v1?.let { "xt=urn:btih:$it" }, v2?.let { "xt=urn:btmh:1220$it" })
    val magnet = topics.joinToString("&", prefix = "magnet:?")
    val creation = if (v1 == null)
        TorrentMetainfoBuilder.V2Only(byteArrayOf(), 16_384, 1, 1, magnet, requireNotNull(v2))
    else TorrentMetainfoBuilder.Result(byteArrayOf(), v1, 16_384, 1, 1, magnet, infoHashV2 = v2)
    return PublicShareManifest.review(creation, false, title, description, time)
}
