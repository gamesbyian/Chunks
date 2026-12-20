package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.providers.AniListProvider
import io.github.gamesbyian.chunks.media.providers.TvMazeProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AniList GraphQL adapter on real responses recorded 2026-11-05. */
class AniListProviderTest {
    private val consent = MediaPrivacySettings(onlineLookupConsent = true)
    private val online = MediaNetworkState(true, false)
    private val clock = FakeClock()

    @Test fun parsesRealResponseWithAliasesCoversAndNoAdult() {
        val http = FakeMediaHttp().on("graphql.anilist.co", body = fixture("anilist-search-frieren.json"))
        val q = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Frieren") as MediaQueryDecision.Allowed).query
        val out = AniListProvider().search(q, http) as MediaProviderOutcome.Found
        val first = out.candidates.first()
        assertEquals("154587", first.ref.externalId); assertEquals("Frieren: Beyond Journey’s End", first.title)
        assertEquals("葬送のフリーレン", first.originalTitle); assertTrue("Sousou no Frieren" in first.aliases)
        assertTrue(first.artwork.single().url.startsWith("https://s4.anilist.co/"))
        assertTrue(http.postBodies.single().contains("isAdult:false") && http.postBodies.single().contains("\"s\":\"Frieren\""))
        val adult = """{"data":{"Page":{"media":[{"id":1,"isAdult":true,"title":{"romaji":"X"}}]}}}"""
        assertEquals(MediaProviderOutcome.NotFound, AniListProvider().search(q, FakeMediaHttp().on("graphql", body = adult)))
        assertEquals(MediaProviderOutcome.NotFound, AniListProvider().search(q, FakeMediaHttp().on("graphql", body = fixture("anilist-search-nomatch.json"))))
    }

    @Test fun genresSummaryBannerStudioAndWritingStaffFromTheSameRequest() {
        val body = """{"data":{"Page":{"media":[{"id":16498,"idMal":16498,"isAdult":false,
            "title":{"romaji":"Shingeki no Kyojin","english":"Attack on Titan","native":"進撃の巨人"},"startDate":{"year":2013},"format":"TV",
            "coverImage":{"large":"https://s4.anilist.co/file/anilistcdn/media/anime/cover/medium/bx16498.jpg"},
            "bannerImage":"https://s4.anilist.co/file/anilistcdn/media/anime/banner/16498.jpg",
            "genres":["Action","Drama","Fantasy"],"description":"Several hundred years ago, humans were nearly <i>exterminated</i>.<br>",
            "studios":{"nodes":[{"id":858,"name":"Wit Studio"}]},
            "staff":{"edges":[{"role":"Original Creator","node":{"id":101911,"name":{"full":"Hajime Isayama"}}},
              {"role":"Director","node":{"id":96780,"name":{"full":"Tetsurou Araki"}}},
              {"role":"Series Composition","node":{"id":100143,"name":{"full":"Yasuko Kobayashi"}}}]}}]}}}"""
        val q = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Attack on Titan") as MediaQueryDecision.Allowed).query
        val c = (AniListProvider().search(q, FakeMediaHttp().on("graphql", body = body)) as MediaProviderOutcome.Found).candidates.single()
        assertEquals(listOf("Action", "Drama", "Fantasy"), c.genres)
        assertEquals("Several hundred years ago, humans were nearly exterminated.", c.overview)
        assertEquals(listOf("Wit Studio"), c.creators)
        assertEquals(ArtworkRole.BANNER, c.artwork.single { it.url.contains("/banner/") }.role)
        assertEquals(listOf("anilist:writer:101911", "anilist:writer:100143"), c.creatorRefs.map { it.id })
        // Series-level writers stay "Written by" even on an episode identity.
        assertEquals(listOf("Written by: Hajime Isayama, Yasuko Kobayashi", "Genres: Action, Drama, Fantasy"),
            io.github.gamesbyian.chunks.media.ui.matchFactLines(c.copy(kind = MediaKind.TV_EPISODE, season = 1, episode = 1)))
        // Without genres in the response, the format remains the fallback.
        assertEquals(listOf("TV"), (AniListProvider().search(q, FakeMediaHttp().on("graphql", body = body.replace(
            "\"genres\":[\"Action\",\"Drama\",\"Fantasy\"],", ""))) as MediaProviderOutcome.Found).candidates.single().genres)
    }

