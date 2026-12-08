package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class SevenZipVolumeReviewTest {
    private fun file(path: String, index: Int, verified: Boolean = true) =
        LocalTransferFile(index, path, 16_384L, if (verified) 16_384L else 0L, true)

    @Test fun numericVolumeReviewKeepsExactNamesAndRefusesMissingOrMixedSets() {
        val second = file("folder/Test.7z.002", 0)
        val first = file("folder/Test.7z.001", 1)
        val groups = requireNotNull(SevenZipVolumeReview.groups(listOf(second, first, file("folder/other.7z", 2))))
        assertEquals(listOf(first, second), groups.first().files)
        assertEquals("folder/Test.7z", groups.first().path)
        assertTrue(groups.all { it.canInspect })
        val ambiguous = listOf(
            listOf(first, file("folder/Test.7z.003", 2)),
            listOf(first, file("folder/test.7z.002", 2)),
            listOf(first, second, file("folder/Test.7z", 2)),
            listOf(first, file("folder/Test.7z.002", 2, verified = false))
        )
        ambiguous.forEach { assertFalse(SevenZipVolumeReview.groups(it)!!.single().canInspect) }
    }

    @Test fun bothChecksumsAreVerifiedEvenAcrossVolumeBoundaries() {
        val raw = archive()
        val firstVolume = raw.copyOfRange(0, 19)
        val secondVolume = raw.copyOfRange(19, raw.lastIndex)
        val thirdVolume = raw.copyOfRange(raw.lastIndex, raw.size)
        assertEquals(SevenZipVolumeReview.Header.CHECKED,
            SevenZipVolumeReview.inspect(listOf(source(firstVolume), source(secondVolume), source(thirdVolume))))
        assertEquals(SevenZipVolumeReview.Header.INCOMPLETE,
            SevenZipVolumeReview.inspect(listOf(source(firstVolume), source(secondVolume))))
        val corrupted = thirdVolume.copyOf().also { it[0] = 7 }
        assertEquals(SevenZipVolumeReview.Header.INVALID,
            SevenZipVolumeReview.inspect(listOf(source(firstVolume), source(secondVolume), source(corrupted))))
        val badStart = raw.copyOf().also { it[12] = 4 }
        assertEquals(SevenZipVolumeReview.Header.INVALID, SevenZipVolumeReview.inspect(listOf(source(badStart))))
    }

    @Test fun oversizedOrUnsignedHeaderRangesCannotReadOutsideReviewedBytes() {
        assertEquals(SevenZipVolumeReview.Header.UNAVAILABLE,
            SevenZipVolumeReview.inspect(listOf(source(archive(offset = Long.MIN_VALUE)))))
        assertEquals(SevenZipVolumeReview.Header.INCOMPLETE,
            SevenZipVolumeReview.inspect(listOf(source(archive(offset = Long.MAX_VALUE)))))
    }

    private fun archive(offset: Long = 3): ByteArray {
        val next = byteArrayOf(1, 2, 3, 4)
        val start = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        start.put(byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c, 0, 4))
        start.putInt(0)
        start.putLong(offset)
        start.putLong(next.size.toLong())
        start.putInt(crc(next))
        start.putInt(8, crc(start.array().copyOfRange(12, 32)))
        return start.array() + ByteArray(3) + next
    }

    private fun crc(bytes: ByteArray): Int = CRC32().apply { update(bytes) }.value.toInt()
    private fun source(data: ByteArray) = object : MediaByteSource {
        override val size = data.size.toLong()
        override fun read(offset: Long, length: Int) = data.copyOfRange(offset.toInt(), offset.toInt() + length)
    }
}
