package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.MediaAssignmentState
import io.github.gamesbyian.chunks.media.MediaAttribution
import io.github.gamesbyian.chunks.media.MediaCandidate
import io.github.gamesbyian.chunks.media.MediaCreatorRef
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.media.TransferMediaAssignment
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IdentifiedMediaNameSuggestionsTest {
    private fun names(c: MediaCandidate, state: MediaAssignmentState = MediaAssignmentState.AUTOMATIC) =
        identifiedMediaNameSuggestions(TransferMediaAssignment(MediaTransferKey("local|" + "a".repeat(40)), state, c)).map { it.name }
    private fun c(kind: MediaKind, title: String, year: Int? = null, provider: String = "TVmaze") =
        MediaCandidate(MediaMetadataCacheKey("p", "t", "1"), kind, title, year, attribution = MediaAttribution(provider, "x", null))

    @Test fun libraryStyleNamesLeadWithThePlainTitleAsAlternative() {
        assertEquals(listOf("Babylon 5 (1993) - S02E07 - Soul Mates", "Babylon 5 (1993)"),
            names(c(MediaKind.TV_EPISODE, "Babylon 5", 1993).copy(season = 2, episode = 7, episodeTitle = "Soul Mates")))
        assertEquals(listOf("Babylon 5 (1993) - S01E02", "Babylon 5 (1993)"),
            names(c(MediaKind.TV_EPISODE, "Babylon 5", 1993).copy(season = 1, episode = 2)))
        assertEquals(listOf("Babylon 5 (1993) - Season 3", "Babylon 5 (1993)"),
            names(c(MediaKind.TV_SEASON, "Babylon 5", 1993).copy(season = 3)))
        assertEquals(listOf("Radiohead - OK Computer (1997)", "OK Computer (1997)"), names(c(MediaKind.MUSIC_ALBUM, "OK Computer", 1997, "MusicBrainz")
            .copy(creators = listOf("Radiohead"), creatorRefs = listOf(MediaCreatorRef("musicbrainz:artist:a74b1b7f-71a5-4011-9441-d0b5e4122711", "Radiohead")))))
        assertEquals(listOf("Stephen King - Carrie (1974)", "Carrie (1974)"), names(c(MediaKind.BOOK, "Carrie", 1974, "Open Library")
            .copy(creatorRefs = listOf(MediaCreatorRef("openlibrary:author:OL2162284A", "Stephen King")))))
        assertEquals(listOf("Heat (1995)"), names(c(MediaKind.MOVIE, "Heat", 1995, "TMDB")))
        // A TV network "creator" never prefixes a show; unconfirmed identities offer nothing.
        assertEquals(listOf("Babylon 5"), names(c(MediaKind.TV_SERIES, "Babylon 5").copy(creators = listOf("TNT"))))
        assertTrue(names(c(MediaKind.MOVIE, "Heat", 1995), MediaAssignmentState.SUGGESTED).isEmpty())
        assertTrue("An adult identity never names a transfer", names(c(MediaKind.ADULT, "X", 2001)).isEmpty())
    }
}
