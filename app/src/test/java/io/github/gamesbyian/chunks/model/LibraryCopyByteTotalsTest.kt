package io.github.gamesbyian.chunks.model

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryCopyByteTotalsTest {
    private fun file(bytes: Long) = LibraryCopyFile(File("unused"), "x", bytes)
    private fun checked(files: List<LibraryCopyFile>) = files.checkedByteTotal(LibraryCopyFile::sizeBytes)

    @Test fun ordinaryAndZeroLengthFilesSumExactly() {
        assertEquals(0L, checked(emptyList()))
        assertEquals(30L, checked(listOf(file(0L), file(10L), file(20L))))
        assertEquals(Long.MAX_VALUE, checked(listOf(file(Long.MAX_VALUE), file(0L))))
    }

    @Test fun sumAboveSignedLongMaximumNeverWrapsOrLooksReclaimable() {
        assertNull(checked(listOf(file(Long.MAX_VALUE), file(1L))))
        assertNull(checked(listOf(file(Long.MAX_VALUE / 2 + 1), file(Long.MAX_VALUE / 2 + 1))))
        assertNull(checked(listOf(file(1L), file(Long.MAX_VALUE))))
    }

    @Test fun invalidPerFileSizeIsRejected() {
        assertNull(checked(listOf(file(1L), file(-1L))))
        assertNull(checked(listOf(file(-1L))))
    }
    @Test fun unknownSizeStopsTheTotalWithoutReadingFurtherRows() {
        val sizes = listOf<Long?>(10L, null, 20L)
        var reads = 0
        assertNull(sizes.checkedByteTotal { reads++; it })
        assertEquals(2, reads)
    }

}
