package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFileRenamePlanTest {
    @Test fun namesStayInTheirFolderAndNeverDuplicateTheCurrentName() {
        assertNull(LocalFileRenamePlan.nameProblem("Pilot.mkv", "a.mkv"))
        listOf("", " ", "a/b.mkv", "a\\b.mkv", ".", "..", "a.mkv", "x\u0001.mkv", "é".repeat(200)).forEach {
            assertNotNull(it, LocalFileRenamePlan.nameProblem(it, "a.mkv"))
        }
    }

    @Test fun plexSuggestionsAreOfferedOnlyForTheFileNameItself() {
        // A bare-year movie suggestion edits the file name only.
        val movie = LocalFileRenamePlan.plexLeaf("Movies/The.Matrix.1999.1080p.BluRay.x265-GROUP.mkv")
        assertEquals("The.Matrix.(1999).1080p.BluRay.x265-GROUP.mkv", movie?.first)
        // A season-folder fix would change a folder: not offered as a file rename.
        assertNull(LocalFileRenamePlan.plexLeaf("Show/Staffel 02/Show.S02E01.mkv"))
        assertNull(LocalFileRenamePlan.plexLeaf("Show/Season 1/Show.S01E01.1080p.mkv"))
    }

    @Test fun outcomesAreReportedWithoutOverclaiming() {
        assertTrue(LocalFileRenamePlan.message(LocalFileRelink.Relinked(null, LocalCommandOutcome.VERIFIED, true))
            .startsWith("Renamed. Every piece"))
        assertTrue(LocalFileRenamePlan.message(LocalFileRelink.Relinked(null, LocalCommandOutcome.VERIFIED, false))
            .contains("did not verify"))
        assertTrue(LocalFileRenamePlan.message(LocalFileRelink.Relinked(null, LocalCommandOutcome.UNCERTAIN, false))
            .contains("still running"))
        assertEquals("Not renamed: A file with the new name already exists.",
            LocalFileRenamePlan.message(LocalFileRelink.Refused("A file with the new name already exists")))
        assertTrue(LocalFileRenamePlan.message(LocalFileRelink.Uncertain("x")).contains("Start stays refused"))
    }
}
