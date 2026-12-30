package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.artwork.ArtworkBytesPolicy
import io.github.gamesbyian.chunks.media.artwork.ImageFormat
import io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource
import io.github.gamesbyian.chunks.media.inspection.EmbeddedMediaTags
import io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat
import io.github.gamesbyian.chunks.media.inspection.EmbeddedTagReader
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.inspection.IsoMediaBoxes
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Real ffmpeg-encoded fixtures (Lavf60.16.100), generated 2026-11-05 with tags and attached covers. */
class EmbeddedTagReaderTest {
    private fun bytes(name: String) = javaClass.classLoader!!.getResource("media-fixtures/embedded/$name")!!.readBytes()
    private fun tags(name: String) = EmbeddedTagReader.read(ByteArrayMediaByteSource(bytes(name)))!!
    private val cover by lazy { bytes("cover.jpg") }

    @Test fun isoBoxRangesUseOneLimitAndNeverVisitAnOversizedBody() {
        fun ByteBuffer.type(name: String) = put(name.encodeToByteArray())
        val bytes = ByteBuffer.allocate(44)
            .putInt(12).type("free").putInt(0)
            .putInt(1).type("moov").putLong(20).putInt(0)
            .putInt(0).type("mdat").putInt(1).array()
        fun source() = ByteArrayMediaByteSource(bytes)
        val boxes = IsoMediaBoxes(source(), 3)
        val visited = mutableListOf<Triple<String, Long, Long>>()
        boxes.children(0, bytes.size.toLong()) { type, start, end -> visited.add(Triple(type, start, end)) }
        assertEquals(listOf(Triple("free", 8L, 12L), Triple("moov", 28L, 32L), Triple("mdat", 40L, 44L)), visited)
        assertTrue(!boxes.incomplete)

        val limited = IsoMediaBoxes(source(), 2)
        limited.children(0, 32) { _, _, _ -> }
        limited.children(32, 44) { _, _, _ -> error("Exhausted box count") }
        assertTrue(limited.incomplete)

        ByteBuffer.wrap(bytes).putLong(20, Long.MIN_VALUE)
        val malformed = IsoMediaBoxes(source(), 3)
        visited.clear()
        malformed.children(0, bytes.size.toLong()) { type, start, end -> visited.add(Triple(type, start, end)) }
        assertEquals(listOf(Triple("free", 8L, 12L)), visited)
        assertTrue(malformed.incomplete)
    }

    @Test fun id3v23WithFrontCover() {
        val t = tags("tagged-id3v23.mp3")
        assertEquals(EmbeddedTagFormat.ID3V2, t.format)
        assertEquals("Airbag", t.title); assertEquals("Radiohead", t.artist); assertEquals("OK Computer", t.album)
        assertEquals(1997, t.year); assertEquals(1, t.track); assertEquals("image/jpeg", t.pictureMime)
        assertArrayEquals(cover, t.picture)
        assertEquals(ImageFormat.JPEG, ArtworkBytesPolicy.sniff(t.picture!!))
    }

    @Test fun id3v24Utf8Unicode() {
        val t = tags("tagged-id3v24-utf8.mp3")
        assertEquals("Ünïcödé Sóng", t.title); assertEquals("Sigur Rós", t.artist); assertEquals("( )", t.album); assertEquals(2002, t.year)
        assertNull(t.picture)
    }

    @Test fun id3FramesStayWithinTheirBoundsAndPreferTheFirstFrontCover() {
        fun frame(id: String, body: ByteArray): ByteArray = java.nio.ByteBuffer.allocate(10 + body.size)
            .put(id.encodeToByteArray()).putInt(body.size).putShort(0).put(body).array()
        fun picture(type: Int, content: ByteArray) = frame("APIC", byteArrayOf(0) + "image/jpeg".encodeToByteArray() +
            byteArrayOf(0, type.toByte(), 0) + content)
        val front = byteArrayOf(7, 11, 13)
        val frames = frame("TXXX", ByteArray(1024 * 1024)) + frame("APIC", byteArrayOf(0, 1, 2, 3, 4)) +
            picture(0, byteArrayOf(1)) + picture(3, front) + picture(3, byteArrayOf(2)) +
            frame("TIT2", byteArrayOf(3) + "Selected title".encodeToByteArray())
        val size = ByteArray(4) { (frames.size shr (7 * (3 - it)) and 127).toByte() }
        val file = byteArrayOf(73, 68, 51, 3, 0, 0) + size + frames
        val tags = requireNotNull(EmbeddedTagReader.read(ByteArrayMediaByteSource(file)))
        assertEquals("Selected title", tags.title)
        assertArrayEquals(front, tags.picture)
    }

