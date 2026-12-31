package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.SubtitlePairing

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
            SubtitlePairing(roster(video, *others)) { it.path }.forVideo(video).map { it.first.path to it.second }
        assertEquals(listOf("A/f.srt" to "", "A/f.en.ass" to ".en", "A/f.eng.forced.srt" to ".eng.forced"),
            found("A/f.mkv", "A/f.srt", "A/f.en.ass", "A/f.eng.forced.srt", "B/f.srt", "A/f.2.srt", "A/other.srt", "A/f.nfo"))
        assertTrue("two videos share the name", found("A/f.mkv", "A/f.mp4", "A/f.srt").isEmpty())
        assertTrue("the longer name owns it", found("A/f.mkv", "A/f.en.mkv", "A/f.en.srt").isEmpty())
        assertTrue(found("A/f.srt", "A/f.en.srt").isEmpty())
        assertTrue(found("A/f.mkv", "A/F.mp4", "A/f.en.srt").isEmpty())
        assertTrue(found("A/f.mkv", "A/f.EN.srt").isEmpty())
        assertTrue(found("A/f.mkv", "A/f.en.mkv", "A/f.en.sdh.srt").isEmpty())
        assertTrue(found("A/İ.mkv", "A/i.mp4", "A/İ.en.srt").isEmpty())
        assertEquals(listOf("A/f.sdh.srt" to ".sdh"), found("A/f.mkv", "A/f.sdh.srt"))
    }

    @Test fun oneFolderObservationServesEveryVideoInThatFolder() {
        val paths = (1..50).flatMap { listOf("Show/episode$it.mkv", "Show/episode$it.en.srt") }
        var pathReads = 0
        val subtitles = SubtitlePairing(paths) { path -> pathReads++; path }
        assertEquals(listOf("Show/episode1.en.srt" to ".en"), subtitles.forVideo("Show/episode1.mkv"))
        val readsForFolder = pathReads
        for (episode in 2..50) {
            assertEquals(listOf("Show/episode$episode.en.srt" to ".en"), subtitles.forVideo("Show/episode$episode.mkv"))
        }
        assertEquals(paths.size, readsForFolder)
        assertEquals(readsForFolder, pathReads)
    }

    @Test fun oversizedParentDoesNotRetainMembersOrRefuseItsEligibleChild() {
        val limit = io.github.gamesbyian.chunks.engine.LocalRenameFolderSource.MAX_FILES
        val files = (0..limit).map { index ->
            io.github.gamesbyian.chunks.engine.LocalTransferFile(index, "Wide/file-$index", 10, 10, true)
        }
        val child = io.github.gamesbyian.chunks.engine.LocalTransferFile(limit + 1, "Wide/Child/child", 10, 10, true)
        val first = child.copy(index = limit + 2, path = "Able/file")
        val folders = LocalFolderRenamePlan.folders(files + child + first)
        assertEquals(listOf("Able", "Wide/Child"), folders.keys.toList())
        assertEquals(listOf(child), folders["Wide/Child"])
    }

    @Test fun folderSuggestionsNeedEveryFileToAgree() {
        fun file(index: Int, path: String, done: Long = 10) =
            io.github.gamesbyian.chunks.engine.LocalTransferFile(index, path, 10, done, true)
        val roster = listOf(file(0, "Show/Staffel 1/S.S01E01.mkv"), file(1, "Show/Staffel 2/S.S02E01.mkv"),
            file(2, "Show/Staffel 2/S.S02E02.mkv", 4), file(3, "Show/Staffel 3/S.S04E01.mkv"))
        val folders = LocalFolderRenamePlan.folders(roster)
        assertEquals("an incomplete file holds back every folder above it", setOf("Show/Staffel 1", "Show/Staffel 3"), folders.keys)
        assertEquals("Season 1", LocalFolderRenamePlan.plexName(folders.getValue("Show/Staffel 1")))
        assertNull("the file names another season", LocalFolderRenamePlan.plexName(folders.getValue("Show/Staffel 3")))
        val moved = listOf(file(0, "Show/Season 1/a.mkv"), file(1, "Show/Season 1/x/b.mkv"))
        assertEquals("Staffel 1", LocalFolderRenamePlan.originalName("Show/Season 1", moved,
            mapOf(0 to "Show/Staffel 1/a.mkv", 1 to "Show/Staffel 1/x/b.mkv")))
        assertNull(LocalFolderRenamePlan.originalName("Show/Season 1", moved,
            mapOf(0 to "Show/Staffel 1/a.mkv", 1 to "Show/Staffel 2/x/b.mkv")))
        assertNull(LocalFolderRenamePlan.originalName("Show/Season 1", moved, mapOf(0 to "Show/Staffel 1/a.mkv")))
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
