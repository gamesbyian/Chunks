package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.PlexNameAnalyzer.Bucket
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlexNameAnalyzerTest {
    private fun check(raw: String) = PlexNameAnalyzer.analyze(raw)

    /** Everything outside the edited spans must be byte-identical: no cosmetic cleanup ever rides along. */
    private fun assertOnlyEditedSpansChange(finding: PlexNameAnalyzer.Finding) {
        var rawAt = 0
        var outAt = 0
        val out = finding.proposed
        for (edit in finding.edits.sortedBy { it.start }) {
            val kept = edit.start - rawAt
            assertEquals(finding.raw.substring(rawAt, edit.start), out.substring(outAt, outAt + kept))
            outAt += kept + edit.replacement.length
            rawAt = edit.endExclusive
        }
        assertEquals(finding.raw.substring(rawAt), out.substring(outAt))
    }

    @Test fun scannerFriendlyTechnicalNamesNeedNoChange() {
        for (raw in listOf(
            "Show.Name.S02E17.1080p.WEB-DL.DDP5.1.H.264-GROUP.mkv",
            "Band of Brothers (2001) - s01e01 - Currahee.mkv",
            "Show/Season 02/Show.S02E05.720p.HDTV.x264-GRP.mkv",
            "Show/Specials/Show - s00e13 - Making Of.mkv",
            "Grey's Anatomy (2005) - s02e01-e03.avi",
            "The Matrix (1999) 1080p BluRay x265-GROUP.mkv",
            "The Colbert Report (2005) - 2011-11-15 - Elijah Wood.avi",
            "Daily.Show.15.11.2011.mkv"
        )) {
            val finding = check(raw)
            assertEquals(raw, Bucket.COMPATIBLE, finding.bucket)
            assertFalse(raw, finding.changed)
            assertEquals(raw, finding.proposed)
            assertTrue(raw, finding.reasons.all { it.source != null })
        }
    }

    @Test fun aDottedMovieYearIsOnlyASuggestionThatAddsParenthesesAndKeepsEverythingElse() {
        val finding = check("The.Matrix.1999.1080p.BluRay.x265-GROUP.mkv")
        assertEquals(Kind.MOVIE, finding.kind)
        assertEquals("Plex may already read it; never a Safe fix", Bucket.REVIEW, finding.bucket)
        assertEquals("The.Matrix.(1999).1080p.BluRay.x265-GROUP.mkv", finding.proposed)
        assertOnlyEditedSpansChange(finding)
    }

    @Test fun nothingIsInventedWhenTheNameIsAmbiguous() {
        // No year, year-like titles and a year that may be the title all abstain without edits.
        for (raw in listOf("Home.Movie.1080p.mkv", "2001.A.Space.Odyssey.1968.mkv", "1917.mkv",
            "Blade.Runner.2049.2017.2160p.mkv")) {
            val finding = check(raw)
            assertEquals(raw, Bucket.REVIEW, finding.bucket)
            assertFalse(raw, finding.changed)
        }
        val two = check("Show.S01E01.S01E02.mkv")
        assertEquals(Bucket.REVIEW, two.bucket); assertFalse(two.changed)
        val pack = check("Show.S01E01-E40.mkv")
        assertEquals(Bucket.REVIEW, pack.bucket); assertFalse(pack.changed)
    }

    @Test fun undocumentedEpisodeNotationsGetMinimalReviewedEdits() {
        val alt = check("Show.Name.1x05.720p.HDTV.mkv")
        assertEquals(Bucket.REVIEW, alt.bucket)
        assertEquals("Show.Name.s01e05.720p.HDTV.mkv", alt.proposed)
        assertOnlyEditedSpansChange(alt)
        assertEquals("Show.Name.S03E07.mkv", check("Show.Name.3X7.mkv").proposed)

        val joined = check("Show.S02E18E19.1080p.mkv")
        assertEquals(Bucket.REVIEW, joined.bucket)
        assertEquals("Show.S02E18-E19.1080p.mkv", joined.proposed)
        assertOnlyEditedSpansChange(joined)
        assertEquals("Show.s02e18-e19.mkv", check("Show.s02e18-19.mkv").proposed)
        assertEquals("Show.S02E18-E19.mkv", check("Show.S02E18.E19.mkv").proposed)
    }

    @Test fun aForeignSeasonFolderWordIsTheOnlySafeFixAndOnlyTheWordChanges() {
        val finding = check("Serie/Staffel 02/Serie.S02E03.German.1080p.mkv")
        assertEquals(Bucket.SAFE, finding.bucket)
        assertEquals("Serie/Season 02/Serie.S02E03.German.1080p.mkv", finding.proposed)
        assertEquals(1, finding.edits.size)
        assertOnlyEditedSpansChange(finding)
        assertTrue(finding.reasons.any { it.code == "season-folder-word" && "Staffel 02" in it.message })
    }

    @Test fun aSeasonFolderThatDisagreesWithTheFileIsNeverResolvedAutomatically() {
        val finding = check("Show/Season 03/Show.S02E01.mkv")
        assertEquals(Bucket.REVIEW, finding.bucket)
        assertFalse(finding.changed)
        val special = check("Show/Specials/Show.S01E01.mkv")
        assertEquals(Bucket.REVIEW, special.bucket)
    }

    @Test fun sidecarsAndNonVideoAreUnsupportedNotRenamed() {
        for (raw in listOf("Movie (1999).en.srt", "Album/01 Track.flac", "Book.epub", "notes.txt", "Show.S01E01.nfo")) {
            val finding = check(raw)
            assertEquals(raw, Bucket.UNSUPPORTED, finding.bucket)
            assertFalse(raw, finding.changed)
            assertEquals(Kind.NOT_VIDEO, finding.kind)
        }
    }

    @Test fun unicodeAndOddDotsArePreservedExactly() {
        val finding = check("Amélie..2001..[1080p].mkv")
        assertEquals("Amélie..(2001)..[1080p].mkv", finding.proposed)
        assertOnlyEditedSpansChange(finding)
    }

    @Test fun overlappingEditsAreRefused() {
        val result = runCatching {
            PlexNameAnalyzer.apply("abcdef", listOf(PlexNameAnalyzer.Edit(1, 4, "x"), PlexNameAnalyzer.Edit(3, 5, "y")))
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }
}
