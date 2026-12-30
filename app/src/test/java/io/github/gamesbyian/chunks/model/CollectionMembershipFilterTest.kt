package io.github.gamesbyian.chunks.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionMembershipFilterTest {
    @Test fun noSelectedCollectionShowsAllTransfersEvenWithoutMemberships() {
        assertTrue(CollectionMembershipFilter.selection(null)(emptyList()))
        assertTrue(CollectionMembershipFilter.selection(null)(listOf("Star Trek")))
    }

    @Test fun selectedCollectionMatchesOnlyExactMembershipNamesIgnoringCase() {
        assertTrue(CollectionMembershipFilter.selection("star trek")(listOf("Star Trek", "Science Fiction")))
        assertFalse(CollectionMembershipFilter.selection("Star Trek")(emptyList()))
        assertFalse(CollectionMembershipFilter.selection("Star Trek")(listOf("Star Trekkin", "Star")))
        assertFalse(CollectionMembershipFilter.selection("Star Trek")(listOf("Doctor Who")))
    }

    @Test fun aSlashNestsACollectionUnderItsParent() {
        assertTrue(CollectionMembershipFilter.selection("Movies")(listOf("Movies / Sci-fi")))
        assertTrue(CollectionMembershipFilter.selection("movies / sci-fi")(listOf("Movies / Sci-fi  /  1970s")))
        assertFalse(CollectionMembershipFilter.selection("Movies / Sci-fi")(listOf("Movies")))
        assertFalse(CollectionMembershipFilter.selection("Movie")(listOf("Movies / Sci-fi")))
        assertEquals(listOf("Movies" to 1, "Movies / Sci-fi" to 1, "Movies / Sci-fi / 1970s" to 1),
            CollectionMembershipFilter.choices(listOf(listOf("Movies /  Sci-fi / 1970s"))))
        // An unspaced slash belongs to the name.
        assertEquals(listOf("AC/DC" to 1), CollectionMembershipFilter.choices(listOf(listOf("AC/DC"))))
        assertFalse(CollectionMembershipFilter.selection("AC")(listOf("AC/DC")))
    }

    @Test fun choicesCountEachTransferOncePerCollectionIncludingParents() {
        val choices = CollectionMembershipFilter.choices(listOf(
            listOf("Movies / Sci-fi", "Movies / Comedy"),
            listOf("movies"),
            listOf("Music")))
        assertEquals(listOf("Movies" to 2, "Movies / Comedy" to 1, "Movies / Sci-fi" to 1, "Music" to 1), choices)
    }
}