    @Test fun aChangedBookIdentifierIsDifferentEmbeddedEvidence() {
        val first = EmbeddedMediaTags(EmbeddedTagFormat.EPUB, album = "Title", isbn = "9780441569595")
        assertNotEquals(first, first.copy(isbn = null))
    }

    @Test fun flacVorbisCommentsAndPictureBlock() {
        val t = tags("tagged.flac")
        assertEquals(EmbeddedTagFormat.FLAC, t.format)
        assertEquals("Paranoid Android", t.title); assertEquals("Radiohead", t.albumArtist); assertEquals("OK Computer", t.album)
        assertEquals(1997, t.year); assertArrayEquals(cover, t.picture)
    }

    @Test fun mp4AudiobookWithMoovAtEnd() {
        val b = bytes("tagged.m4b")
        assertTrue("moov is after mdat in this fixture", String(b, Charsets.ISO_8859_1).indexOf("moov") > String(b, Charsets.ISO_8859_1).indexOf("mdat"))
        val t = EmbeddedTagReader.read(ByteArrayMediaByteSource(b))!!
        assertEquals(EmbeddedTagFormat.MP4, t.format)
        assertEquals("Carrie", t.title); assertEquals("Stephen King", t.artist); assertEquals("Carrie (Unabridged)", t.album)
        assertEquals(1974, t.year); assertArrayEquals(cover, t.picture)
    }

    @Test fun untaggedAndForeignFilesYieldNothing() {
        val t = EmbeddedTagReader.read(ByteArrayMediaByteSource(bytes("untagged.mp3")))
        assertTrue(t == null || (!t.hasIdentity && t.picture == null))
        assertNull(EmbeddedTagReader.read(ByteArrayMediaByteSource(cover)))
        assertNull(EmbeddedTagReader.read(ByteArrayMediaByteSource(ByteArray(0))))
    }

