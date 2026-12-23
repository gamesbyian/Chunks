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

    @Test fun subtitlesFollowOnlyTheOneVideoTheyName() {
        fun roster(vararg paths: String) = paths.mapIndexed { index, path ->
            io.github.gamesbyian.chunks.engine.LocalTransferFile(index, path, 10, 10, true)
        }
        fun found(video: String, vararg others: String) =
            LocalFileRenamePlan.subtitles(video, roster(video, *others)).map { it.first.path to it.second }
        assertEquals(listOf("A/f.srt" to "", "A/f.en.ass" to ".en", "A/f.eng.forced.srt" to ".eng.forced"),
            found("A/f.mkv", "A/f.srt", "A/f.en.ass", "A/f.eng.forced.srt", "B/f.srt", "A/f.2.srt", "A/other.srt", "A/f.nfo"))
        assertTrue("two videos share the name", found("A/f.mkv", "A/f.mp4", "A/f.srt").isEmpty())
        assertTrue("the longer name owns it", found("A/f.mkv", "A/f.en.mkv", "A/f.en.srt").isEmpty())
        assertTrue(found("A/f.srt", "A/f.en.srt").isEmpty())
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
