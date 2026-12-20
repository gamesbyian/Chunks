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

    @Test fun aSeriesMatchedComicOrMagazineKeepsItsOwnIssueSoIssuesStayDistinct() {
        fun named(c: MediaCandidate, original: String) = identifiedMediaNameSuggestions(
            TransferMediaAssignment(MediaTransferKey("local|" + "a".repeat(40)), MediaAssignmentState.AUTOMATIC, c), original).map { it.name }
        val saga = c(MediaKind.COMIC, "Saga", 2012, "Wikidata")
        assertEquals(listOf("Saga (2012) v01", "Saga (2012)"), named(saga, "Saga v01 (2012) (Digital) (Zone-Empire)"))
        assertEquals(listOf("Daredevil (2019) #001", "Daredevil (2019)"),
            named(c(MediaKind.COMIC, "Daredevil", 2019, "Wikidata"), "Daredevil (2019) 001 (Digital) (Zone-Empire)"))
        // A magazine's match year is its founding; the issue keeps its own date or number.
        val economist = c(MediaKind.MAGAZINE, "The Economist", 1843, "Wikidata")
        assertEquals(listOf("The Economist - 13 January 2024", "The Economist (1843)"), named(economist, "The Economist - 13 January 2024.pdf"))
        assertEquals(listOf("Linux Format #310 (2024)", "Linux Format (2000)"),
            named(c(MediaKind.MAGAZINE, "Linux Format", 2000, "Wikidata"), "Linux Format Issue 310 2024"))
        // No issue in the name (or a whole run): the series name alone, as before.
        assertEquals(listOf("Saga (2012)"), named(saga, "Saga (Digital)"))
        assertEquals(listOf("Saga (2012)"), named(saga, "Saga Complete Collection (Digital)"))
        // A show-level match (anime by absolute number) keeps each transfer's own episode.
        val frieren = c(MediaKind.TV_SERIES, "Frieren: Beyond Journey's End", 2023, "AniList")
        assertEquals(listOf("Frieren: Beyond Journey's End (2023) - 05", "Frieren: Beyond Journey's End (2023)"),
            named(frieren, "[SubsPlease] Sousou no Frieren - 05 (1080p) [ABCD1234].mkv"))
        assertEquals(listOf("Frieren: Beyond Journey's End (2023) - S01E05", "Frieren: Beyond Journey's End (2023)"),
            named(frieren, "Frieren.S01E05.1080p.WEB.H264"))
        assertEquals(listOf("Frieren: Beyond Journey's End (2023)"), named(frieren, "Frieren Season 1-2 1080p"))
    }
}
