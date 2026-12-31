package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource
import io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat
import io.github.gamesbyian.chunks.media.inspection.MatroskaAttachmentReader
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class MatroskaAttachmentReaderTest {
    private fun id(v: Long): ByteArray {
        val n = when { v > 0xFFFFFF -> 4; v > 0xFFFF -> 3; v > 0xFF -> 2; else -> 1 }
        return ByteArray(n) { ((v shr (8 * (n - 1 - it))) and 0xFF).toByte() }
    }
    /** 8-byte size field, so positions are easy to compute. */
    private fun el(i: Long, vararg body: ByteArray): ByteArray {
        val data = ByteArrayOutputStream().also { o -> body.forEach { o.write(it) } }.toByteArray()
        val size = ByteArray(8) { ((data.size.toLong() shr (8 * (7 - it))) and 0xFF).toByte() }.also { it[0] = 0x01 }
        return id(i) + size + data
    }
    private fun uint(i: Long, v: Long) = el(i, ByteArray(4) { ((v shr (8 * (3 - it))) and 0xFF).toByte() })
    private fun str(i: Long, s: String) = el(i, s.toByteArray())
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(500) { 7 }

    private fun file(name: String, mime: String, data: ByteArray) =
        el(0x61A7, str(0x466E, name), str(0x4660, mime), el(0x465C, data))

    private fun mkv(title: String?, files: List<ByteArray>, attachmentsAfterCluster: Boolean,
                    extraSeek: ByteArray = byteArrayOf()): ByteArray {
        val header = el(0x1A45DFA3, str(0x4282, "matroska"))
        val info = el(0x1549A966, *listOfNotNull(title?.let { str(0x7BA9, it) }).toTypedArray())
        val cluster = el(0x1F43B675, ByteArray(2000) { 1 })
        val attachments = el(0x1941A469, *files.toTypedArray())
        // Fixed-width offsets let the fixture compute the attachment position up front.
        fun seekHead(pos: Long) = el(0x114D9B74, el(0x4DBB, el(0x53AB, id(0x1941A469)), uint(0x53AC, pos)), extraSeek)
        val placeholder = seekHead(0)
        val before = placeholder.size + info.size
        val body = if (attachmentsAfterCluster) seekHead((before + cluster.size).toLong()) + info + cluster + attachments
            else seekHead(before.toLong()) + info + attachments + cluster
        return header + el(0x18538067, body)
    }

    @Test fun coverStoredAfterClustersIsFoundThroughSeekHead() {
        val bytes = mkv("Big Buck Bunny", listOf(file("font.ttf", "application/x-truetype-font", ByteArray(50)),
            file("small_cover.jpg", "image/jpeg", jpeg.copyOf().also { it[10] = 9 }), file("cover.jpg", "image/jpeg", jpeg)), true)
        val t = MatroskaAttachmentReader.read(ByteArrayMediaByteSource(bytes))!!
        assertEquals(EmbeddedTagFormat.MATROSKA, t.format)
        assertEquals("Big Buck Bunny", t.title)
        assertArrayEquals(jpeg, t.picture); assertEquals("image/jpeg", t.pictureMime)
        // A segment title is never treated as a catalog identity.
        val r = MediaRecognizer.recognize("Some.Movie.2008.1080p.mkv")
        assertEquals(r, MediaRecognizer.withEmbeddedTags(r, t))
    }

    /** Generated with ffmpeg (`-attach cover.jpg`, mimetype image/jpeg, `-metadata title=`) from a synthetic test pattern. */
    @Test fun realFfmpegMatroskaWithAttachedCover() {
        val bytes = javaClass.classLoader!!.getResource("media-fixtures/embedded/attached-cover.mkv")!!.readBytes()
        val t = MatroskaAttachmentReader.read(ByteArrayMediaByteSource(bytes))!!
        assertEquals("Proof Title", t.title)
        assertEquals("image/jpeg", t.pictureMime)
        val image = android.graphics.BitmapFactory.decodeByteArray(t.picture, 0, t.picture!!.size)
        assertEquals(64 to 96, image.width to image.height)
    }

    @Test fun inlineAttachmentsAndLandscapeFallback() {
        val bytes = mkv(null, listOf(file("cover_land.jpg", "image/jpeg", jpeg)), false)
        assertArrayEquals(jpeg, MatroskaAttachmentReader.read(ByteArrayMediaByteSource(bytes))!!.picture)
    }

    @Test fun firstPreferredCoverStopsReadingLaterAttachmentMetadata() {
        val landscape = jpeg.copyOf().also { it[10] = 10 }
        val preferred = jpeg.copyOf().also { it[10] = 11 }
        val late = file("cover.jpeg", "image/jpeg", jpeg)
        val bytes = mkv("Title", listOf(file("cover_land.jpg", "image/jpeg", landscape),
            file("cover.jpg", "image/jpeg", preferred), late), true)
        val lateStart = bytes.size - late.size
        val readable = ByteArrayMediaByteSource(bytes)
        val source = object : MediaByteSource {
            override val size = readable.size
            override fun read(offset: Long, length: Int): ByteArray {
                check(offset < lateStart) { "The chosen cover should end attachment discovery" }
                return readable.read(offset, length)
            }
        }
        assertArrayEquals(preferred, MatroskaAttachmentReader.read(source)?.picture)
    }

    @Test fun theFirstAttachmentSeekStopsReadingTheRemainderOfSeekHead() {
        val laterSeek = el(0x4DBB, el(0x53AB, id(0x1549A966)), uint(0x53AC, 1234))
        val bytes = mkv("Title", listOf(file("cover.jpg", "image/jpeg", jpeg)), true, extraSeek = laterSeek)
        val laterOffset = (0..bytes.size - laterSeek.size).first { offset ->
            laterSeek.indices.all { i -> bytes[offset + i] == laterSeek[i] }
        }.toLong()
        val readable = ByteArrayMediaByteSource(bytes)
        val source = object : MediaByteSource {
            override val size = readable.size
            override fun read(offset: Long, length: Int): ByteArray {
                check(offset !in laterOffset until laterOffset + laterSeek.size) {
                    "The attachment position is already known"
                }
                return readable.read(offset, length)
            }
        }
        assertArrayEquals(jpeg, MatroskaAttachmentReader.read(source)?.picture)
    }

    @Test fun fontsOtherImagesBadBytesAndTruncationYieldNoCover() {
        val fonts = mkv(null, listOf(file("font.ttf", "font/ttf", ByteArray(50)), file("screenshot.jpg", "image/jpeg", jpeg)), true)
        assertNull(MatroskaAttachmentReader.read(ByteArrayMediaByteSource(fonts)))
        // A "cover" that is not actually an image is refused.
        val fake = mkv("T", listOf(file("cover.jpg", "image/jpeg", ByteArray(100) { 0x41 })), true)
        val t = MatroskaAttachmentReader.read(ByteArrayMediaByteSource(fake))!!
        assertNull(t.picture); assertNull(t.pictureMime)
        val pngPrefix = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + ByteArray(100)
        val invalidPng = mkv("Readable title", listOf(file("cover.png", "image/png", pngPrefix)), true)
        val titleOnly = requireNotNull(MatroskaAttachmentReader.read(ByteArrayMediaByteSource(invalidPng)))
        assertEquals("Readable title", titleOnly.title)
        assertNull(titleOnly.picture)
        val good = mkv(null, listOf(file("cover.jpg", "image/jpeg", jpeg)), true)
        for (cut in listOf(10, 60, good.size - 100)) assertNull(MatroskaAttachmentReader.read(ByteArrayMediaByteSource(good.copyOf(cut))))
        assertNull(MatroskaAttachmentReader.read(ByteArrayMediaByteSource("not a video".toByteArray())))
    }
}
