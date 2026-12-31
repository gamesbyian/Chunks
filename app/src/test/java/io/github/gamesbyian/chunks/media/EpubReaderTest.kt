package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource
import io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat
import io.github.gamesbyian.chunks.media.inspection.EpubReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubReaderTest {
    private fun epub(opfPath: String, opf: String, vararg extra: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            fun put(n: String, b: ByteArray) { zip.putNextEntry(ZipEntry(n)); zip.write(b); zip.closeEntry() }
            put("mimetype", "application/epub+zip".toByteArray())
            put("META-INF/container.xml", """<container><rootfiles><rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray())
            put(opfPath, opf.toByteArray())
            extra.forEach { (n, b) -> put(n, b) }
        }
    }.toByteArray()

    @Test fun coverSearchPrefersExactNameAndKeepsTheCaseInsensitiveFallback() {
        fun cover(path: String, vararg sources: Pair<String, ByteArray>): ByteArray? {
            val packageXml = """<package><metadata><dc:title>Book</dc:title></metadata>
                <manifest><item href="$path" properties="cover-image"/></manifest></package>"""
            return EpubReader.read(ByteArrayMediaByteSource(epub("content.opf", packageXml, *sources)))?.picture
        }
        val earlier = byteArrayOf(1, 2, 3)
        val exact = byteArrayOf(4, 5, 6)
        assertArrayEquals(exact, cover("cover.jpg", "COVER.JPG" to earlier, "cover.jpg" to exact))
        assertArrayEquals(earlier, cover("cover.jpg", "COVER.JPG" to earlier))
        assertArrayEquals(exact, cover("café.jpg", "CAFÉ.JPG" to earlier, "café.jpg" to exact))
    }

    @Test fun epub3CoverImageAndDublinCoreMetadata() {
        val cover = ByteArray(400) { 3 }
        val opf = """<package><metadata><dc:title>Carrie</dc:title><dc:creator opf:role="aut">Stephen King</dc:creator>
            <dc:date>1974-04-05</dc:date><dc:identifier id="uid">urn:uuid:1234</dc:identifier>
            <dc:identifier>urn:isbn:0385086954</dc:identifier></metadata><manifest><item id="c" href="images/cover%20art.jpg" media-type="image/jpeg" properties="cover-image"/>
            </manifest></package>"""
        val t = EpubReader.read(ByteArrayMediaByteSource(epub("OEBPS/content.opf", opf, "OEBPS/images/cover art.jpg" to cover)))!!
        assertEquals(EmbeddedTagFormat.EPUB, t.format)
        assertEquals("Carrie", t.album); assertEquals("Stephen King", t.artist); assertEquals(1974, t.year)
        assertArrayEquals(cover, t.picture); assertEquals("image/jpeg", t.pictureMime)
        val r = MediaRecognizer.withEmbeddedTags(MediaRecognizer.recognize("carrie_retail.epub"), t)
        assertEquals(MediaKind.BOOK, r.kind); assertEquals("Carrie", r.title); assertEquals("Stephen King", r.artist)
        assertEquals(MediaConfidence.HIGH, r.confidence)
        assertEquals("9780385086950", t.isbn); assertEquals("9780385086950", r.isbn)
    }

    @Test fun explicitEpub3CoverPrecedesLegacyMetadataAndAnIncompleteMarkerStaysUnresolved() {
        val legacy = """<meta name="cover" content="v2"/><item id="v2" href="old.png"/>"""
        val explicit = """<item id="v3" properties="cover-image scripted" href="new&amp;safe.png"/>"""
        val incomplete = """<item id="v3" properties="cover-image"/>"""
        assertEquals("new&safe.png", EpubReader.coverHref(legacy + explicit))
        assertEquals("old.png", EpubReader.coverHref(legacy))
        assertNull(EpubReader.coverHref(legacy + incomplete + explicit))
    }

    @Test fun epub2MetaCoverAndEscapesAreRefused() {
        val png = ByteArray(10) { 9 }
        val opf2 = """<package><metadata><dc:title>Dracula</dc:title><meta name="cover" content="img"/></metadata>
            <manifest><item id="img" href="cover.png" media-type="image/png"/></manifest></package>"""
        val t = EpubReader.read(ByteArrayMediaByteSource(epub("content.opf", opf2, "cover.png" to png)))!!
        assertArrayEquals(png, t.picture); assertNull(t.artist)
        assertNull(EpubReader.resolve("OEBPS", "../../etc/passwd"))
        assertEquals("OEBPS/a/b.jpg", EpubReader.resolve("OEBPS", "./x/../a/b.jpg"))
        assertNull(EpubReader.read(ByteArrayMediaByteSource(ByteArray(64))))
    }
}
