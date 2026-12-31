package io.github.gamesbyian.chunks

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The single-member export reads a member as checked bytes without holding it in memory. */
class LocalSingleZipStreamedMemberTest {
    @get:Rule val temp = TemporaryFolder()

    private fun stored(name: String, bytes: ByteArray): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
                crc = CRC32().also { it.update(bytes) }.value
            })
            zip.write(bytes)
            zip.closeEntry()
        }
    }

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun aMemberLargerThanTheBufferedLimitStreamsItsExactBytesAndDigest() {
        val bytes = Random(52).nextBytes(9 * 1024 * 1024 + 123)
        assertTrue(bytes.size > LocalSingleZipMediaStoreExport.MAX_MEMBER_BYTES)
        val file = stored("episode.mkv", bytes)
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("episode.mkv")
            val limit = LocalSingleZipMediaStoreExport.MAX_STREAMED_BYTES
            assertEquals(sha(bytes), LocalSingleZipMediaStoreExport.sha256Checked(LocalSingleZipMediaStoreExport.checkedStream(zip, entry, limit) { false }))
            val read = LocalSingleZipMediaStoreExport.checkedStream(zip, entry, limit) { false }.use { it.readBytes() }
            assertArrayEquals(bytes, read)
        }
        // The buffered reader used by nested review keeps its own limit.
        ZipFile(file).use { zip ->
            assertThrows(IOException::class.java) {
                LocalSingleZipMediaStoreExport.readChecked(zip, zip.getEntry("episode.mkv")) { false }
            }
        }
    }

    @Test fun boundedNestedMemberReadReturnsTheExactBytesIncludingAnEmptyMember() {
        for (bytes in listOf(ByteArray(0), Random(56).nextBytes(65_537))) {
            val file = stored("clip.mp4", bytes)
            ZipFile(file).use { zip ->
                assertArrayEquals(bytes, LocalSingleZipMediaStoreExport.readChecked(zip, zip.getEntry("clip.mp4")) { false })
            }
        }
    }

    @Test fun filesInFoldersAreFoundByTheirReviewedPath() {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            for (name in listOf("Season 1/", "Season 1/e01.srt", "Season 2/e01.srt", "read me.nfo")) {
                zip.putNextEntry(ZipEntry(name)); if (!name.endsWith('/')) zip.write(name.toByteArray()); zip.closeEntry()
            }
        }
        val inventory = io.github.gamesbyian.chunks.model.ZipArchiveInventory.inspect(file)
        val verified = io.github.gamesbyian.chunks.model.ZipPayloadVerifier.verify(file)
        assertTrue(LocalMultiZipMediaStoreExport.eligible(LocalZipReview("pack.zip", file.length(), inventory, verified)))
        val paths = ZipFile(file).use { zip -> LocalSingleZipMediaStoreExport.files(zip).map { it.first } }
        assertTrue(inventory.names.containsAll(paths))
        assertEquals(mapOf("Season 1/e01.srt" to "Season 1 - e01.srt", "Season 2/e01.srt" to "Season 2 - e01.srt",
            "read me.nfo" to "read me.bin"), LocalMultiZipMediaStoreExport.names(paths))
        assertEquals(null, LocalMultiZipMediaStoreExport.names(listOf("a?.txt", "a*.txt")))
    }

    @Test fun aChangedByteFailsAtTheEndAndNeverCompletes() {
        val bytes = Random(53).nextBytes(300 * 1024)
        val file = stored("notes.bin", bytes)
        // Flip one stored payload byte; the central directory still declares the original CRC.
        val start = file.readBytes().indexOfSubsequence(bytes.copyOfRange(0, 64))
        assertTrue(start > 0)
        val offset = start + 1000L
        RandomAccessFile(file, "rw").use { raw ->
            raw.seek(offset)
            val original = raw.read()
            raw.seek(offset)
            raw.write(original xor 0xff)
        }
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("notes.bin")
            assertThrows(IOException::class.java) {
                LocalSingleZipMediaStoreExport.readChecked(zip, entry) { false }
            }
            val limit = LocalSingleZipMediaStoreExport.MAX_STREAMED_BYTES
            assertThrows(IOException::class.java) {
                LocalSingleZipMediaStoreExport.sha256Checked(LocalSingleZipMediaStoreExport.checkedStream(zip, entry, limit) { false })
            }
            assertThrows(IOException::class.java) {
                LocalSingleZipMediaStoreExport.checkedStream(zip, entry, limit) { false }.use { it.readBytes() }
            }
        }
    }

    @Test fun aMemberOverTheLimitOrACancelledReadIsRefused() {
        val bytes = Random(54).nextBytes(64 * 1024)
        val file = stored("clip.mp4", bytes)
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("clip.mp4")
            assertThrows(IOException::class.java) {
                LocalSingleZipMediaStoreExport.checkedStream(zip, entry, bytes.size - 1L) { false }
            }
            assertThrows(IOException::class.java) {
                LocalSingleZipMediaStoreExport.sha256Checked(LocalSingleZipMediaStoreExport.checkedStream(zip, entry, Long.MAX_VALUE) { true })
            }
        }
    }

    private fun ByteArray.indexOfSubsequence(needle: ByteArray): Int {
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
