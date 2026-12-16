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

    @Test fun galleryImagesNeverOutrankTheMatchsOwnAndSurviveStorage() {
        val big = ArtworkCandidate("tvmaze", "https://static.tvmaze.com/a/big.jpg", ArtworkRole.POSTER, 2000, 3000, gallery = true)
        val withMore = show.copy(artwork = show.artwork + big)
        assertEquals(show.artwork.first(), ArtworkSelector.order(withMore.artwork, ArtworkRole.POSTER).first())
        val back = MediaCodec.candidate(MediaCodec.candidate(withMore))!!
        assertEquals(withMore.artwork, back.artwork)
    }
}