    @Test fun truncatedAndCorruptedInputNeverThrowsOrOverreads() {
        val rnd = Random(403)
        for (name in listOf("tagged-id3v23.mp3", "tagged.flac", "tagged.m4b", "tagged-id3v24-utf8.mp3")) {
            val good = bytes(name)
            for (cut in listOf(4, 10, 11, 50, good.size / 3, good.size / 2, good.size - 1)) {
                EmbeddedTagReader.read(ByteArrayMediaByteSource(good.copyOf(cut))) // must not throw
            }
            repeat(300) {
                val bad = good.copyOf()
                repeat(rnd.nextInt(1, 12)) { bad[rnd.nextInt(bad.size)] = rnd.nextInt(256).toByte() }
                var read = 0L
                val counting = object : MediaByteSource {
                    override val size = bad.size.toLong()
                    override fun read(offset: Long, length: Int): ByteArray { read += length.coerceAtLeast(0); return ByteArrayMediaByteSource(bad).read(offset, length) }
                }
                EmbeddedTagReader.read(counting)
                assertTrue("bounded reads for $name: $read", read <= EmbeddedTagReader.READ_BUDGET)
            }
        }
        // A forged huge length must not allocate it.
        val huge = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0x7F, 0x7F, 0x7F, 0x7F)
        assertNull(EmbeddedTagReader.read(ByteArrayMediaByteSource(huge)))
    }

    @Test fun unconsumedMp4AtomsCannotForceBodyReadsOrHideLaterSupportedFields() {
        fun box(type: String, body: ByteArray): ByteArray =
            java.nio.ByteBuffer.allocate(8 + body.size).putInt(8 + body.size)
                .put(type.toByteArray(Charsets.ISO_8859_1)).put(body).array()
        fun data(body: ByteArray) = box("data", ByteArray(8) + body)
        val unknown = (0..5).map { index ->
            box("x00" + index, data(ByteArray(2 * 1024 * 1024)))
        }.fold(ByteArray(0)) { acc, item -> acc + item }
        val title = box("©nam", data("Bounded title".toByteArray()))
        val file = box("ftyp", ByteArray(8)) + box("moov", box("udta",
            box("meta", ByteArray(4) + box("ilst", unknown + title))))
        var requested = 0L
        val source = object : MediaByteSource {
            override val size = file.size.toLong()
            override fun read(offset: Long, length: Int): ByteArray {
                requested += length
                return ByteArrayMediaByteSource(file).read(offset, length)
            }
        }
        val tags = requireNotNull(EmbeddedTagReader.read(source))
        assertEquals("Bounded title", tags.title)
        assertTrue("Unknown metadata body must not be read: " + requested, requested < 1024)
    }

    @Test fun budgetRejectsOversizedAndInvalidReadsBeforeDelegating() {
        var calls = 0
        val source = object : MediaByteSource {
            override val size = Long.MAX_VALUE
            override fun read(offset: Long, length: Int): ByteArray {
                calls++
                return ByteArray(length)
            }
        }
        val bounded = io.github.gamesbyian.chunks.media.inspection.BudgetedMediaByteSource(source, 16)
        assertEquals(12, bounded.read(0, 12).size)
        assertTrue(runCatching { bounded.read(16, 5) }.isFailure)
        assertTrue(runCatching { bounded.read(-1, 1) }.isFailure)
        assertTrue(runCatching { bounded.read(0, -1) }.isFailure)
        assertEquals(1, calls)
        assertEquals(4, bounded.read(Long.MAX_VALUE - 4, 100).size)
        assertTrue(runCatching { bounded.read(0, 1) }.isFailure)
        assertEquals(2, calls)
        val oversized = object : MediaByteSource {
            override val size = 100L
            override fun read(offset: Long, length: Int) = ByteArray(length + 1)
        }
        assertTrue(runCatching {
            io.github.gamesbyian.chunks.media.inspection.BudgetedMediaByteSource(oversized, 16).read(0, 8)
        }.isFailure)
    }

    @Test fun embeddedTagsRefineRecognitionWithoutTouchingRawName() {
        val raw = "01 - track.flac"
        val r = MediaRecognizer.recognize("Some Rip", listOf(MediaFileHint("Some Rip/$raw", 30_000_000)))
        val refined = MediaRecognizer.withEmbeddedTags(r, tags("tagged.flac"))
        assertEquals(MediaKind.MUSIC_ALBUM, refined.kind); assertEquals("OK Computer", refined.title); assertEquals("Radiohead", refined.artist)
        assertEquals(MediaConfidence.HIGH, refined.confidence); assertEquals("Some Rip", refined.raw)
        assertTrue(refined.evidence.last().contains("FLAC"))
        val book = MediaRecognizer.withEmbeddedTags(MediaRecognizer.recognize("Carrie", listOf(MediaFileHint("Carrie.m4b", 9))), tags("tagged.m4b"))
        assertEquals(MediaKind.AUDIOBOOK, book.kind); assertEquals("Carrie", book.title); assertEquals("Stephen King", book.artist)
        // Audio tags never reclassify a video transfer.
        val movie = MediaRecognizer.recognize("Heat.1995.1080p.mkv")
        assertEquals(movie, MediaRecognizer.withEmbeddedTags(movie, tags("tagged.flac")))
        val adult = MediaRecognizer.recognize("Something.XXX.mp4")
        assertEquals(adult, MediaRecognizer.withEmbeddedTags(adult, EmbeddedMediaTags(EmbeddedTagFormat.MP4, album = "A", artist = "B")))
    }
}
