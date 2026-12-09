package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Test

/** The Details suggestion names this transfer's own payload, never a broader or escaped folder. */
class MediaManagerPathSuggestionTest {
    @Test fun joinsTheReportedFolderWithThePlainTorrentName() {
        assertEquals("/downloads/complete/Show S01", mediaManagerPathSuggestion("/downloads/complete/", "Show S01"))
        assertEquals("/Show S01", mediaManagerPathSuggestion("/", "Show S01"))
        assertEquals("D:\\Torrents\\Film (2020)", mediaManagerPathSuggestion("D:\\Torrents\\", "Film (2020)"))
        assertEquals("\\\\nas\\media\\Film", mediaManagerPathSuggestion("\\\\nas\\media", "Film"))
    }

    @Test fun aFolderAlreadyNamingTheTransferIsNotDoubled() {
        assertEquals("/downloads/Show S01", mediaManagerPathSuggestion("/downloads/Show S01/", "Show S01"))
    }

    @Test fun anUnsafeNameFallsBackToTheReportedFolderForReview() {
        for (name in listOf("", " ", ".", "..", "a/b", "a\\b", "a\u0000b"))
            assertEquals(name, "/downloads", mediaManagerPathSuggestion("/downloads", name))
    }
}
