package io.github.gamesbyian.chunks.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaTypeGroupTest {
    @Test fun nameDecidesWhenNothingWasChosen() {
        assertEquals(MediaTypeGroup.TV, MediaTypeGroup.forTransfer("The.Office.S02E04.720p.WEB", null))
        assertEquals(MediaTypeGroup.MOVIES, MediaTypeGroup.forTransfer("Heat.1995.1080p.BluRay.x264", null))
    }

    @Test fun aChosenCategoryOrConfirmedMatchWins() {
        assertEquals(MediaTypeGroup.BOOKS, MediaTypeGroup.forTransfer("Heat.1995.1080p.BluRay.x264", MediaKind.BOOK))
        assertEquals(MediaTypeGroup.MUSIC, MediaTypeGroup.forTransfer("Something", MediaKind.AUDIO))
    }

    @Test fun adultIsNeverGrouped() {
        assertNull(MediaTypeGroup.forTransfer("Some.XXX.Release.1080p", MediaKind.MOVIE))
        assertNull(MediaTypeGroup.forTransfer("Anything", MediaKind.ADULT))
    }
}