    @Test fun animeRelatesToItsSourceMangaAndOtherAdaptationsOfIt() {
        val http = FakeMediaHttp().on("graphql.anilist.co", body = fixture("anilist-search-frieren.json"))
        val q = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Frieren") as MediaQueryDecision.Allowed).query
        val found = (AniListProvider().search(q, http) as MediaProviderOutcome.Found).candidates
        val first = found.single { it.ref.externalId == "154587" }
        val third = found.single { it.ref.externalId == "209939" }
        assertTrue(first.crossReferences.contains(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("anilist", "source-manga", "118586")))
        // An entry without a SOURCE manga states none.
        assertTrue(found.single { it.ref.externalId == "182255" }.crossReferences.none { it.entityType == "source-manga" })

        val manga = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("wikidata", "item", "Q98475617"), MediaKind.COMIC,
            "Frieren: Beyond Journey's End", 2020, attribution = MediaAttribution("Wikidata", "CC0", null),
            crossReferences = listOf(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("anilist", "manga", "118586")))
        val other = manga.copy(ref = io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("wikidata", "item", "Q1"),
            crossReferences = listOf(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("anilist", "manga", "1")))
        fun key(c: Char) = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), c.toString().repeat(40))
        val index = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            key('a') to TransferMediaAssignment(MediaTransferKey.of(key('a')), MediaAssignmentState.AUTOMATIC, first),
            key('b') to TransferMediaAssignment(MediaTransferKey.of(key('b')), MediaAssignmentState.AUTOMATIC, third),
            key('c') to TransferMediaAssignment(MediaTransferKey.of(key('c')), MediaAssignmentState.AUTOMATIC, manga),
            key('d') to TransferMediaAssignment(MediaTransferKey.of(key('d')), MediaAssignmentState.AUTOMATIC, other))))
        val related = index.similar(key('c'), setOf(key('a'), key('b'), key('c'), key('d')))
        assertEquals(setOf(key('a'), key('b')), related.map { it.key }.toSet())
        assertTrue(related.all { it.strongestRelation == io.github.gamesbyian.chunks.model.MediaRelationKind.ADAPTATION })
    }

    @Test fun prefixOnlyTitlesAndSeasonEntriesStaySuggested() {
        val http = FakeMediaHttp().on("graphql.anilist.co", body = fixture("anilist-search-frieren.json"))
        val q = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Frieren") as MediaQueryDecision.Allowed).query
        val m = MediaCandidateMatcher.match(q, (AniListProvider().search(q, http) as MediaProviderOutcome.Found).candidates)
        assertTrue(m is MediaMatchDecision.Ambiguous)
        // The exact romaji title is a confident match for the first season only.
        val exact = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Sousou no Frieren", 2023) as MediaQueryDecision.Allowed).query
        val e = MediaCandidateMatcher.match(exact, (AniListProvider().search(exact, http) as MediaProviderOutcome.Found).candidates)
        assertEquals("154587", (e as MediaMatchDecision.Confident).best.candidate.ref.externalId)
    }

    @Test fun offByDefaultAndOnlyForAnimeEvidenceOrManualSearch() {
        val http = FakeMediaHttp().on("graphql.anilist.co", body = fixture("anilist-search-frieren.json"))
        val s = MediaEnrichmentService(listOf(AniListProvider()), http, InMemoryMediaQueryCache(), { clock.now }, clock::sleep)
        val anime = MediaRecognizer.recognize("[SubsPlease] Sousou no Frieren - 12 (1080p) [ABCD1234].mkv")
        assertEquals(MediaLookupStatus.NO_PROVIDER, s.lookup(anime, consent, online).status)
        assertTrue(http.requests.isEmpty())
        val on = consent.copy(enabledProviders = setOf("anilist"))
        assertTrue((MediaQuerySanitizer.fromRecognition(anime) as MediaQueryDecision.Allowed).query.animeHint)
        assertEquals(MediaLookupStatus.MATCHED, s.lookup(anime, on, online).status)
        // A western show name without anime evidence never goes to AniList.
        val western = MediaRecognizer.recognize("Babylon.5.S02E07.mkv")
        assertFalse((MediaQuerySanitizer.fromRecognition(western) as MediaQueryDecision.Allowed).query.animeHint)
        assertEquals(MediaLookupStatus.NO_PROVIDER, s.lookup(western, on, online).status)
        assertEquals(1, http.requests.size)
        assertTrue(on.providerOn(AniListProvider().info)); assertFalse(consent.providerOn(AniListProvider().info))
        assertTrue(consent.providerOn(TvMazeProvider().info))
    }
}
