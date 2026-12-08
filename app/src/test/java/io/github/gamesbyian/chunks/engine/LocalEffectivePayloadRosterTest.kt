package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalEffectivePayloadRosterTest {
    @get:Rule val temp = TemporaryFolder()

    private val declared = listOf(
        LocalEffectivePayloadRoster.DeclaredFile("Series/first.bin", 0, 11, padding = false),
        LocalEffectivePayloadRoster.DeclaredFile("Series/.pad/5", 11, 5, padding = true),
        LocalEffectivePayloadRoster.DeclaredFile("Series/second.bin", 16, 3, padding = false)
    )

    @Test fun nestedAndOutsideTorrentRootMapsRetainExactPlaceAndGeometryWithoutTouchingBytes() {
        val place = temp.newFolder("selected")
        val canonical = write(place, "Series/first.bin", "other bytes")
        for (relative in listOf("Series/Nested/renamed.bin", "Archive/renamed.bin")) {
            val physical = write(place, relative, "saved bytes")
            val roster = survey(place, mapOf(0 to relative))
            assertEquals(listOf(relative, "Series/second.bin"), roster.backingPaths)
            assertEquals(declared, roster.files.map { it.declared })
            assertEquals(listOf(0, 1, 2), roster.files.map { it.index })
            assertNull(roster.files[1].backingPath)
            assertEquals("other bytes", canonical.readText())
            assertEquals("saved bytes", physical.readText())
        }
    }

    @Test fun wrongIndicesPaddingAliasesAndPrefixLossCannotQualify() {
        val place = temp.newFolder("reviewed")
        for (map in listOf(
            mapOf(-1 to "renamed.bin"), mapOf(3 to "renamed.bin"), mapOf(1 to "pad.bin"),
            mapOf(0 to "series/SECOND.bin"), mapOf(0 to "Series/FIRST.bin"),
            mapOf(0 to "renamed.bin", 2 to "RENAMED.bin"), mapOf(0 to "dir", 2 to "dir/child"),
            mapOf(0 to "../escaped.bin"), mapOf(0 to "/escaped.bin")
        )) {
            assertThrows(IllegalArgumentException::class.java) { survey(place, map) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalEffectivePayloadRoster.surveyed(place, declared,
                mapOf(0 to "Series/Nested/renamed.bin"), mapOf(0 to "Nested/renamed.bin"))
        }
        assertTrue(place.list().orEmpty().isEmpty())
    }

    @Test fun selectedPlaceSymlinkCannotLeadTheNativePathIntoAnotherPlace() {
        val place = temp.newFolder("selected")
        val outside = temp.newFolder("outside")
        val canary = write(outside, "outside.bin", "untouched")
        Files.createSymbolicLink(File(place, "alias").toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) { survey(place, mapOf(0 to "alias/outside.bin")) }
        assertEquals("untouched", canary.readText())
    }

    @Test fun mappedAdmissionRefusesNativeSymbolicLinksAndOverlappingFileExtents() {
        val place = temp.newFolder("native-geometry")
        val map = mapOf(0 to "renamed.bin")
        for (entry in listOf(declared.last().copy(symlink = true), declared.last().copy(offset = 15))) {
            assertThrows(IllegalArgumentException::class.java) {
                LocalEffectivePayloadRoster.surveyed(place, declared.dropLast(1) + entry, map, map)
            }
        }
        assertTrue(place.list().orEmpty().isEmpty())
    }

    @Test fun mappedBackingMustBePresentWithTheReviewedLengthAndOneLink() {
        val place = temp.newFolder("mapped-backing")
        val map = mapOf(0 to "mapped.bin")
        assertThrows(IllegalArgumentException::class.java) { survey(place, map) }
        val recovery = write(place, "mapped.bin", "short")
        assertThrows(IllegalArgumentException::class.java) { survey(place, map) }
        recovery.writeText("elevenbytes")
        assertEquals("mapped.bin", survey(place, map).files.first().backingPath)
        val alias = File(place, "other.bin")
        Files.createLink(alias.toPath(), recovery.toPath())
        assertThrows(IllegalArgumentException::class.java) { survey(place, map) }
        assertEquals("elevenbytes", recovery.readText())
        assertEquals("elevenbytes", alias.readText())
    }

    private fun survey(place: File, map: Map<Int, String>) =
        LocalEffectivePayloadRoster.surveyed(place, declared, map, map)

    private fun write(place: File, relative: String, text: String) = File(place, relative).apply {
        parentFile?.mkdirs()
        writeText(text)
    }
}
