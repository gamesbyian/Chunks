package io.github.gamesbyian.chunks.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionMembershipFilterTest {
    @Test fun noSelectedCollectionShowsAllTransfersEvenWithoutMemberships() {
        assertTrue(CollectionMembershipFilter.matches(null, emptyList()))
        assertTrue(CollectionMembershipFilter.matches(null, listOf("Star Trek")))
    }

    @Test fun selectedCollectionMatchesOnlyExactMembershipNamesIgnoringCase() {
        assertTrue(CollectionMembershipFilter.matches("star trek", listOf("Star Trek", "Science Fiction")))
        assertFalse(CollectionMembershipFilter.matches("Star Trek", emptyList()))
        assertFalse(CollectionMembershipFilter.matches("Star Trek", listOf("Star Trekkin", "Star")))
        assertFalse(CollectionMembershipFilter.matches("Star Trek", listOf("Doctor Who")))
    }

    @Test fun aSlashNestsACollectionUnderItsParent() {
        assertTrue(CollectionMembershipFilter.matches("Movies", listOf("Movies / Sci-fi")))
        assertTrue(CollectionMembershipFilter.matches("movies / sci-fi", listOf("Movies / Sci-fi  /  1970s")))
        assertFalse(CollectionMembershipFilter.matches("Movies / Sci-fi", listOf("Movies")))
        assertFalse(CollectionMembershipFilter.matches("Movie", listOf("Movies / Sci-fi")))
        assertEquals(listOf("Movies", "Movies / Sci-fi"), CollectionMembershipFilter.parents("Movies /  Sci-fi / 1970s"))
        // An unspaced slash belongs to the name.
        assertEquals(emptyList<String>(), CollectionMembershipFilter.parents("AC/DC"))
        assertFalse(CollectionMembershipFilter.matches("AC", listOf("AC/DC")))
    }

    @Test fun choicesCountEachTransferOncePerCollectionIncludingParents() {
        val choices = CollectionMembershipFilter.choices(listOf(
            listOf("Movies / Sci-fi", "Movies / Comedy"),
            listOf("movies"),
            listOf("Music")))
        assertEquals(listOf("Movies" to 2, "Movies / Comedy" to 1, "Movies / Sci-fi" to 1, "Music" to 1), choices)
    }
}
