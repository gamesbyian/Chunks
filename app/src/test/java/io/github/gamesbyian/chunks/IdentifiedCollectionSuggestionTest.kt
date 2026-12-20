package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.MediaAttribution
import io.github.gamesbyian.chunks.media.MediaCandidate
import io.github.gamesbyian.chunks.media.MediaCreatorRef
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IdentifiedCollectionSuggestionTest {
    private fun c(kind: MediaKind, title: String, refs: List<MediaCreatorRef> = emptyList(), provider: String = "TVmaze") =
        MediaCandidate(MediaMetadataCacheKey("p", "t", "1"), kind, title, creators = refs.map { it.name }, creatorRefs = refs,
            attribution = MediaAttribution(provider, "CC", null))

    @Test fun offlineSeriesAndAuthorStayDistinctFromConfirmedCredits() {
        val recognizer = io.github.gamesbyian.chunks.media.MediaRecognizer
        val show = recognizer.recognize("Babylon.5.S02E07.Soul.Mates.1080p.WEB-DL.mkv")
        assertEquals("Babylon 5", offlineCollectionChoice(show, emptyList())?.collection)
        assertEquals("BABYLON 5", offlineCollectionChoice(show, listOf("BABYLON 5"))?.collection)
        assertEquals("Frank Herbert", offlineCollectionChoice(recognizer.recognize("Frank Herbert - Dune (epub)"), emptyList())?.collection)
        val issue = recognizer.recognize("Saga 054 (2018) (Digital) (cbz)")
        assertNull(offlineCollectionChoice(issue, emptyList()))
        assertEquals("SAGA", offlineCollectionChoice(issue, listOf("SAGA"))?.collection)
        assertNull(offlineCollectionChoice(show.copy(kind = MediaKind.ADULT), listOf("Babylon 5")))
        assertNull(offlineCollectionChoice(show.copy(ambiguities = setOf("multi-work-pack")), emptyList()))
    }

    @Test fun confirmedIdentitySuggestsShowSeriesArtistOrAuthor() {
        assertEquals("Babylon 5", identifiedCollectionSuggestion(c(MediaKind.TV_EPISODE, "Babylon 5"))!!.collection)
        assertEquals("Confirmed identity: TV series from TVmaze.", identifiedCollectionSuggestion(c(MediaKind.TV_SEASON, "Babylon 5"))!!.evidence)
        assertEquals("One Piece", identifiedCollectionSuggestion(c(MediaKind.COMIC, "One Piece"))!!.collection)
        assertEquals("Radiohead", identifiedCollectionSuggestion(c(MediaKind.MUSIC_ALBUM, "OK Computer",
            listOf(MediaCreatorRef("musicbrainz:artist:a74b1b7f-71a5-4011-9441-d0b5e4122711", "Radiohead")), "MusicBrainz"))!!.collection)
        assertEquals("Stephen King", identifiedCollectionSuggestion(c(MediaKind.BOOK, "Carrie",
            listOf(MediaCreatorRef("openlibrary:author:OL2162284A", "Stephen King")), "Open Library"))!!.collection)
    }

    @Test fun nameOnlyCreatorsMoviesAndAbsentIdentitiesSuggestNothing() {
        assertNull(identifiedCollectionSuggestion(null))
        assertNull(identifiedCollectionSuggestion(c(MediaKind.MOVIE, "Heat")))
        val film = c(MediaKind.MOVIE, "Blade Runner", provider = "TMDB")
            .copy(franchise = MediaCreatorRef("tmdb:collection:422837", "Blade Runner Collection"))
        assertEquals("Blade Runner Collection", identifiedCollectionSuggestion(film)!!.collection)
        assertEquals("Confirmed identity: film series from TMDB.", identifiedCollectionSuggestion(film)!!.evidence)
        assertNull("A creator without a provider identity is not enough", identifiedCollectionSuggestion(
            c(MediaKind.BOOK, "Carrie").copy(creators = listOf("Stephen King"))))
    }

    @Test fun offersCoauthorsAndExistingGenresWithoutUnrelatedCollections() {
        val book = c(MediaKind.BOOK, "Good Omens", listOf(
            MediaCreatorRef("openlibrary:author:OL1A", "Terry Pratchett"),
            MediaCreatorRef("openlibrary:author:OL2A", "Neil Gaiman")
        ), "Open Library").copy(genres = listOf("fantasy", "Satire", "FANTASY"))
        val registered = listOf("Fantasy", "Unrelated")
        assertEquals(listOf("Terry Pratchett", "Neil Gaiman", "Fantasy"),
            confirmedCollectionChoices(book, registered).map { it.collection })
        assertEquals(emptyList<String>(), confirmedCollectionChoices(book.copy(kind = MediaKind.ADULT), registered).map { it.collection })
        assertNull(identifiedCollectionSuggestion(c(MediaKind.TV_SERIES, "a".repeat(81))))
    }

    @Test fun namedScreenCreditsPreserveRolesAndRegisteredSpellingWithoutPromotingTopics() {
        val film = c(MediaKind.MOVIE, "Film", listOf(
            MediaCreatorRef("wikidata:topic:Q23", "History"),
            MediaCreatorRef("wikidata:writer:Q13", "Person"),
            MediaCreatorRef("wikidata:cast:Q13", "Person"),
            MediaCreatorRef("wikidata:cast:Q15", "Guest"),
            MediaCreatorRef("wikidata:tmdb-cast:41", "Guest")
        ), "Wikidata").copy(ref = MediaMetadataCacheKey("wikidata", "movie", "Q12"))
        val choices = confirmedCollectionChoices(film, listOf("GUEST"))
        assertEquals(listOf("GUEST", "Person"), choices.map { it.collection })
        assertEquals("Confirmed writer, cast from Wikidata.", choices.last().evidence)
        assertEquals(emptyList<String>(), confirmedCollectionChoices(film.copy(kind = MediaKind.BOOK), emptyList()).map { it.collection })
        assertEquals("History", confirmedCollectionChoices(film, listOf("History")).last().collection)
    }

    @Test fun identitySuggestionLeadsAndDuplicatesCollapse() {
        val id = identifiedCollectionSuggestion(c(MediaKind.TV_EPISODE, "Babylon 5"))
        val all = collectionNameSuggestions("Babylon.5.S02E07.mkv", emptyList(), emptyList(), id)
        assertEquals("Babylon 5", all.first().collection)
        assertEquals(all.size, all.map { it.collection.lowercase() }.distinct().size)
    }
}
