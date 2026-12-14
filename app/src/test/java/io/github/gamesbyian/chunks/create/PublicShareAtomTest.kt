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
    private val v1 = PublicShareAtom.Entry("urn:chunks:share:1:$h1:", "Public <one> & \"quoted\" 😀",
        "literal & <tag>\nline", "magnet:?xt=urn:btih:$h1", now)
    private val v2 = PublicShareAtom.Entry("urn:chunks:share:1::$h2", "Pure v2", "",
        "magnet:?xt=urn:btmh:1220$h2", now.plusSeconds(1))
    private val hybrid = PublicShareAtom.Entry("urn:chunks:share:1:$h1:$h2", "Hybrid", "",
        "magnet:?xt=urn:btih:$h1&xt=urn:btmh:1220$h2", now.plusSeconds(2))

    private fun parse(entries: List<PublicShareAtom.Entry>) = DocumentBuilderFactory.newInstance().apply {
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
            assertEquals(entry.id, value("id"))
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
        fun feedId(entries: List<PublicShareAtom.Entry>) =
            parse(entries).getElementsByTagNameNS(ns, "id").item(0).textContent
        assertEquals(feedId(listOf(v1, v2, hybrid)),
            feedId(listOf(hybrid, v1.copy(title = "Revised"), v2)))
        assertNotEquals(feedId(listOf(v1, v2, hybrid)), feedId(listOf(v1, v2)))
    }

    @Test fun rejectsInvalidIdentityExtraMagnetParametersAndInvalidXmlText() {
        val invalid = listOf(emptyList(), listOf(v1, v1),
            List(33) { v1.copy(id = v1.id + it) },
            listOf(v1.copy(magnet = v1.magnet + "&tr=https://tracker.example/secret")),
            listOf(v1.copy(id = "urn:chunks:share:1:" + "a".repeat(39) + ":")),
            listOf(v1.copy(description = "bad\uFFFF")), listOf(v1.copy(title = "bad\uD800")),
            listOf(v1.copy(description = "bad\u0000")))
        invalid.forEach { entries ->
            assertThrows(IllegalArgumentException::class.java) { PublicShareAtom.encode(entries) }
        }
    }
}
