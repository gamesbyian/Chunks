package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource
import io.github.gamesbyian.chunks.media.inspection.ComicArchiveReader
import io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ComicArchiveReaderTest {
    private fun cbz(vararg entries: Pair<String, ByteArray>, storedNames: Set<String> = emptySet()): ByteArray =
        ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                for ((name, bytes) in entries) {
                    val e = ZipEntry(name)
                    if (name in storedNames) {
                        e.method = ZipEntry.STORED; e.size = bytes.size.toLong(); e.compressedSize = bytes.size.toLong()
                        e.crc = CRC32().also { it.update(bytes) }.value
                    }
                    zip.putNextEntry(e); zip.write(bytes); zip.closeEntry()
                }
            }
        }.toByteArray()

    private val info = """<?xml version="1.0"?><ComicInfo><Title>Ghost of a Chance</Title><Series>The Incredible Hulk</Series>
        <Number>340</Number><Year>1988</Year><Writer>Peter David, Todd McFarlane</Writer><Publisher>Marvel &amp; Co</Publisher></ComicInfo>"""

    @Test fun readsComicInfoAndTheFirstPageInNaturalOrder() {
        val page1 = ByteArray(300) { 1 }; val page2 = ByteArray(200) { 2 }; val page10 = ByteArray(100) { 10 }
        val bytes = cbz("Hulk 340/page10.jpg" to page10, "Hulk 340/page2.jpg" to page2, "Hulk 340/page1.jpg" to page1,
            "__MACOSX/._page0.jpg" to ByteArray(5), "ComicInfo.xml" to info.toByteArray(), storedNames = setOf("Hulk 340/page1.jpg"))
        val tags = ComicArchiveReader.read(ByteArrayMediaByteSource(bytes))!!
        assertEquals(EmbeddedTagFormat.COMIC_INFO, tags.format)
        assertEquals("The Incredible Hulk", tags.album); assertEquals(340, tags.track); assertEquals(1988, tags.year)
        assertEquals("Peter David", tags.artist); assertEquals("Ghost of a Chance", tags.title)
        assertArrayEquals(page1, tags.picture); assertEquals("image/jpeg", tags.pictureMime)
        assertTrue(tags.hasIdentity)
    }

    @Test fun coverOrderKeepsWholeTextRunsAndTheFirstEqualNumericEntry() {
        val first = ByteArray(12) { 2 }
        val bytes = cbz("page-1.jpg" to ByteArray(10) { 9 }, "page02.jpg" to first,
            "page2.jpg" to ByteArray(11) { 8 }, "page10.jpg" to ByteArray(9) { 10 })
        val tags = requireNotNull(ComicArchiveReader.read(ByteArrayMediaByteSource(bytes)))
        assertArrayEquals(first, tags.picture)
    }

    @Test fun coverWithoutComicInfoOffersArtButNoIdentity() {
        val tags = ComicArchiveReader.read(ByteArrayMediaByteSource(cbz("001.png" to ByteArray(50) { 7 })))!!
        assertEquals("image/png", tags.pictureMime); assertNull(tags.album)
        assertTrue(!tags.hasIdentity)
    }

    @Test fun refusesNonZipAndTruncatedArchives() {
        assertNull(ComicArchiveReader.read(ByteArrayMediaByteSource(ByteArray(100))))
        val good = cbz("ComicInfo.xml" to info.toByteArray())
        assertNull(ComicArchiveReader.read(ByteArrayMediaByteSource(good.copyOf(good.size - 30))))
    }

    @Test fun aDamagedStoredCoverDoesNotHideIndependentComicInfo() {
        val cover = "unique cover fixture".toByteArray()
        val archive = cbz("page1.png" to cover, "ComicInfo.xml" to info.toByteArray(),
            storedNames = setOf("page1.png"))
        val offset = (0..archive.size - cover.size).single { start ->
            cover.indices.all { archive[start + it] == cover[it] }
        }
        archive[offset] = 0
        val tags = requireNotNull(ComicArchiveReader.read(ByteArrayMediaByteSource(archive)))
        assertEquals("Ghost of a Chance", tags.title)
        assertNull(tags.picture)
    }

    @Test fun comicInfoRefinesRecognitionOnlyForComics() {
        val tags = ComicArchiveReader.read(ByteArrayMediaByteSource(cbz("ComicInfo.xml" to info.toByteArray())))!!
        val r = MediaRecognizer.withEmbeddedTags(MediaRecognizer.recognize("hulk_340_scan.cbz"), tags)
        assertEquals(MediaKind.COMIC, r.kind); assertEquals("The Incredible Hulk", r.title); assertEquals(340, r.issue)
        assertEquals(MediaConfidence.HIGH, r.confidence)
        val movie = MediaRecognizer.recognize("Hulk.2003.1080p.BluRay.mkv")
        assertEquals(movie, MediaRecognizer.withEmbeddedTags(movie, tags))
    }
}
