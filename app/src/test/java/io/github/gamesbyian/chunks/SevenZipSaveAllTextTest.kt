package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Test

class SevenZipSaveAllTextTest {
    @Test
    fun countsSavedAndPreviouslySavedFiles() {
        assertEquals("All 3 files are saved and verified in Downloads / Chunks Exports.", sevenZipAllText(3, 0, 3))
        assertEquals("All 3 files are saved and verified in Downloads / Chunks Exports. 1 had already been saved.",
            sevenZipAllText(2, 1, 3))
        assertEquals("1 of 3 files are saved and verified in Downloads / Chunks Exports.", sevenZipAllText(1, 0, 3))
    }
}
