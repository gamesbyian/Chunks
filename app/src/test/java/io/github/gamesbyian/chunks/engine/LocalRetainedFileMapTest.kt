package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRetainedFileMapTest {
    private val native = "d4:abcdi1e4:infod4:name6:Seriese6:pieces3:xyz5:zzzzzli1ei2eee".toByteArray()
    private fun declared(vararg paths: String, padding: Int = -1) = paths.mapIndexed { i, p ->
        LocalEffectivePayloadRoster.DeclaredFile(p, i * 100L, 100L, padding = i == padding)
    }

    @Test fun embedReadAndStripPreserveEveryNativeByte() {
        val record = LocalRetainedFileMap.Record(mapOf(2 to "Series/Ã©/x.bin", 0 to "other.bin"), verified = false)
        val embedded = requireNotNull(LocalRetainedFileMap.embed(native, record))
        assertEquals(record, LocalRetainedFileMap.read(embedded))
        assertTrue(LocalRetainedFileMap.present(embedded))
        // Inserted in sorted key position: after "abcd", before "info".
        assertTrue(String(embedded, Charsets.ISO_8859_1).startsWith("d4:abcdi1e22:chunks-effective-filesd3:map"))
        assertArrayEquals(native, LocalRetainedFileMap.strip(embedded))
        val replaced = requireNotNull(LocalRetainedFileMap.embed(embedded, record.copy(verified = true)))
        assertEquals(record.copy(verified = true), LocalRetainedFileMap.read(replaced))
        assertArrayEquals(native, LocalRetainedFileMap.strip(replaced))
    }

    @Test fun absentMalformedOrUnsupportedRecordsReadAsNothing() {
        assertNull(LocalRetainedFileMap.read(native))
        assertFalse(LocalRetainedFileMap.present(native))
        assertArrayEquals(native, LocalRetainedFileMap.strip(native))
        for (bad in listOf("", "le", "d3:abc", "d4:abcdi1e", "d4:abcdi1eex", "d1:ai1e1:ai2ee", "d1:a99:xe"))
            assertNull(bad, LocalRetainedFileMap.embed(bad.toByteArray(), LocalRetainedFileMap.Record(mapOf(0 to "a"), false)))
        val wrongVersion = "d22:chunks-effective-filesd3:maplli0e1:aee1:vi2e8:verifiedi0eee".toByteArray()
        assertTrue(LocalRetainedFileMap.present(wrongVersion))
        assertNull(LocalRetainedFileMap.read(wrongVersion))
        val extraField = "d22:chunks-effective-filesd3:maplli0e1:aee1:vi1e8:verifiedi0e1:zi0eee".toByteArray()
        assertNull(LocalRetainedFileMap.read(extraField))
        val duplicateIndex = "d22:chunks-effective-filesd3:maplli0e1:aeli0e1:bee1:vi1e8:verifiedi0eee".toByteArray()
        assertNull(LocalRetainedFileMap.read(duplicateIndex))
        val empty = "d22:chunks-effective-filesd3:maple1:vi1e8:verifiedi0eee".toByteArray()
        assertNull(LocalRetainedFileMap.read(empty))
        val invalidUtf8 = byteArrayOf(*"d22:chunks-effective-filesd3:maplli0e1:".toByteArray(), 0xff.toByte(),
            *"ee1:vi1e8:verifiedi0eee".toByteArray())
        assertNull(LocalRetainedFileMap.read(invalidUtf8))
        val deep = "d1:a" + "l".repeat(200) + "e".repeat(200) + "e"
        assertNull(LocalRetainedFileMap.embed(deep.toByteArray(), LocalRetainedFileMap.Record(mapOf(0 to "a"), false)))
    }

    @Test fun proposedMapsMustStayUnambiguousRelativeChildren() {
        val files = declared("Series/a.bin", "Series/b.bin", "Series/pad", padding = 2)
        assertNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/renamed.bin"), files))
        assertNull(LocalRetainedFileMap.problem(mapOf(0 to "outside.bin", 1 to "Other/b.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(emptyMap(), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/b.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "SERIES/B.BIN"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "x.bin", 1 to "x.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "../x.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "/abs/x.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/a.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(2 to "pad.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(9 to "x.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/b.bin/inner"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "series/a2.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/x.bin", 1 to "x.bin"), files))
    }

    @Test fun nativeExportFormMatchesThePinnedDependency() {
        val files = declared("Series/a.bin", "Series/b.bin")
        assertEquals("Series", LocalRetainedFileMap.torrentFolder(files))
        assertNull(LocalRetainedFileMap.torrentFolder(declared("single.bin")))
        assertNull(LocalRetainedFileMap.torrentFolder(declared("A/a.bin", "B/b.bin")))
        // Recorded by LocalNativeFileMapExportContractTest against libtorrent4j 2.1.0-39.
        assertEquals(mapOf(0 to "renamed.bin", 1 to "Nested/r.bin", 2 to "outside.bin", 3 to "Elsewhere/r.bin"),
            LocalRetainedFileMap.nativeExportForm(mapOf(0 to "Series/renamed.bin", 1 to "Series/Nested/r.bin",
                2 to "outside.bin", 3 to "Elsewhere/r.bin"), "Series"))
        assertEquals(mapOf(0 to "x/y.bin"), LocalRetainedFileMap.nativeExportForm(mapOf(0 to "x/y.bin"), null))
    }
}
