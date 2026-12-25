package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNestedZipOutputNameTest {
    @Test fun aNameDownloadsWouldChangeCanUseAnExplicitCompatibleOne() {
        assertEquals("Cafe\u0301-雪.txt", LocalNestedZipPublication.defaultOutputName("Cafe\u0301-雪.txt"))
        val source = "What: 雪?.txt"
        assertEquals("nested-file.txt", LocalNestedZipPublication.defaultOutputName(source))
        assertEquals("Original (1).txt", LocalNestedZipPublication.defaultOutputName("Original (1).txt"))
        assertTrue(LocalNestedZipPublication.validOutputName(source, "Reviewed notes.txt"))
        assertFalse(LocalNestedZipPublication.validOutputName(source, source))
        assertFalse(LocalNestedZipPublication.validOutputName(source, "Reviewed.pdf"))
        assertFalse(LocalNestedZipPublication.validOutputName(source, "Different type.json"))
        assertFalse(LocalNestedZipPublication.validOutputName(source, "../outside.txt"))
        assertNull(LocalNestedZipPublication.defaultOutputName("Unknown executable.exe"))
    }
}
