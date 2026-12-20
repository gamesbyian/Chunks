package io.github.gamesbyian.chunks

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalZipTransferExtractionTest {
    @get:Rule val folder = TemporaryFolder()

    private fun zip(entries: List<Pair<String, ByteArray?>>, stored: Boolean = false): File =
        folder.newFile().also { target ->
            ZipOutputStream(target.outputStream()).use { out ->
                for ((name, bytes) in entries) {
                    out.putNextEntry(ZipEntry(name).apply {
                        if (stored && bytes != null) {
                            method = ZipEntry.STORED; size = bytes.size.toLong(); compressedSize = size
                            crc = CRC32().apply { update(bytes) }.value
                        }
                    })
                    bytes?.let(out::write)
                    out.closeEntry()
                }
            }
        }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun refused(file: File) = try {
        LocalZipTransferExtraction.decodeAll(file) { false }
        false
    } catch (_: LocalZipTransferExtraction.Refusal) { true }

    @Test fun decodesEveryMemberWithItsDigestAndSkipsDirectories() {
        val video = ByteArray(70_000) { (it * 31 % 251).toByte() }
        val text = "notes\n".repeat(500).toByteArray()
        val members = LocalZipTransferExtraction.decodeAll(
            zip(listOf("Season/" to null, "Season/Show.mkv" to video, "Notes, v1.txt" to text))) { false }
        assertEquals(listOf("Season/Show.mkv", "Notes, v1.txt"), members.map { it.path })
        assertEquals(listOf(sha(video), sha(text)), members.map { it.sha256 })
        assertEquals("Show.mkv", members[0].requestedName)
        assertEquals("Notes_ v1.txt", members[1].requestedName)
        assertTrue(members.all { it.supported })
        assertFalse(LocalZipTransferExtraction.Member("tool.exe", 1, "").supported)
    }

    @Test fun refusesCorruptionTraversalDuplicatesEmptyAndCancellation() {
        val bytes = ByteArray(10_000) { it.toByte() }
        val corrupt = zip(listOf("Clip.mkv" to bytes), stored = true)
        RandomAccessFile(corrupt, "rw").use { it.seek(500); val b = it.read(); it.seek(500); it.write(b xor 1) }
        assertTrue(refused(corrupt))
        assertTrue(refused(zip(listOf("../evil.txt" to bytes))))
        assertTrue(refused(zip(listOf("a/./b.txt" to bytes))))
        assertTrue(refused(zip(listOf("A.txt" to bytes, "a.txt" to bytes))))
        assertTrue(refused(zip(listOf("Only/" to null))))
        assertTrue(refused(folder.newFile().apply { writeBytes(ByteArray(64)) }))
        assertTrue(try { LocalZipTransferExtraction.decodeAll(zip(listOf("x.txt" to bytes))) { true }; false }
            catch (refusal: LocalZipTransferExtraction.Refusal) { refusal.reason == "Review was cancelled." })
    }

    @Test fun forecastIncludesTemporaryCopiesOnlyForTheDiskStageAndKeepsUnknownSpaceUnknown() {
        val mib = 1L shl 20
        val room = 100 * mib to 400 * mib
        val zip = LocalZipTransferExtraction
        assertTrue(zip.forecast(10 * mib, 27 * mib, room).contains("Temporary storage could exceed"))
        assertTrue(zip.forecast(129 * mib, 27 * mib, room).contains("${9 * mib} bytes."))
        assertTrue(zip.forecast(128 * mib, 37 * mib, room).contains("may not fit"))
        assertTrue(zip.forecast(128 * mib, 37 * mib, null).contains("free space unknown"))
        assertFalse(zip.fits(1, Long.MIN_VALUE, 400 * mib))
        assertFalse(zip.fits(1, 100 * mib, 0))
    }

    @Test fun freeSpaceKeepsAPlatformLikeReserve() {
        val mib = 1L shl 20
        assertTrue(LocalZipTransferExtraction.fits(36 * mib, 100 * mib, 400 * mib))
        assertFalse(LocalZipTransferExtraction.fits(37 * mib, 100 * mib, 400 * mib))
        assertTrue(LocalZipTransferExtraction.fits(100 * mib, 600 * mib, 64L * 1024 * mib))
        assertFalse(LocalZipTransferExtraction.fits(101 * mib, 600 * mib, 64L * 1024 * mib))
        assertFalse(LocalZipTransferExtraction.fits(-1, 600 * mib, 64L * 1024 * mib))
    }

    @Test fun outcomeTextReportsEarlierAndStoppedSaves() {
        assertEquals("2 new file(s) saved and verified in Downloads/Chunks Exports. 1 earlier save(s) are unconfirmed and were not repeated; " +
            "review Downloads/Chunks Exports. Stopped before 1 file(s) because saving was cancelled or the ZIP changed. The ZIP was kept.",
            zipOutcomeText(LocalZipTransferExtraction.Outcome.Saved(2, 0, 1, 4)))
    }
}
