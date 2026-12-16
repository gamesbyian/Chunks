package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.artwork.ArtworkSelector
import io.github.gamesbyian.chunks.media.providers.TmdbProvider
import io.github.gamesbyian.chunks.media.providers.TvMazeProvider
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Find more images": provider image galleries (fixtures follow the documented TVmaze `/shows/:id/images`
 * and TMDB `/movie/:id/images` response shapes) and the gallery flag that keeps automatic selection stable.
 */
class MoreArtworkTest {
    private val show = MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_SERIES, "Babylon 5", 1993,
        artwork = listOf(ArtworkCandidate("tvmaze", "https://static.tvmaze.com/uploads/images/original_untouched/0/1000.jpg", ArtworkRole.POSTER)),
        attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null))

    @Test fun tvmazeGalleryKeepsPostersBannersAndBackgroundsFromItsOwnHostOnly() {
        val http = FakeMediaHttp().on("/shows/475/images", body = fixture("tvmaze-show-images-475.json"))
        val more = TvMazeProvider().moreArtwork(show, http)
        assertEquals(listOf("https://api.tvmaze.com/shows/475/images"), http.requests)
        assertEquals("Main image first, typography and unsafe URLs dropped",
            listOf("1000.jpg" to ArtworkRole.POSTER, "1001.jpg" to ArtworkRole.POSTER, "1002.jpg" to ArtworkRole.BANNER, "1003.jpg" to ArtworkRole.BANNER),
            more.map { it.url.substringAfterLast('/') to it.role })
        assertTrue(more.all { it.gallery && it.url.startsWith("https://static.tvmaze.com/") })
        assertEquals(1920 to 1080, more.last().width to more.last().height)
        // Another provider's or entity's record never asks TVmaze.
        assertTrue(TvMazeProvider().moreArtwork(show.copy(ref = MediaMetadataCacheKey("tvmaze", "show", "../1")), http).isEmpty())
        assertEquals(1, http.requests.size)
    }

    @Test fun tmdbGalleryUsesTheUserKeyAndRejectsUnsafePaths() {
        val movie = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "603"), MediaKind.MOVIE, "The Matrix", 1999,
            attribution = MediaAttribution("TMDB", "terms", null))
        val http = FakeMediaHttp().on("3/movie/603/images", body = fixture("tmdb-movie-images-603.json"))
        assertTrue(TmdbProvider { null }.moreArtwork(movie, http).isEmpty())
        assertTrue(http.requests.isEmpty())
        val more = TmdbProvider { "0123456789abcdef0123456789abcdef" }.moreArtwork(movie, http)
        assertTrue(http.requests.single().startsWith("https://api.themoviedb.org/3/movie/603/images?include_image_language=en,null&api_key="))
        assertEquals(listOf("https://image.tmdb.org/t/p/w500/aOIuZAjPaRIE6CMzbazvcHuHXDc.jpg", "https://image.tmdb.org/t/p/w500/f89U3ADr1oiB1s9GkdPOEpXUk5H.jpg",
            "https://image.tmdb.org/t/p/w780/icmmSD4vTTDKOq2vvdulafOGw93.jpg", "https://image.tmdb.org/t/p/w780/fNG7i7RqMErkcqhohV2a6cV1Ehy.jpg"),
            more.map { it.url })
        assertEquals(listOf("en", "en", "en", null), more.map { it.language })
        assertTrue(more.all { it.gallery })
    }

    @Test fun tmdbSeasonMatchOffersThatSeasonsPostersFirst() {
        val season = MediaCandidate(MediaMetadataCacheKey("tmdb", "tv", "3137"), MediaKind.TV_SEASON, "Babylon 5", 1993, season = 2,
            attribution = MediaAttribution("TMDB", "terms", null))
        val http = FakeMediaHttp().on("3/tv/3137/season/2/images", body = fixture("tmdb-tv-season-images.json"))
            .on("3/tv/3137/images", body = fixture("tmdb-movie-images-603.json"))
        val more = TmdbProvider { "0123456789abcdef0123456789abcdef" }.moreArtwork(season, http)
        assertEquals(listOf(2, 2), more.take(2).map { it.season })
        assertEquals("https://image.tmdb.org/t/p/w500/season2a.jpg", more.first().url)
        assertTrue(more.drop(2).all { it.season == null })
        assertEquals(2, http.requests.size)
    }

    @Test fun openLibraryOffersEditionCoversAndMusicBrainzReleaseFronts() {
        val book = MediaCandidate(MediaMetadataCacheKey("openlibrary", "work", "OL27448W"), MediaKind.BOOK, "The Lord of the Rings",
            attribution = MediaAttribution("Open Library", "CC0", null))
        val http = FakeMediaHttp().on("/works/OL27448W/editions.json", body = fixture("openlibrary-editions-OL27448W.json"))
            .on("/ws/2/release?release-group=", body = fixture("musicbrainz-releases-of-group.json"))
        assertEquals(listOf("https://covers.openlibrary.org/b/id/8406786-L.jpg?default=false", "https://covers.openlibrary.org/b/id/14627509-L.jpg?default=false"),
            io.github.gamesbyian.chunks.media.providers.OpenLibraryProvider().moreArtwork(book, http).map { it.url })
        val album = MediaCandidate(MediaMetadataCacheKey("musicbrainz", "release-group", "b1392450-e666-3926-a536-22c65f834433"), MediaKind.MUSIC_ALBUM,
            "OK Computer", attribution = MediaAttribution("MusicBrainz", "CC0", null))
        val covers = io.github.gamesbyian.chunks.media.providers.MusicBrainzProvider().moreArtwork(album, http)
        assertEquals("Only releases whose front cover the archive holds", listOf("https://coverartarchive.org/release/b84ee12a-09ef-421b-82de-0441a926375b/front-500"),
            covers.map { it.url })
        assertTrue(covers.all { it.role == ArtworkRole.SQUARE && it.gallery })
        assertEquals(listOf("https://openlibrary.org/works/OL27448W/editions.json?limit=50",
            "https://musicbrainz.org/ws/2/release?release-group=b1392450-e666-3926-a536-22c65f834433&fmt=json&limit=25"), http.requests)
    }

    @Test fun openLibraryWorkAddsItsDescriptionAndPlainSubjects() {
        val book = MediaCandidate(MediaMetadataCacheKey("openlibrary", "work", "OL81613W"), MediaKind.BOOK, "Carrie", 1974,
            attribution = MediaAttribution("Open Library", "CC0", null))
        val http = FakeMediaHttp().on("/works/OL81613W.json", body = fixture("openlibrary-work-OL81613W.json"))
        val q = (MediaQuerySanitizer.manual(MediaKind.BOOK, "Carrie") as MediaQueryDecision.Allowed).query
        val r = io.github.gamesbyian.chunks.media.providers.OpenLibraryProvider().refine(book, q, http)
        assertEquals("Carrie White is a lonely teenager with telekinetic powers.", r.overview)
        assertEquals(listOf("Fiction", "Telekinesis", "Horror tales"), r.genres)
        assertEquals(listOf("https://openlibrary.org/works/OL81613W.json"), http.requests)
    }

    @Test fun galleryImagesNeverOutrankTheMatchsOwnAndSurviveStorage() {
        val big = ArtworkCandidate("tvmaze", "https://static.tvmaze.com/a/big.jpg", ArtworkRole.POSTER, 2000, 3000, gallery = true)
        val withMore = show.copy(artwork = show.artwork + big)
        assertEquals(show.artwork.first(), ArtworkSelector.order(withMore.artwork, ArtworkRole.POSTER).first())
        val back = MediaCodec.candidate(MediaCodec.candidate(withMore))!!
        assertEquals(withMore.artwork, back.artwork)
    }
}
