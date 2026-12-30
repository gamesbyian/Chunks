package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.providers.MusicBrainzProvider
import io.github.gamesbyian.chunks.media.providers.OpenLibraryProvider
import io.github.gamesbyian.chunks.media.providers.TmdbProvider
import io.github.gamesbyian.chunks.media.providers.TvMazeProvider
import io.github.gamesbyian.chunks.model.MediaLookupOrigin
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.MediaMetadataCacheReceipt
import io.github.gamesbyian.chunks.model.MediaMetadataReceiptState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class MediaEnrichmentServiceTest {
    private val consent = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
    private val online = MediaNetworkState(online = true, metered = false)
    private val clock = FakeClock()

    private fun service(http: MediaHttp, vararg providers: MediaMetadataProvider, cache: MediaQueryCache = InMemoryMediaQueryCache()) =
        MediaEnrichmentService(providers.toList(), http, cache, { clock.now }, clock::sleep)

    private fun rec(name: String) = MediaRecognizer.recognize(name)

    @Test fun movieAlternativesKeepSubtitlesYearsAndDistinguishingNumerals() {
        fun query(name: String) = (MediaQuerySanitizer.fromRecognition(rec(name)) as MediaQueryDecision.Allowed).query
        val original = query("Star Trek 8 - First Contact 1996 m1080p")
        val alternate = requireNotNull(MediaQuerySanitizer.movieAlternative(original))
        assertEquals("Star Trek First Contact", alternate.title)
        assertEquals(1996, alternate.year)
        assertNull(MediaQuerySanitizer.movieAlternative(query("Rocky III 1982 m1080p")))
        assertNull(MediaQuerySanitizer.movieAlternative(query("1984 1984 m1080p")))
        assertNull(MediaQuerySanitizer.movieAlternative(query("Ocean's 8 2018 m1080p")))
    }

    @Test fun exactFallbackDiscardsNonexactTitleBeforeDeduplicatingProviderReferences() {
        val original = (MediaQuerySanitizer.fromRecognition(rec("Star Trek 8 - First Contact 1996 m1080p"))
            as MediaQueryDecision.Allowed).query
        val fallback = requireNotNull(MediaQuerySanitizer.movieAlternative(original))
        val exact = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "1996"), MediaKind.MOVIE,
            "Star Trek: First Contact", 1996, attribution = MediaAttribution("TMDB", "test", null))
        val candidates = listOf(exact.copy(title = "Star Trek: Generations"), exact,
            exact.copy(ref = MediaMetadataCacheKey("tmdb", "movie", "1997"), year = 1997))

        val result = MediaCandidateMatcher.match(fallback, candidates, exactTitleOnly = true)
            as MediaMatchDecision.Confident
        assertEquals(exact, result.best.candidate)
        assertEquals(listOf(true, false), result.ranked.map { it.eligible })
    }

    @Test fun artworkPickerHonorsAStoredProviderRetryDeadlineAfterRecreation() {
        val query = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Babylon 5") as MediaQueryDecision.Allowed).query
        val key = MediaQueryKeys.of("tvmaze", query)
        val cache = InMemoryMediaQueryCache()
        val retry = clock.now + 60_000
        cache.put(CachedLookup(MediaMetadataCacheReceipt(key, 1, MediaEnrichmentService.SCHEMA_VERSION,
            clock.now, retry, MediaMetadataReceiptState.RATE_LIMITED, retry), emptyList()))
        val http = FakeMediaHttp()
        val service = service(http, TvMazeProvider(), cache = cache)
        val result = service.artworkFrom("tvmaze", null, query, consent, online) { true }

        assertEquals("is busy", result.problem)
        assertTrue(result.images.isEmpty())
        val offline = service.artworkFrom("tvmaze", null, query, consent, online.copy(online = false)) { true }
        assertEquals("is offline", offline.problem)
        val revoked = service.artworkFrom("tvmaze", null, query, consent, online) { false }
        assertEquals("needs online lookup", revoked.problem)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun twoProviderReceiptsArePersistedOnceAndAConcurrentPurgeDiscardsTheBatch() {
        val cache = object : InMemoryMediaQueryCache() {
            var saves = 0
            override fun persist() { saves++ }
        }
        val wire = FakeMediaHttp()
            .on("api.tvmaze.com/search", body = "[]")
            .on("api.themoviedb.org/3/search/tv", body = """{"results":[]}""")
        val query = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Babylon 5") as MediaQueryDecision.Allowed).query
        val ordinary = service(wire, TvMazeProvider(), TmdbProvider { "0123456789abcdef0123456789abcdef" }, cache = cache)
        assertEquals(MediaLookupStatus.NOT_FOUND, ordinary.lookup(query, consent, online).status)
        assertEquals(2, wire.requests.size)
        assertEquals(2, cache.size)
        assertEquals(1, cache.saves)

        ordinary.clearLookupHistory()
        lateinit var clearingService: MediaEnrichmentService
        val clearingWire = object : MediaHttp by wire {
            override fun get(url: String, hosts: MediaHostPolicy, headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                if (url.contains("api.themoviedb.org")) {
                    CompletableFuture.runAsync { clearingService.clearLookupHistory() }.get(5, TimeUnit.SECONDS)
                }
                return wire.get(url, hosts, headers, maxBytes)
            }
        }
        clearingService = service(clearingWire, TvMazeProvider(), TmdbProvider { "0123456789abcdef0123456789abcdef" }, cache = cache)
        assertEquals(MediaLookupStatus.NOT_FOUND, clearingService.lookup(query, consent, online).status)
        assertEquals(0, cache.size)
        assertEquals(3, cache.saves)
    }

    @Test fun automaticRefinementStopsAndSharesTheProviderRetryDeadline() {
        val wire = FakeMediaHttp()
            .on("/shows/7/cast", status = 429, headers = mapOf("Retry-After" to "120"))
            .on("/shows/7/episodebynumber", body = """{"name":"A test episode"}""")
        val s = service(wire, TvMazeProvider())
        val query = (MediaQuerySanitizer.fromRecognition(rec("Babylon.5.S02E07.mkv")) as MediaQueryDecision.Allowed).query
        val candidate = MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", "7"), MediaKind.TV_SERIES,
            "Babylon 5", 1994, attribution = MediaAttribution("TVmaze", "test", null))

        assertEquals(candidate, s.complete(candidate, query, consent, online))
        assertFalse(s.refreshDetails(candidate, query, consent, online).answered)
        clock.sleep(119_000)
        assertEquals(MediaLookupStatus.PROVIDER_COOLDOWN, s.lookup(query, consent, online).status)
        assertEquals(1, wire.requests.size)
    }

    @Test fun resettingAProviderDoesNotWaitForOrInheritAnInFlightKeyRefusal() {
        val query = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "Galaxy Quest", 1999) as MediaQueryDecision.Allowed).query
        lateinit var s: MediaEnrichmentService
        var requests = 0
        val wire = object : MediaHttp {
            override fun get(url: String, hosts: MediaHostPolicy, headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                when (++requests) {
                    1 -> {
                        CompletableFuture.runAsync { s.resetProviderPause("tmdb") }.get(5, TimeUnit.SECONDS)
                        return MediaHttpResponse(401, emptyMap(), byteArrayOf(), url)
                    }
                    2 -> return MediaHttpResponse(200, emptyMap(), """{"results":[]}""".toByteArray(), url)
                    else -> error("Unexpected request")
                }
            }
        }
        s = service(wire, TmdbProvider { "0123456789abcdef0123456789abcdef" })
        s.lookup(query, consent, online)
        assertEquals(MediaLookupStatus.NOT_FOUND, s.lookup(query, consent, online).status)
        assertEquals(2, requests)
    }

    @Test fun explicitlyDisabledOnlineLookupNeverSendsRequests() {
        val http = FakeMediaHttp()
        val r = service(http, TvMazeProvider()).lookup(rec("Babylon.5.S02E07.mkv"),
            MediaPrivacySettings(onlineLookupConsent = false), online)
        assertEquals(MediaLookupStatus.BLOCKED_CONSENT, r.status); assertTrue(http.requests.isEmpty())
    }

    @Test fun onlineLookupIsEnabledByDefaultWithoutEnablingMobileData() {
        val settings = MediaPrivacySettings()
        assertTrue(settings.onlineLookupConsent)
        assertTrue(settings.automaticLookup)
        assertTrue(settings.showArtwork)
        assertTrue(settings.downloadArtwork)
        assertEquals(false, settings.artworkOnMeteredNetwork)
    }

    @Test fun backgroundLookupNeedsAutomaticOptInAndUnmeteredNetwork() {
        val http = FakeMediaHttp()
        val s = service(http, TvMazeProvider())
        val bg = MediaLookupOrigin.CONSENTED_BACKGROUND_ENRICHMENT
        assertEquals(MediaLookupStatus.BLOCKED_CONSENT, s.lookup(rec("Babylon.5.S02E07.mkv"), consent, online, bg).status)
        assertEquals(MediaLookupStatus.BLOCKED_CONSENT, s.lookup(rec("Babylon.5.S02E07.mkv"), consent.copy(automaticLookup = true),
            MediaNetworkState(true, metered = true), bg).status)
        assertTrue(http.requests.isEmpty())
    }

    /** Invariant control `media-background-lookup-in-power-saver`. */
    @Test fun backgroundLookupIsPausedInPowerSaverEvenOnAnUnmeteredNetwork() {
        val http = FakeMediaHttp()
        val s = service(http, TvMazeProvider())
        val result = s.lookup(rec("Babylon.5.S02E07.mkv"), consent.copy(automaticLookup = true),
            MediaNetworkState(online = true, metered = false, powerSaver = true),
            MediaLookupOrigin.CONSENTED_BACKGROUND_ENRICHMENT)
        assertEquals(MediaLookupStatus.BLOCKED_CONSENT, result.status)
        assertEquals("Automatic identification is paused in power saver mode", result.message)
        assertTrue("no provider was contacted", http.requests.isEmpty())
    }

    @Test fun globallyDisabledArtworkNeverStartsAutomaticProviderRequests() {
        val http = FakeMediaHttp().on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
        val s = service(http, TvMazeProvider())
        val enabled = consent.copy(automaticLookup = true)
        val origin = MediaLookupOrigin.CONSENTED_BACKGROUND_ENRICHMENT
        val recognition = rec("Babylon.5.S02E07.mkv")
        val hidden = s.lookup(recognition, enabled.copy(showArtwork = false), online, origin)
        val noDownloads = s.lookup(recognition, enabled.copy(downloadArtwork = false), online, origin)
        assertEquals(MediaLookupStatus.BLOCKED_CONSENT, hidden.status)
        assertEquals(MediaLookupStatus.BLOCKED_CONSENT, noDownloads.status)
        assertTrue(hidden.message.contains("switched off"))
        assertTrue(http.requests.isEmpty())
    }

    @Test fun babylon5EpisodeDisambiguatedByEpisodeExistence() {
        val http = FakeMediaHttp().on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
            .on("/shows/475/episodebynumber?season=2&number=7", body = fixture("tvmaze-episode-475-s02e07.json"))
            .on("/shows/57926/episodebynumber", status = 404)
        val r = service(http, TvMazeProvider()).lookup(rec("Babylon.5.S02E07.Soul.Mates.1080p.mkv"), consent, online)
        assertEquals(MediaLookupStatus.MATCHED, r.status)
        assertEquals("475", r.match!!.ref.externalId); assertEquals("Soul Mates", r.match!!.episodeTitle)
        // Polite pacing between consecutive TVmaze calls.
        assertTrue(clock.sleeps.all { it <= 600 })
        // Nothing but the sanitized title, season and episode left the device.
        assertTrue(http.requests.none { it.contains("1080p") || it.contains("Soul") || it.contains("mkv") })
    }

    @Test fun tvEpisodeWritersBecomeEpisodeOnlyWriterCredits() {
        val http = FakeMediaHttp().on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
            .on("/shows/475/episodebynumber?season=2&number=7", body = fixture("tvmaze-episode-475-s02e07.json"))
            .on("/episodes/43454/guestcrew", body = fixture("tvmaze-guestcrew-43454.json"))
            .on("/shows/475/cast", body = fixture("tvmaze-cast-475.json"))
            .on("/shows/57926/episodebynumber", status = 404)
        val m = service(http, TvMazeProvider()).lookup(rec("Babylon.5.S02E07.Soul.Mates.1080p.mkv"), consent, online).match!!
        // Writer and director plus billed cast (not self appearances).
        assertEquals(listOf("tvmaze:person:73284", "tvmaze:director:99001", "tvmaze:cast:25300", "tvmaze:cast:25301"), m.creatorRefs.map { it.id })
        val uk = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), "a".repeat(40))
        val member = MediaRelationBridge.members(uk, TransferMediaAssignment(MediaTransferKey.of(uk), MediaAssignmentState.AUTOMATIC, m)).members.single()
        assertEquals(mapOf("tvmaze:person:73284" to io.github.gamesbyian.chunks.model.MediaCreditRole.WRITER,
            "tvmaze:director:99001" to io.github.gamesbyian.chunks.model.MediaCreditRole.DIRECTOR,
            "tvmaze:cast:25300" to io.github.gamesbyian.chunks.model.MediaCreditRole.ACTOR,
            "tvmaze:cast:25301" to io.github.gamesbyian.chunks.model.MediaCreditRole.ACTOR), member.credits.associate { it.personId to it.role })
        assertEquals(m, MediaCodec.candidate(MediaCodec.candidate(m)))
    }

    @Test fun theOfficeWithoutYearNeedsReviewAndWithYearIsAutomatic() {
        val http = FakeMediaHttp().on("/search/shows", body = fixture("tvmaze-search-the-office.json"))
        val s = service(http, TvMazeProvider())
        val ambiguous = s.lookup(rec("The.Office.S03.720p.WEB-DL"), consent, online)
        assertEquals(MediaLookupStatus.NEEDS_REVIEW, ambiguous.status); assertNull(ambiguous.match)
        assertTrue(ambiguous.alternates.map { it.ref.externalId }.containsAll(listOf("526", "1292")))
        val uk = s.lookup(rec("The.Office.2001.S01.DVDRip"), consent, online)
        assertEquals(MediaLookupStatus.MATCHED, uk.status); assertEquals("1292", uk.match!!.ref.externalId)
    }

    @Test fun laterSingletonProviderCannotSilentlyResolveEarlierSameTitleAmbiguity() {
        val http = FakeMediaHttp()
            .on("api.tvmaze.com/search", body = fixture("tvmaze-search-the-office.json"))
            .on("api.themoviedb.org/3/search/tv", body = """
                {"results":[{"id":2316,"name":"The Office",
                    "first_air_date":"2005-03-24","poster_path":"/usoffice.jpg"}]}
            """.trimIndent())
        val r = service(http, TvMazeProvider(),
            TmdbProvider { "0123456789abcdef0123456789abcdef" })
            .lookup(rec("The.Office.S03.720p.WEB-DL"), consent, online)
        assertEquals(MediaLookupStatus.NEEDS_REVIEW, r.status)
        assertNull("One later provider cannot confirm which same-title series was requested", r.match)
        assertTrue(r.alternates.any { it.ref.provider == "tmdb" })
        assertTrue(r.alternates.mapNotNull { it.year }.containsAll(listOf(2001, 2005)))
        assertTrue(http.requests.any { it.contains("api.themoviedb.org") })
    }

    @Test fun missThenNextProviderAndArtworkCompletedByLaterProvider() {
        // A: TVmaze record without image; B: TMDB with poster. Metadata from A, artwork from B.
        val tvmaze = """[{"score":1,"show":{"id":9,"name":"Quiet Show","premiered":"2010-01-01","weight":80,"image":null}}]"""
        val tmdb = """{"results":[{"id":77,"name":"Quiet Show","first_air_date":"2010-03-01","poster_path":"/p.jpg"}]}"""
        val http = FakeMediaHttp().on("api.tvmaze.com/search", body = tvmaze).on("api.themoviedb.org/3/search/tv", body = tmdb)
        val r = service(http, TvMazeProvider(), TmdbProvider { "0123456789abcdef0123456789abcdef" })
            .lookup(rec("Quiet.Show.S01.1080p"), consent, online)
        assertEquals(MediaLookupStatus.MATCHED, r.status)
        assertEquals(MediaMetadataCacheKey("tvmaze", "show", "9"), r.match!!.ref)
        assertEquals("tmdb", r.match!!.artwork.single().provider)
    }

    @Test fun undatedSameTitleTvAcrossProvidersCannotBorrowAnotherSeriesPoster() {
        // Provider A verifies its own TV show but publishes no premiered year or art.
        // Provider B also offers an identically named record with an enticing
        // poster but no year. There is no cross-provider ID bridge or date proof.
        val a = """[{"score":1,"show":{"id":9,"name":"Quiet Show",
            "premiered":null,"weight":80,"image":null}}]"""
        val b = """{"results":[{"id":77,"name":"Quiet Show",
            "first_air_date":null,"poster_path":"/unrelated-series.jpg"}]}"""
        val http = FakeMediaHttp().on("api.tvmaze.com/search", body = a)
            .on("api.themoviedb.org/3/search/tv", body = b)
        val result = service(http, TvMazeProvider(),
            TmdbProvider { "0123456789abcdef0123456789abcdef" })
            .lookup(rec("Quiet.Show.S01.1080p"), consent, online)
        assertEquals(MediaLookupStatus.MATCHED, result.status)
        assertEquals(MediaMetadataCacheKey("tvmaze", "show", "9"), result.match!!.ref)
        assertNull(result.match!!.year)
        // Confirm the alternate genuinely offered valid art before refusing it.
        val query = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Quiet Show")
            as MediaQueryDecision.Allowed).query
        val other = TmdbProvider { "0123456789abcdef0123456789abcdef" }
            .search(query, http) as MediaProviderOutcome.Found
        assertTrue(other.candidates.single().artwork.isNotEmpty())
        assertTrue("Same title with no year on either side is insufficient for cross-provider TV artwork",
            result.match!!.artwork.isEmpty())
        assertTrue(http.requests.none { it.contains("1080p") || it.contains(".mkv") })
    }

    @Test fun oneUnknownTvPremiereYearCannotBorrowKnownYearDifferentProviderPoster() {
        val a = """[{"score":1,"show":{"id":9,"name":"Quiet Show",
            "premiered":null,"weight":80,"image":null}}]"""
        val b = """{"results":[{"id":77,"name":"Quiet Show",
            "first_air_date":"2011-03-01","poster_path":"/other-show.jpg"}]}"""
        val http = FakeMediaHttp().on("api.tvmaze.com/search", body = a)
            .on("api.themoviedb.org/3/search/tv", body = b)
        val result = service(http, TvMazeProvider(),
            TmdbProvider { "0123456789abcdef0123456789abcdef" })
            .lookup(rec("Quiet.Show.S01.1080p"), consent, online)
        assertEquals(MediaLookupStatus.MATCHED, result.status)
        assertEquals("tvmaze", result.match!!.ref.provider)
        assertNull(result.match!!.year)
        assertTrue("A known year only on the donating provider is insufficient",
            result.match!!.artwork.isEmpty())
    }

    @Test fun exactMovieYearCannotAutoConfirmAdjacentOrUndatedProviderRecord() {
        val requested = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "Hackers", year = 1995)
            as MediaQueryDecision.Allowed).query
        fun candidate(year: Int?) = MediaCandidate(
            MediaMetadataCacheKey("tmdb", "movie", "10428"), MediaKind.MOVIE,
            "Hackers", year, attribution = MediaAttribution("TMDB", "test", null))
        assertTrue(MediaCandidateMatcher.match(requested, listOf(candidate(1996))) is MediaMatchDecision.NoMatch)
        assertTrue(MediaCandidateMatcher.match(requested, listOf(candidate(null))) is MediaMatchDecision.NoMatch)
        val exact = MediaCandidateMatcher.match(requested, listOf(candidate(1995)))
        assertTrue(exact is MediaMatchDecision.Confident)
    }

    @Test fun reusedMovieTitleCanNeverBorrowWrongYearPosterAcrossProviders() {
        val wiki = """{"search":[{"id":"Q123","label":"The Thing","description":"1982 film by John Carpenter"}]}"""
        val tmdb = """{"results":[{"id":456,"title":"The Thing","release_date":"2011-10-14",
            "poster_path":"/wrongremake.jpg","popularity":90.0}]}"""
        val http = FakeMediaHttp()
            .on("www.wikidata.org", body = wiki)
            .on("api.themoviedb.org/3/search/movie", body = tmdb)
        // The caller does not know the year, so each provider's own same-title record
        // is independently confident. A second confident record must not donate
        // the 2011 remake's art to the 1982 identity.
        val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "The Thing") as MediaQueryDecision.Allowed).query
        val result = service(http,
            io.github.gamesbyian.chunks.media.providers.WikidataProvider(),
            TmdbProvider { "0123456789abcdef0123456789abcdef" }).lookup(q, consent, online)
        assertEquals(MediaLookupStatus.MATCHED, result.status)
        assertEquals("wikidata", result.match!!.ref.provider)
        assertEquals(1982, result.match!!.year)
        // Ensure a real, parseable 2011 TMDB poster was offered before asserting its rejection.
        val candidate = TmdbProvider { "0123456789abcdef0123456789abcdef" }
            .search(q, http) as MediaProviderOutcome.Found
        assertEquals(2011, candidate.candidates.single().year)
        assertTrue(candidate.candidates.single().artwork.isNotEmpty())
        assertTrue("2011 remake artwork cannot be used for the 1982 film", result.match!!.artwork.isEmpty())
    }

    @Test fun exactYearMovieCanBorrowArtworkWithoutReplacingVerifiedIdentity() {
        val wiki = """{"search":[{"id":"Q123","label":"The Thing","description":"1982 film by John Carpenter"}]}"""
        val tmdb = """{"results":[{"id":123,"title":"The Thing","release_date":"1982-06-25",
            "poster_path":"/correctposter.jpg","popularity":90.0}]}"""
        val http = FakeMediaHttp()
            .on("www.wikidata.org", body = wiki)
            .on("api.themoviedb.org/3/search/movie", body = tmdb)
        val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "The Thing") as MediaQueryDecision.Allowed).query
        val result = service(http,
            io.github.gamesbyian.chunks.media.providers.WikidataProvider(),
            TmdbProvider { "0123456789abcdef0123456789abcdef" }).lookup(q, consent, online)
        assertEquals(MediaLookupStatus.MATCHED, result.status)
        assertEquals("wikidata", result.match!!.ref.provider)
        assertEquals(1982, result.match!!.year)
        assertEquals("tmdb", result.match!!.artwork.single().provider)
        assertTrue(result.match!!.artwork.single().url.endsWith("correctposter.jpg"))
    }

    @Test fun tmdbMovieMatchGainsBilledCastAndWritersForSimilarTransfers() {
        val tmdb = """{"results":[{"id":78,"title":"Blade Runner","release_date":"1982-06-25","popularity":50.0}]}"""
        val credits = """{"id":78,"imdb_id":"tt0083658","belongs_to_collection":{"id":422837,"name":"Blade Runner Collection"},"credits":{"cast":[
            {"id":3,"name":"Harrison Ford","order":0},{"id":585,"name":"Rutger Hauer","order":1},
            {"id":9,"name":"Extra","order":40}],
            "crew":[{"id":578,"name":"Ridley Scott","department":"Directing","job":"Director"},
            {"id":12345,"name":"Vangelis","department":"Sound","job":"Original Music Composer"},
            {"id":12346,"name":"Other","department":"Sound","job":"Music Supervisor"},
            {"id":5,"name":"Hampton Fancher","department":"Writing","job":"Screenplay"},
            {"id":6,"name":"Philip K. Dick","department":"Writing","job":"Novel"},
            {"id":5,"name":"Hampton Fancher","department":"Writing","job":"Writer"}]}}"""
        val http = FakeMediaHttp()
            .on("api.themoviedb.org/3/search/movie", body = tmdb)
            .on("api.themoviedb.org/3/movie/78?append_to_response=credits", body = credits)
        val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "Blade Runner", year = 1982) as MediaQueryDecision.Allowed).query
        val m = service(http, TmdbProvider { "0123456789abcdef0123456789abcdef" }).lookup(q, consent, online).match!!
        assertTrue(http.requests.any { it.startsWith("https://api.themoviedb.org/3/movie/78?append_to_response=credits&api_key=") })
        assertEquals(listOf("tmdb:writer:5", "tmdb:writer:6", "tmdb:director:578", "tmdb:composer:12345", "tmdb:cast:3", "tmdb:cast:585", "tmdb:cast:9"),
            m.creatorRefs.map { it.id })
        val uk = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), "b".repeat(40))
        val member = MediaRelationBridge.members(uk, TransferMediaAssignment(MediaTransferKey.of(uk), MediaAssignmentState.AUTOMATIC, m)).members.single()
        assertEquals(io.github.gamesbyian.chunks.model.MediaCreditRole.ACTOR, member.credits.single { it.personId == "tmdb:cast:3" }.role)
        assertEquals(io.github.gamesbyian.chunks.model.MediaCreditRole.WRITER, member.credits.single { it.personId == "tmdb:writer:6" }.role)
        assertEquals(io.github.gamesbyian.chunks.model.MediaCreditRole.DIRECTOR, member.credits.single { it.personId == "tmdb:director:578" }.role)
        assertTrue("Original score by Vangelis" in io.github.gamesbyian.chunks.media.ui.matchFactLines(m))
        assertEquals(MediaCreatorRef("tmdb:collection:422837", "Blade Runner Collection"), m.franchise)
        assertEquals("tmdb:collection:422837", member.seriesId)
        assertEquals(setOf("imdb:title:tt0083658"), member.equivalentIds)
        assertEquals(m, MediaCodec.candidate(MediaCodec.candidate(m)))
        // A failed credits request leaves the match itself intact.
        val down = FakeMediaHttp().on("api.themoviedb.org/3/search/movie", body = tmdb).on("/movie/78?", status = 500)
        val plain = service(down, TmdbProvider { "0123456789abcdef0123456789abcdef" }).lookup(q, consent, online)
        assertEquals("78", plain.match!!.ref.externalId); assertTrue(plain.match!!.creatorRefs.isEmpty())
        assertNull(plain.match!!.franchise)
    }

    @Test fun tmdbTvMatchGainsEpisodeSeasonPosterAndCreditsOnlyForThatExactPlace() {
        val key = "0123456789abcdef0123456789abcdef"
        val search = """{"results":[{"id":95396,"name":"Severance","first_air_date":"2022-02-17","poster_path":"/show.jpg","backdrop_path":"/back.jpg"}]}"""
        val ep = """{"id":1,"name":"Half Loop","season_number":1,"episode_number":2,"overview":"Mark is invited.",
            "still_path":"/still.jpg","crew":[{"id":77,"name":"Dan Erickson","department":"Writing","job":"Writer"},
            {"id":78,"name":"Ben Stiller","department":"Directing","job":"Director"}]}"""
        val credits = """{"credits":{"cast":[{"id":5,"name":"Adam Scott","order":0},{"id":6,"name":"Britt Lower","order":1}]},
            "external_ids":{"imdb_id":"tt11280740","tvdb_id":371980}}"""
        val http = FakeMediaHttp().on("search/tv", body = search)
            .on("/tv/95396/season/1/episode/2", body = ep).on("/tv/95396?append_to_response=credits,external_ids", body = credits)
        val m = service(http, TmdbProvider { key }).lookup(rec("Severance.S01E02.1080p.WEB.mkv"), consent, online).match!!
        assertEquals(MediaKind.TV_EPISODE, m.kind); assertEquals("Half Loop", m.episodeTitle); assertEquals(2, m.episode)
        assertEquals("Mark is invited.", m.overview)
        assertEquals("https://image.tmdb.org/t/p/w780/still.jpg", m.artwork.first { it.role == ArtworkRole.BANNER }.url)
        assertEquals(listOf("tmdb:writer:77", "tmdb:director:78", "tmdb:cast:5", "tmdb:cast:6"), m.creatorRefs.map { it.id })
        val uk = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), "c".repeat(40))
        val member = MediaRelationBridge.members(uk, TransferMediaAssignment(MediaTransferKey.of(uk), MediaAssignmentState.AUTOMATIC, m)).members.single()
        assertEquals(io.github.gamesbyian.chunks.model.MediaCreditRole.WRITER, member.credits.single { it.personId == "tmdb:writer:77" }.role)
        assertEquals(io.github.gamesbyian.chunks.model.MediaCreditRole.ACTOR, member.credits.single { it.personId == "tmdb:cast:5" }.role)
        assertEquals(setOf("imdb:title:tt11280740", "thetvdb:series:371980"), member.equivalentIds)

        // A season pack gets that season's poster first.
        val seasonHttp = FakeMediaHttp().on("search/tv", body = search).on("/tv/95396?", body = credits)
            .on("/tv/95396/season/2", body = """{"season_number":2,"poster_path":"/s2.jpg"}""")
        val s2 = service(seasonHttp, TmdbProvider { key }).lookup(rec("Severance.S02.1080p.WEB"), consent, online).match!!
        assertEquals(MediaKind.TV_SEASON, s2.kind)
        assertEquals(ArtworkCandidate("tmdb", "https://image.tmdb.org/t/p/w500/s2.jpg", ArtworkRole.POSTER, season = 2), s2.artwork.first())

        // An episode TMDB does not know adds nothing and asks for nothing more.
        val missing = FakeMediaHttp().on("search/tv", body = search).on("/tv/95396/season/9/episode/9", status = 404)
            .on("/tv/95396?", body = credits)
        val none = service(missing, TmdbProvider { key }).lookup(rec("Severance.S09E09.mkv"), consent, online).match!!
        assertNull(none.episodeTitle); assertTrue(none.creatorRefs.isEmpty())
        assertTrue(missing.requests.none { it.contains("credits") })
    }

    @Test fun wikidataMatchGainsStatedIdsSeriesAndCreditsAndRelatesToTmdbCopy() {
        val search = """{"search":[{"id":"Q184843","label":"Blade Runner","description":"1982 film by Ridley Scott"}]}"""
        fun snak(v: String, rank: String = "normal") = """{"rank":"$rank","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}}"""
        fun item(q: String, rank: String = "normal") = snak("""{"entity-type":"item","id":"$q"}""", rank)
        val claims = """{"entities":{"Q184843":{"claims":{
            "P345":[${snak("\"tt0083658\"")}],"P4947":[${snak("\"78\"")}],
            "P179":[${item("Q21156542")}],
            "P161":[${item("Q81328")},${item("Q213574")},${item("Q999", "deprecated")}],
            "P58":[${item("Q1351436")}],
            "P4983":[${snak("\"1\"")}]}}}}"""
        val labels = """{"entities":{"Q81328":{"labels":{"en":{"value":"Harrison Ford"}}},"Q213574":{"labels":{"en":{"value":"Rutger Hauer"}}},
            "Q1351436":{"labels":{"en":{"value":"Hampton Fancher"}}},"Q21156542":{"labels":{"en":{"value":"Blade Runner"}}}}}"""
        val http = FakeMediaHttp().on("props=labels", body = labels).on("props=claims", body = claims).on("wbsearchentities", body = search)
        val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "Blade Runner", year = 1982) as MediaQueryDecision.Allowed).query
        val m = service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        assertEquals("wikidata", m.ref.provider)
        assertEquals(listOf("wikidata:writer:Q1351436", "wikidata:cast:Q81328", "wikidata:cast:Q213574"), m.creatorRefs.map { it.id })
        assertEquals(MediaCreatorRef("wikidata:collection:Q21156542", "Blade Runner"), m.franchise)
        // A TV-only id on a film is not taken; the deprecated cast statement is ignored.
        assertEquals(listOf(MediaMetadataCacheKey("imdb", "title", "tt0083658"), MediaMetadataCacheKey("tmdb", "movie", "78")), m.crossReferences)
        assertTrue(http.requests.single { it.contains("props=labels") }.contains("Q1351436%7CQ21156542%7CQ81328%7CQ213574")) // the series before cast, so a long cast never drops it

        val wikiKey = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), "d".repeat(40))
        val tmdbKey = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), "e".repeat(40))
        val tmdbFilm = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "78"), MediaKind.MOVIE, "Blade Runner", 1982,
            attribution = MediaAttribution("TMDB", "TMDB", null))
        val related = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            wikiKey to TransferMediaAssignment(MediaTransferKey.of(wikiKey), MediaAssignmentState.AUTOMATIC, m),
            tmdbKey to TransferMediaAssignment(MediaTransferKey.of(tmdbKey), MediaAssignmentState.AUTOMATIC, tmdbFilm))))
            .similar(wikiKey, setOf(wikiKey, tmdbKey))
        assertEquals(io.github.gamesbyian.chunks.model.MediaRelationKind.SAME_WORK, related.single().strongestRelation)
    }

    @Test fun wikidataBiopicSubjectRelatesToThatArtistsAlbumsAsAboutTheArtist() {
        val search = """{"search":[{"id":"Q217010","label":"Walk the Line","description":"2005 film by James Mangold"}]}"""
        fun snak(v: String, rank: String = "normal") = """{"rank":"$rank","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}}"""
        fun item(q: String) = snak("""{"entity-type":"item","id":"$q"}""")
        val claims = """{"entities":{"Q217010":{"claims":{"P921":[${item("Q42775")},${item("Q1059")}]}}}}"""
        val cash = """{"claims":{"P434":[${snak("\"d43d12a1-2dc9-4257-a2fd-0a3bb1081b86\"")}]}}"""
        val labels = """{"entities":{"Q42775":{"labels":{"en":{"value":"Johnny Cash"}}}}}"""
        val http = FakeMediaHttp().on("entity=Q42775&property=P434", body = cash).on("entity=Q1059&property=P434", body = """{"claims":{}}""")
            .on("props=labels", body = labels).on("props=claims", body = claims).on("wbsearchentities", body = search)
        val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "Walk the Line", year = 2005) as MediaQueryDecision.Allowed).query
        val m = service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        assertEquals(listOf(MediaCreatorRef("wikidata:about-artist:d43d12a1-2dc9-4257-a2fd-0a3bb1081b86", "Johnny Cash"),
            MediaCreatorRef("wikidata:topic:Q42775", "Johnny Cash")), m.creatorRefs)
        assertEquals(2, http.requests.count { it.contains("wbgetclaims") }) // one small request per subject, at most two
        assertTrue(io.github.gamesbyian.chunks.media.ui.matchFactLines(m).contains("About: Johnny Cash"))

        val film = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), "d".repeat(40))
        val album = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), "e".repeat(40))
        val atFolsom = MediaCandidate(MediaMetadataCacheKey("musicbrainz", "release-group", "0c4a33c4-0e7d-3a7b-8c1a-0f1e5b8e2b11"), MediaKind.MUSIC_ALBUM,
            "At Folsom Prison", 1968, attribution = MediaAttribution("MusicBrainz", "CC0", null),
            creatorRefs = listOf(MediaCreatorRef("musicbrainz:artist:d43d12a1-2dc9-4257-a2fd-0a3bb1081b86", "Johnny Cash")))
        val related = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            film to TransferMediaAssignment(MediaTransferKey.of(film), MediaAssignmentState.AUTOMATIC, m),
            album to TransferMediaAssignment(MediaTransferKey.of(album), MediaAssignmentState.AUTOMATIC, atFolsom))))
            .similar(film, setOf(film, album))
        assertEquals(io.github.gamesbyian.chunks.model.MediaRelationKind.BIOGRAPHICAL_SUBJECT_AND_ARTIST, related.single().strongestRelation)
        assertEquals("About Johnny Cash", io.github.gamesbyian.chunks.media.ui.similarRelationLabel(related.single(), "Local"))
    }

    @Test fun wikidataFilmBasedOnAnOpenLibraryWorkRelatesToThatBookAsAnAdaptation() {
        val search = """{"search":[{"id":"Q31186","label":"Carrie","description":"1976 film by Brian De Palma"}]}"""
        fun snak(v: String) = """{"rank":"normal","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}}"""
        val claims = """{"entities":{"Q31186":{"claims":{"P144":[${snak("""{"entity-type":"item","id":"Q392213"}""")}]}}}}"""
        // The novel's item states its Open Library work and an edition; only the work is used.
        val basis = """{"claims":{"P648":[${snak("\"OL81613W\"")},${snak("\"OL7353617M\"")}]}}"""
        val http = FakeMediaHttp().on("entity=Q392213&property=P648", body = basis)
            .on("props=claims", body = claims).on("wbsearchentities", body = search)
        val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "Carrie", year = 1976) as MediaQueryDecision.Allowed).query
        val film = service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        assertEquals(listOf(MediaMetadataCacheKey("openlibrary", "based-on", "OL81613W"),
            MediaMetadataCacheKey("wikidata", "based-on-item", "Q392213")), film.crossReferences)

        fun key(c: Char) = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), c.toString().repeat(40))
        val novel = MediaCandidate(MediaMetadataCacheKey("openlibrary", "work", "OL81613W"), MediaKind.BOOK, "Carrie", 1974,
            attribution = MediaAttribution("Open Library", "CC0", null))
        val otherBook = novel.copy(ref = MediaMetadataCacheKey("openlibrary", "work", "OL81614W"), title = "Christine")
        val index = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            key('d') to TransferMediaAssignment(MediaTransferKey.of(key('d')), MediaAssignmentState.AUTOMATIC, film),
            key('e') to TransferMediaAssignment(MediaTransferKey.of(key('e')), MediaAssignmentState.AUTOMATIC, novel),
            key('f') to TransferMediaAssignment(MediaTransferKey.of(key('f')), MediaAssignmentState.AUTOMATIC, otherBook))))
        val related = index.similar(key('d'), setOf(key('d'), key('e'), key('f')))
        assertEquals(listOf(key('e')), related.map { it.key })
        assertEquals(io.github.gamesbyian.chunks.model.MediaRelationKind.ADAPTATION, related.single().strongestRelation)
        assertEquals("Adaptation of the same work", io.github.gamesbyian.chunks.media.ui.similarRelationLabel(related.single(), "Local"))
        assertEquals("The book finds the film too", listOf(key('d')), index.similar(key('e'), setOf(key('d'), key('e'), key('f'))).map { it.key })
        // An episode of a show based on the book relates as well.
        val episode = MediaCandidate(MediaMetadataCacheKey("wikidata", "item", "Q999"), MediaKind.TV_EPISODE, "Carrie", 2002, season = 1, episode = 1,
            attribution = MediaAttribution("Wikidata", "CC0", null), crossReferences = film.crossReferences)
        val withEpisode = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            key('e') to TransferMediaAssignment(MediaTransferKey.of(key('e')), MediaAssignmentState.AUTOMATIC, novel),
            key('a') to TransferMediaAssignment(MediaTransferKey.of(key('a')), MediaAssignmentState.AUTOMATIC, episode))))
        assertEquals(listOf(key('a')), withEpisode.similar(key('e'), setOf(key('a'), key('e'))).map { it.key })
    }

    @Test fun wikidataWriterBridgesToTheSamePersonsTmdbEpisodesAndOpenLibraryBooks() {
        val search = """{"search":[{"id":"Q1000001","label":"Future Imperfect","description":"graphic novel by Peter David"}]}"""
        fun snak(v: String) = """{"rank":"normal","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}}"""
        val claims = """{"entities":{"Q1000001":{"claims":{"P50":[${snak("""{"entity-type":"item","id":"Q1351554"}""")}]}}}}"""
        val labels = """{"entities":{"Q1351554":{"labels":{"en":{"value":"Peter David"}}}}}"""
        val http = FakeMediaHttp()
            .on("entity=Q1351554&property=P4985", body = """{"claims":{"P4985":[${snak("\"156223\"")}]}}""")
            .on("entity=Q1351554&property=P648", body = """{"claims":{"P648":[${snak("\"OL19714A\"")}]}}""")
            .on("props=labels", body = labels).on("props=claims", body = claims).on("wbsearchentities", body = search)
        val q = (MediaQuerySanitizer.manual(MediaKind.COMIC, "Future Imperfect") as MediaQueryDecision.Allowed).query
        val comic = service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        assertEquals(listOf("wikidata:writer:Q1351554", "wikidata:tmdb-writer:156223", "wikidata:ol-author:OL19714A"),
            comic.creatorRefs.map { it.id })
        // The bridge ids never show as extra names in Details.
        assertEquals(1, io.github.gamesbyian.chunks.media.ui.matchFactLines(comic).count { it.contains("Peter David") })

        fun key(c: Char) = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), c.toString().repeat(40))
        val episode = MediaCandidate(MediaMetadataCacheKey("tmdb", "episode", "3137-2-7"), MediaKind.TV_EPISODE, "Babylon 5", 1994,
            season = 2, episode = 7, episodeTitle = "Soul Mates", attribution = MediaAttribution("TMDB", "TMDB", null),
            creatorRefs = listOf(MediaCreatorRef("tmdb:writer:156223", "Peter David")))
        val novel = MediaCandidate(MediaMetadataCacheKey("openlibrary", "work", "OL1958186W"), MediaKind.BOOK, "Knight Life", 1987,
            attribution = MediaAttribution("Open Library", "CC0", null),
            creatorRefs = listOf(MediaCreatorRef("openlibrary:author:OL19714A", "Peter David")))
        val stranger = episode.copy(ref = MediaMetadataCacheKey("tmdb", "episode", "1-1-1"), creatorRefs = listOf(MediaCreatorRef("tmdb:writer:1", "Someone")))
        val index = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            key('a') to TransferMediaAssignment(MediaTransferKey.of(key('a')), MediaAssignmentState.AUTOMATIC, comic),
            key('b') to TransferMediaAssignment(MediaTransferKey.of(key('b')), MediaAssignmentState.AUTOMATIC, episode),
            key('c') to TransferMediaAssignment(MediaTransferKey.of(key('c')), MediaAssignmentState.AUTOMATIC, novel),
            key('d') to TransferMediaAssignment(MediaTransferKey.of(key('d')), MediaAssignmentState.AUTOMATIC, stranger))))
        val related = index.similar(key('a'), setOf(key('a'), key('b'), key('c'), key('d')))
        assertEquals(setOf(key('b'), key('c')), related.map { it.key }.toSet())
        assertTrue(related.all { it.strongestRelation == io.github.gamesbyian.chunks.model.MediaRelationKind.SHARED_WRITER })
    }

    @Test fun wikidataDescriptionsSeparateGamesComicsFilmsAndNonWorks() {
        fun d(x: String) = io.github.gamesbyian.chunks.media.providers.WikidataProvider.describe(x)
        assertEquals(MediaKind.GAME, d("2004 video game developed by Valve")?.kind)
        assertEquals(2004, d("2004 video game developed by Valve")?.year)
        assertEquals("Valve", d("2004 video game developed by Valve")?.creator)
        assertEquals(MediaKind.COMIC, d("Japanese manga series by Eiichiro Oda")?.kind)
        assertEquals(MediaKind.COMIC, d("graphic novel by Alan Moore and Dave Gibbons")?.kind)
        assertEquals("The film is named first", MediaKind.MOVIE, d("2008 superhero film based on Marvel Comics")?.kind)
        assertEquals(MediaKind.GAME, d("2018 video game based on the film")?.kind)
        assertEquals(MediaKind.TV_SERIES, d("anime television series based on the manga")?.kind)
        assertEquals("A studio in the developer name is still a game", MediaKind.GAME,
            d("2018 action-adventure video game developed by Santa Monica Studio")?.kind)
        for (notWork in listOf("video game series", "media franchise", "video game developer", "comic book character",
                "Japanese manga artist", "American comic book publisher", "American software company", "magazine editor",
                "programming language", "free software license", "file format",
                "video game console", "1982 film based on the novel", "Wikimedia disambiguation page"))
            assertNull(notWork, d(notWork))
    }

    @Test fun wikidataMainSubjectsRelateWorksAboutTheSameTheme() {
        fun snak(v: String) = """{"rank":"normal","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}}"""
        fun item(q: String) = snak("""{"entity-type":"item","id":"$q"}""")
        fun film(qid: String, title: String, year: Int, subject: String): MediaCandidate {
            val search = """{"search":[{"id":"$qid","label":"$title","description":"$year film by Someone"}]}"""
            val claims = """{"entities":{"$qid":{"claims":{"P921":[${item(subject)}]}}}}"""
            val labels = """{"entities":{"Q11660":{"labels":{"en":{"value":"artificial intelligence"}}},"Q8436":{"labels":{"en":{"value":"family"}}}}}"""
            val http = FakeMediaHttp().on("property=P434", body = """{"claims":{}}""")
                .on("props=labels", body = labels).on("props=claims", body = claims).on("wbsearchentities", body = search)
            val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, title, year = year) as MediaQueryDecision.Allowed).query
            return service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        }
        val stealth = film("Q862358", "Stealth", 2005, "Q11660")
        val her = film("Q1294817", "Her", 2013, "Q11660")
        val other = film("Q1", "Other", 2001, "Q8436")
        assertEquals(listOf(MediaCreatorRef("wikidata:topic:Q11660", "artificial intelligence")), stealth.creatorRefs)
        assertTrue(io.github.gamesbyian.chunks.media.ui.matchFactLines(stealth).contains("Subjects: artificial intelligence"))

        fun key(c: Char) = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), c.toString().repeat(40))
        val index = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            key('a') to TransferMediaAssignment(MediaTransferKey.of(key('a')), MediaAssignmentState.AUTOMATIC, stealth),
            key('b') to TransferMediaAssignment(MediaTransferKey.of(key('b')), MediaAssignmentState.AUTOMATIC, her),
            key('c') to TransferMediaAssignment(MediaTransferKey.of(key('c')), MediaAssignmentState.AUTOMATIC, other))))
        val related = index.similar(key('a'), setOf(key('a'), key('b'), key('c')))
        assertEquals(listOf(key('b')), related.map { it.key })
        assertEquals("Also about artificial intelligence", io.github.gamesbyian.chunks.media.ui.similarRelationLabel(related.single(), "Local"))

        // A theme shared by many transfers relates none of them.
        val many = ('0'..'6').map { c -> key(c) to TransferMediaAssignment(MediaTransferKey.of(key(c)), MediaAssignmentState.AUTOMATIC,
            stealth.copy(ref = MediaMetadataCacheKey("wikidata", "item", "Q9${c.code}"))) }
        val crowded = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(many))
        assertTrue(crowded.similar(key('0'), many.map { it.first }.toSet()).isEmpty())
    }

    @Test fun wikidataOrderBasisUniverseAndCharactersRelateExactWorks() {
        fun snak(v: String, rank: String = "normal", extra: String = "") =
            """{"rank":"$rank","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}$extra}"""
        fun id(q: String) = """{"entity-type":"item","id":"$q"}"""
        fun film(qid: String, title: String, year: Int, claims: String): MediaCandidate {
            val search = """{"search":[{"id":"$qid","label":"$title","description":"$year film by Someone"}]}"""
            val names = mapOf("Q900" to "The Series", "Q901" to "The Universe", "Q902" to "The Hero").entries
                .joinToString(",") { (q, n) -> """"$q":{"labels":{"en":{"value":"$n"}}}""" }
            val http = FakeMediaHttp().on("wbgetclaims", body = """{"claims":{}}""").on("props=labels", body = """{"entities":{$names}}""")
                .on("props=claims", body = """{"entities":{"$qid":{"claims":{$claims}}}}""").on("wbsearchentities", body = search)
            val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, title, year = year) as MediaQueryDecision.Allowed).query
            val found = service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
            return MediaCodec.candidate(MediaCodec.candidate(found))!! // as it is kept between runs
        }
        // The order can be stated on the item or on its series statement; a deprecated one is ignored.
        val first = film("Q101", "First", 2001, """"P1434":[${snak(id("Q901"))}],"P674":[${snak(id("Q902"))}]""")
        val second = film("Q102", "Second", 2004, """"P155":[${snak(id("Q104"), "deprecated")}],"P179":[${snak(id("Q900"), extra =
            ""","qualifiers":{"P155":[{"datavalue":{"value":${id("Q101")}}}]}""")}],"P1434":[${snak(id("Q901"))}]""")
        val remake = film("Q103", "Remake", 2020, """"P144":[${snak(id("Q101"))}],"P674":[${snak(id("Q902"))}]""")
        val unrelated = film("Q104", "Unrelated", 1990, """"P144":[${snak(id("Q999"))}]""")
        val alsoBased = film("Q105", "Also based", 1991, """"P144":[${snak(id("Q999"))}]""")
        val facts = io.github.gamesbyian.chunks.media.ui.matchFactLines(first)
        assertTrue(facts.toString(), facts.containsAll(listOf("Set in: The Universe", "Characters: The Hero")))

        fun key(c: Char) = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), c.toString().repeat(40))
        fun related(works: Map<Char, MediaCandidate>, from: Char) = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(
            MediaRelationBridge.members(works.map { (c, w) -> key(c) to
                TransferMediaAssignment(MediaTransferKey.of(key(c)), MediaAssignmentState.AUTOMATIC, w) }))
            .similar(key(from), works.keys.map(::key).toSet())
            .associate { r -> r.key.infoHash.first() to r.evidence.map { e ->
                io.github.gamesbyian.chunks.media.ui.similarRelationLabel(r.copy(evidence = listOf(e)), "Local") } }
        val works = mapOf('a' to first, 'b' to second, 'c' to remake, 'd' to unrelated, 'e' to alsoBased)
        // Two works naming the same third item, which may be a character or a real event, are not related by it.
        assertEquals(mapOf('b' to listOf("Comes after this", "Same universe: The Universe"),
            'c' to listOf("Based on this", "Same character: The Hero")), related(works, 'a'))
        assertEquals(listOf("Comes before this", "Same universe: The Universe"), related(works, 'b')['a'])
        assertEquals(listOf("This is based on it", "Same character: The Hero"), related(works, 'c')['a'])
        assertTrue(related(works, 'd').isEmpty())

        // Two records that each claim to follow the other give no order.
        val loop = mapOf('a' to first.copy(crossReferences = listOf(MediaMetadataCacheKey("wikidata", "follows", "Q102")), creatorRefs = emptyList()),
            'b' to second.copy(creatorRefs = emptyList(), franchise = null))
        assertTrue(related(loop, 'a').isEmpty())
        // The same link from any other source's record is not a Wikidata statement.
        val foreign = mapOf('a' to first.copy(creatorRefs = emptyList()),
            'b' to second.copy(ref = MediaMetadataCacheKey("tmdb", "movie", "5"), creatorRefs = emptyList(), franchise = null))
        assertTrue(related(foreign, 'a').isEmpty())
    }

    @Test fun wikidataMangaCarriesItsStatedAniListId() {
        val search = """{"search":[{"id":"Q98475617","label":"Frieren","description":"Japanese manga series by Kanehito Yamada"}]}"""
        fun snak(v: String) = """{"rank":"normal","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}}"""
        val claims = """{"entities":{"Q98475617":{"claims":{"P8731":[${snak("\"118586\"")}],"P8729":[${snak("\"154587\"")}]}}}}"""
        val http = FakeMediaHttp().on("props=claims", body = claims).on("wbsearchentities", body = search)
        val q = (MediaQuerySanitizer.manual(MediaKind.COMIC, "Frieren") as MediaQueryDecision.Allowed).query
        val m = service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        // The manga's id only; an anime id on a manga item is not taken.
        assertEquals(listOf(MediaMetadataCacheKey("anilist", "manga", "118586")), m.crossReferences)
    }

    @Test fun wikidataCastBridgesToTheSameActorsTmdbAndTvmazeCreditsInOneQuery() {
        val search = """{"search":[{"id":"Q190525","label":"Ray","description":"2004 film by Taylor Hackford"}]}"""
        fun snak(v: String) = """{"rank":"normal","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}}"""
        fun item(q: String) = snak("""{"entity-type":"item","id":"$q"}""")
        val claims = """{"entities":{"Q190525":{"claims":{"P161":[${item("Q171905")},${item("Q229")}],"P58":[${item("Q300")}]}}}}"""
        val labels = """{"entities":{"Q171905":{"labels":{"en":{"value":"Jamie Foxx"}}},"Q229":{"labels":{"en":{"value":"Kerry Washington"}}},
            "Q300":{"labels":{"en":{"value":"James L. White"}}}}}"""
        // One query service answer: Foxx has TMDB and TVmaze ids; Washington two TMDB ids (ambiguous, so none).
        fun b(p: String, k: String, v: String) = """{"p":{"value":"http://www.wikidata.org/entity/$p"},"$k":{"value":"$v"}}"""
        val sparql = """{"results":{"bindings":[${b("Q171905", "tmdb", "134")},${b("Q171905", "tvm", "29133")},
            ${b("Q229", "tmdb", "11703")},${b("Q229", "tmdb", "99")},{"p":{"value":"http://www.wikidata.org/entity/Q300"}}]}}"""
        val http = FakeMediaHttp().on("query.wikidata.org/sparql", body = sparql)
            .on("props=labels", body = labels).on("props=claims", body = claims).on("wbsearchentities", body = search)
        val q = (MediaQuerySanitizer.manual(MediaKind.MOVIE, "Ray", year = 2004) as MediaQueryDecision.Allowed).query
        val ray = service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        assertTrue(ray.creatorRefs.map { it.id }.containsAll(listOf("wikidata:tmdb-cast:134", "wikidata:tvmaze-cast:29133")))
        assertTrue(ray.creatorRefs.none { it.id.startsWith("wikidata:tmdb-cast:11703") || it.id.startsWith("wikidata:tmdb-writer:") })
        // One bulk request; no per-person fallback once the service answered.
        assertEquals(1, http.requests.count { it.contains("query.wikidata.org") })
        assertEquals(0, http.requests.count { it.contains("wbgetclaims") && !it.contains("P434") })
        assertEquals(1, io.github.gamesbyian.chunks.media.ui.matchFactLines(ray).count { it.contains("Jamie Foxx") })

        fun key(c: Char) = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId("local"), c.toString().repeat(40))
        val stealth = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "10048"), MediaKind.MOVIE, "Stealth", 2005,
            attribution = MediaAttribution("TMDB", "TMDB", null), creatorRefs = listOf(MediaCreatorRef("tmdb:cast:134", "Jamie Foxx")))
        val related = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            key('a') to TransferMediaAssignment(MediaTransferKey.of(key('a')), MediaAssignmentState.AUTOMATIC, ray),
            key('b') to TransferMediaAssignment(MediaTransferKey.of(key('b')), MediaAssignmentState.AUTOMATIC, stealth))))
            .similar(key('a'), setOf(key('a'), key('b')))
        assertEquals("Featuring Jamie Foxx", io.github.gamesbyian.chunks.media.ui.similarRelationLabel(related.single(), "Local"))

        val directing = FakeMediaHttp().on("query.wikidata.org/sparql", body = sparql)
            .on("props=labels", body = labels).on("props=claims", body = claims.replace("P161", "P57"))
            .on("wbsearchentities", body = search)
        val directed = service(directing, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        assertEquals(setOf("wikidata:tmdb-director:134", "wikidata:tvmaze-director:29133"),
            directed.creatorRefs.map { it.id }.filter { "-director:" in it }.toSet())
        fun shared(other: MediaCandidate) = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            key('a') to TransferMediaAssignment(MediaTransferKey.of(key('a')), MediaAssignmentState.AUTOMATIC, directed),
            key('b') to TransferMediaAssignment(MediaTransferKey.of(key('b')), MediaAssignmentState.AUTOMATIC, other))))
            .similar(key('a'), setOf(key('a'), key('b')))
        assertTrue(shared(stealth).isEmpty())
        val otherFilm = stealth.copy(creatorRefs = listOf(MediaCreatorRef("tmdb:director:134", "Jamie Foxx")))
        assertEquals("Same director · Jamie Foxx", io.github.gamesbyian.chunks.media.ui.similarRelationLabel(shared(otherFilm).single(), "Local"))

        // Only the explicit performer gets an album link. The second ID is ambiguous, the third
        // identifies Various Artists, and the actor without P175 must not gain a performer role.
        val artist = "12345678-1234-1234-1234-123456789abc"
        val second = "22345678-1234-1234-1234-123456789abc"
        val music = """{"results":{"bindings":[${b("Q171905", "mb", artist)},${b("Q171905", "tmdb", "134")},
            ${b("Q229", "mb", second)},${b("Q229", "mb", artist)},
            ${b("Q300", "mb", "89ad4ac3-39f7-470e-963a-56509c546377")}]}}"""
        fun lookupCredits(body: String): MediaCandidate {
            val musicHttp = FakeMediaHttp().on("query.wikidata.org/sparql", body = music)
                .on("props=labels", body = labels).on("props=claims", body = body).on("wbsearchentities", body = search)
            val result = service(musicHttp, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
            assertEquals(1, musicHttp.requests.count { it.contains("query.wikidata.org") })
            return result
        }
        assertTrue(lookupCredits(claims).creatorRefs.none { it.id.startsWith("wikidata:performer:") })
        val performance = lookupCredits(claims.replace(""""P161":""",
            """"P175":[${item("Q171905")},${item("Q229")},${item("Q300")}],"P161":"""))
        assertEquals(listOf("wikidata:performer:$artist"), performance.creatorRefs.map { it.id }.filter { it.startsWith("wikidata:performer:") })
        assertTrue("Performed by: Jamie Foxx, Kerry Washington, James L. White" in io.github.gamesbyian.chunks.media.ui.matchFactLines(performance))
        val album = MediaCandidate(MediaMetadataCacheKey("musicbrainz", "release-group", second), MediaKind.MUSIC_ALBUM, "Album", 2005,
            attribution = MediaAttribution("MusicBrainz", "CC0", null), creatorRefs = listOf(MediaCreatorRef("musicbrainz:artist:$artist", "Jamie Foxx")))
        val crossMedia = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            key('a') to TransferMediaAssignment(MediaTransferKey.of(key('a')), MediaAssignmentState.AUTOMATIC, performance),
            key('b') to TransferMediaAssignment(MediaTransferKey.of(key('b')), MediaAssignmentState.AUTOMATIC, album))))
            .similar(key('a'), setOf(key('a'), key('b')))
        assertEquals("Same artist: Jamie Foxx", io.github.gamesbyian.chunks.media.ui.similarRelationLabel(crossMedia.single(), "Local"))

        val score = lookupCredits(claims.replace(""""P161":""",
            """"P86":[${item("Q171905")},${item("Q229")},${item("Q300")}],"P161":"""))
        assertEquals(listOf("wikidata:composer:$artist"), score.creatorRefs.map { it.id }.filter { it.startsWith("wikidata:composer:") })
        assertTrue(score.creatorRefs.none { it.id.startsWith("wikidata:performer:") })
        assertTrue("Composed by Jamie Foxx, Kerry Washington, James L. White" in io.github.gamesbyian.chunks.media.ui.matchFactLines(score))
        fun related(other: MediaCandidate): List<String> {
            val index = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(MediaRelationBridge.members(listOf(
                key('a') to TransferMediaAssignment(MediaTransferKey.of(key('a')), MediaAssignmentState.AUTOMATIC, score),
                key('b') to TransferMediaAssignment(MediaTransferKey.of(key('b')), MediaAssignmentState.AUTOMATIC, other))))
            return listOf('a', 'b').flatMap { index.similar(key(it), setOf(key('a'), key('b'))) }
                .map { io.github.gamesbyian.chunks.media.ui.similarRelationLabel(it, "Local") }
        }
        val soundtrack = stealth.copy(creatorRefs = listOf(MediaCreatorRef("tmdb:composer:134", "Jamie Foxx")))
        assertEquals(List(2) { "Same composer · Jamie Foxx" }, related(soundtrack))
        assertTrue(related(otherFilm).isEmpty())
        assertTrue(related(soundtrack.copy(creatorRefs = listOf(MediaCreatorRef("tmdb:composer:99", "Jamie Foxx")))).isEmpty())
        assertEquals(List(2) { "Composer and artist · Jamie Foxx" }, related(album))
        assertTrue(related(album.copy(creatorRefs = listOf(MediaCreatorRef("musicbrainz:artist:$second", "Jamie Foxx")))).isEmpty())
        val game = score.copy(ref = MediaMetadataCacheKey("wikidata", "item", "Q999"), kind = MediaKind.GAME,
            crossReferences = emptyList(), creatorRefs = score.creatorRefs.filter { it.id.startsWith("wikidata:composer:") })
        assertEquals(List(2) { "Same composer · Jamie Foxx" }, related(game))

        val localCredit = score.creatorRefs.single { it.id == "wikidata:score-credit:Q229" }
        assertEquals(List(2) { "Same composer · Kerry Washington" }, related(game.copy(creatorRefs = listOf(localCredit))))
        assertTrue(related(game.copy(creatorRefs = listOf(localCredit.copy(id = "wikidata:score-credit:Q123")))).isEmpty())
        val liveCredit = performance.creatorRefs.single { it.id == "wikidata:performance-credit:Q229" }
        assertEquals(List(2) { "Composer and artist · Kerry Washington" },
            related(game.copy(kind = MediaKind.MOVIE, creatorRefs = listOf(liveCredit))))
        assertTrue(related(soundtrack.copy(creatorRefs = listOf(localCredit))).isEmpty())

        // A throttled query service is left alone until Retry-After passes; writers use the small fallback meanwhile.
        val clock = FakeClock()
        val provider = io.github.gamesbyian.chunks.media.providers.WikidataProvider(clock::now)
        val throttled = FakeMediaHttp().on("query.wikidata.org/sparql", status = 429, headers = mapOf("Retry-After" to "120"))
            .on("props=labels", body = labels).on("props=claims", body = claims).on("wbsearchentities", body = search)
        val candidate = MediaCandidate(MediaMetadataCacheKey("wikidata", "item", "Q190525"), MediaKind.MOVIE, "Ray", 2004,
            attribution = MediaAttribution("Wikidata", "CC0", null))
        provider.refine(candidate, q, throttled)
        provider.refine(candidate, q, throttled)
        assertEquals(1, throttled.requests.count { it.contains("query.wikidata.org") })
        assertTrue(throttled.requests.any { it.contains("entity=Q300&property=P4985") })
        clock.now += 121_000
        provider.refine(candidate, q, throttled)
        assertEquals(2, throttled.requests.count { it.contains("query.wikidata.org") })
    }

    @Test fun wikidataSoftwareGetsItsCreditedCommonsLogo() {
        val search = """{"search":[{"id":"Q171477","label":"VLC media player","description":"free and open-source media player"}]}"""
        fun snak(v: String) = """{"rank":"normal","mainsnak":{"snaktype":"value","datavalue":{"value":$v}}}"""
        val claims = """{"entities":{"Q171477":{"claims":{"P154":[${snak("\"VLC Icon.svg\"")}],"P18":[${snak("\"VLC screenshot.png\"")}]}}}}"""
        val info = """{"query":{"pages":{"-1":{"imageinfo":[{"thumburl":"https://upload.wikimedia.org/wikipedia/commons/thumb/e/e6/VLC_Icon.svg/500px-VLC_Icon.svg.png",
            "thumbwidth":500,"thumbheight":500,"extmetadata":{"LicenseShortName":{"value":"GPL"},"Artist":{"value":"<a href=\"//commons.wikimedia.org/wiki/User:X\">Richard Øiestad</a>"}}}]}}}}"""
        val http = FakeMediaHttp().on("commons.wikimedia.org", body = info)
            .on("props=claims", body = claims).on("wbsearchentities", body = search)
        val q = (MediaQuerySanitizer.manual(MediaKind.SOFTWARE, "VLC media player") as MediaQueryDecision.Allowed).query
        val m = service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!
        val logo = m.artwork.single()
        assertEquals("https://upload.wikimedia.org/wikipedia/commons/thumb/e/e6/VLC_Icon.svg/500px-VLC_Icon.svg.png", logo.url)
        assertEquals("Richard Øiestad, GPL · Wikimedia Commons", logo.credit)
        assertEquals(ArtworkRole.SQUARE, logo.role)
        // The logo, not the screenshot, is asked for.
        assertTrue(http.requests.single { it.contains("commons.wikimedia.org") }.contains("File%3AVLC%20Icon.svg"))
        assertEquals(logo, MediaCodec.candidate(MediaCodec.candidate(m))?.artwork?.single())
        // Picked as the transfer's own image, the credit survives a restart too.
        val chosen = TransferMediaAssignment(MediaTransferKey("local|" + "a".repeat(40)), MediaAssignmentState.CHOSEN_BY_USER, m, userArtwork = logo)
        assertEquals(logo, FileTransferMediaAssignmentStore.decode(FileTransferMediaAssignmentStore.encode(chosen))?.userArtwork)
        // Commons images only come with Wikidata's own match: never a reason to retry for missing art.
        assertFalse(service(http, io.github.gamesbyian.chunks.media.providers.WikidataProvider())
            .hasConfiguredArtworkProvider(MediaKind.SOFTWARE, consent))

        // No stated licence: no image.
        val unlicensed = FakeMediaHttp().on("commons.wikimedia.org", body = info.replace("\"LicenseShortName\":{\"value\":\"GPL\"},", ""))
            .on("props=claims", body = claims).on("wbsearchentities", body = search)
        assertTrue(service(unlicensed, io.github.gamesbyian.chunks.media.providers.WikidataProvider()).lookup(q, consent, online).match!!.artwork.isEmpty())
    }

    @Test fun wikidataDescriptionsIdentifyMagazinesAndSoftware() {
        fun d(x: String) = io.github.gamesbyian.chunks.media.providers.WikidataProvider.describe(x)
        assertEquals(MediaKind.MAGAZINE, d("Japanese weekly manga anthology magazine")?.kind)
        assertEquals(MediaKind.MAGAZINE, d("American monthly magazine")?.kind)
        assertEquals(MediaKind.MAGAZINE, d("magazine published by Condé Nast")?.kind)
        assertNull(d("magazine published by Condé Nast")?.creator)
        assertEquals(MediaKind.MAGAZINE, d("British weekly newspaper")?.kind)
        assertEquals(MediaKind.MAGAZINE, d("peer-reviewed scientific journal")?.kind)
        assertEquals(MediaKind.MAGAZINE, d("newspaper published in New York City")?.kind)
        // A film about a newspaper is still a film.
        assertEquals(MediaKind.MOVIE, d("2017 film directed by Steven Spielberg about a newspaper")?.kind)
        assertEquals(MediaKind.SOFTWARE, d("free and open-source web browser developed by the Mozilla Foundation")?.kind)
        assertEquals("the Mozilla Foundation", d("free and open-source web browser developed by the Mozilla Foundation")?.creator)
        assertEquals(MediaKind.SOFTWARE, d("Linux distribution")?.kind)
        assertEquals(MediaKind.SOFTWARE, d("free and open-source media player")?.kind)
        assertEquals("A game stays a game", MediaKind.GAME, d("1993 video game developed by id Software")?.kind)
        assertEquals("A developer company in the by-clause is still a work", MediaKind.GAME,
            d("2004 video game developed by Valve Corporation")?.kind)
    }

    @Test fun magazineAndSoftwareQueriesKeepTheirKindAndReachWikidata() {
        val wiki = """{"search":[{"id":"Q1","label":"Wired","description":"American monthly magazine"},
            {"id":"Q2","label":"Wired","description":"2004 film"}]}"""
        val wikidata = io.github.gamesbyian.chunks.media.providers.WikidataProvider()
        val q = (MediaQuerySanitizer.manual(MediaKind.MAGAZINE, "Wired") as MediaQueryDecision.Allowed).query
        assertEquals(MediaKind.MAGAZINE, q.kind)
        val found = wikidata.search(q, FakeMediaHttp().on("www.wikidata.org", body = wiki)) as MediaProviderOutcome.Found
        assertEquals(listOf("Q1"), found.candidates.map { it.ref.externalId })
        val auto = MediaQuerySanitizer.fromRecognition(MediaRecognizer.recognize("Wired.USA.March.2024.pdf"))
        assertEquals(MediaKind.MAGAZINE, (auto as MediaQueryDecision.Allowed).query.kind)
        assertEquals(MediaKind.SOFTWARE, (MediaQuerySanitizer.manual(MediaKind.SOFTWARE, "VLC") as MediaQueryDecision.Allowed).query.kind)
    }

    @Test fun magazineAndSoftwareFilenamesRecognizeTheirKinds() {
        val wired = MediaRecognizer.recognize("Wired.USA.March.2024.pdf")
        assertEquals(MediaKind.MAGAZINE, wired.kind); assertEquals("Wired USA", wired.title)
        val mag = MediaRecognizer.recognize("PC Gamer Magazine UK Issue 400.pdf")
        assertEquals(MediaKind.MAGAZINE, mag.kind); assertEquals("PC Gamer", mag.title)
        assertEquals(MediaKind.BOOK, MediaRecognizer.recognize("Stephen King - Carrie.epub").kind)
        assertEquals(MediaKind.SOFTWARE, MediaRecognizer.recognize("vlc-3.0.20-win64.exe").kind)
    }

    @Test fun gamesAndComicsAreIdentifiedByKindWithoutCrossingIntoFilms() {
        val wiki = """{"search":[
            {"id":"Q16","label":"Half-Life 2","description":"2004 video game developed by Valve"},
            {"id":"Q17","label":"Half-Life 2","description":"2006 film"},
            {"id":"Q18","label":"Half-Life","description":"video game series"}]}"""
        val http = FakeMediaHttp().on("www.wikidata.org", body = wiki)
        val wikidata = io.github.gamesbyian.chunks.media.providers.WikidataProvider()
        val game = (MediaQuerySanitizer.manual(MediaKind.GAME, "Half-Life 2") as MediaQueryDecision.Allowed).query
        val found = wikidata.search(game, http) as MediaProviderOutcome.Found
        assertEquals(listOf("Q16"), found.candidates.map { it.ref.externalId })
        assertEquals(MediaKind.GAME, found.candidates.single().kind)
        val result = service(http, wikidata).lookup(game, consent, online)
        assertEquals(MediaLookupStatus.MATCHED, result.status)
        assertEquals(2004, result.match!!.year)

        val manga = """{"search":[{"id":"Q673","label":"One Piece","description":"Japanese manga series by Eiichiro Oda"},
            {"id":"Q674","label":"One Piece","description":"Japanese anime television series"}]}"""
        val comic = (MediaQuerySanitizer.manual(MediaKind.COMIC, "One Piece") as MediaQueryDecision.Allowed).query
        val c = wikidata.search(comic, FakeMediaHttp().on("www.wikidata.org", body = manga)) as MediaProviderOutcome.Found
        assertEquals(listOf("Q673"), c.candidates.map { it.ref.externalId })
        assertEquals(listOf("Eiichiro Oda"), c.candidates.single().creators)
    }

    @Test fun rateLimitCoolsDownProviderAndHonorsRetryAfter() {
        val http = FakeMediaHttp().on("musicbrainz.org", status = 503, headers = mapOf("Retry-After" to "20"))
        val s = service(http, MusicBrainzProvider())
        val r1 = s.lookup(rec("Radiohead - OK Computer (1997) [FLAC]"), consent, online)
        assertEquals(MediaLookupStatus.PROVIDER_COOLDOWN, r1.status); assertEquals(clock.now + 20_000, r1.retryNotBeforeMs)
        val r2 = s.lookup(rec("Radiohead - OK Computer (1997) [FLAC]"), consent, online)
        assertEquals(MediaLookupStatus.PROVIDER_COOLDOWN, r2.status); assertEquals(1, http.requests.size)
        clock.now += 21_000
        http.routes.clear(); http.on("musicbrainz.org", body = fixture("mb-releasegroup-search-ok-computer.json"))
        val q = (MediaQuerySanitizer.manual(MediaKind.MUSIC_ALBUM, "OK Computer", creator = "Radiohead") as MediaQueryDecision.Allowed).query
        val r3 = s.lookup(q, consent, online)
        assertEquals(MediaLookupStatus.MATCHED, r3.status); assertEquals(2, http.requests.count { !it.contains("inc=genres") })
    }

    @Test fun positiveAndNegativeResultsAreCachedAndPersisted() {
        val dir = Files.createTempDirectory("media-cache").toFile()
        val file = dir.resolve("queries.json")
        val http = FakeMediaHttp().on("/search/shows?q=Babylon", body = fixture("tvmaze-search-babylon5.json"))
            .on("/search/shows", body = "[]")
        val s = service(http, TvMazeProvider(), cache = FileMediaQueryCache(file))
        val q = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Babylon 5", year = 1993) as MediaQueryDecision.Allowed).query
        assertEquals(MediaLookupStatus.MATCHED, s.lookup(q, consent, online).status)
        val miss = rec("Nothing.Here.S01E01.mkv")
        assertEquals(MediaLookupStatus.NOT_FOUND, s.lookup(miss, consent, online).status)
        assertEquals(2, http.requests.size)
        // New process: persisted cache answers both without network.
        val again = service(http, TvMazeProvider(), cache = FileMediaQueryCache(file))
        val cached = again.lookup(q, consent, online)
        assertEquals(MediaLookupStatus.MATCHED, cached.status); assertTrue(cached.attempts.single().fromCache)
        assertEquals(MediaLookupStatus.NOT_FOUND, again.lookup(miss, consent, online).status)
        assertEquals(2, http.requests.size)
        // Negative cache expires and rechecks.
        clock.now += MediaEnrichmentService.NOT_FOUND_TTL_MS + 1
        again.lookup(miss, consent, online)
        assertEquals(3, http.requests.size)
    }

    @Test fun persistedQueryAnswersFitTheReadBudgetAndRestoreInObservationOrder() {
        val dir = Files.createTempDirectory("media-cache-budget").toFile()
        try {
            val file = dir.resolve("queries.json")
            fun entry(id: String, overview: String) = CachedLookup(
                MediaMetadataCacheReceipt(
                    MediaMetadataCacheKey("tvmaze", "query", id),
                    revision = 1, normalizedSchemaVersion = 1, observedAtMs = 0, expiresAtMs = 10,
                    state = MediaMetadataReceiptState.VERIFIED,
                ),
                listOf(MediaCandidate(
                    MediaMetadataCacheKey("tvmaze", "show", id),
                    MediaKind.TV_SERIES, id, overview = overview,
                    attribution = MediaAttribution("TVmaze", "CC BY-SA", null),
                )),
            )
            val oldest = entry("oldest", "界".repeat(700_000))
            val middle = entry("middle", "a".repeat(2_100_000))
            val latest = entry("latest", "Small answer")
            val tooLarge = entry("too-large", "界".repeat(1_400_000))
            FileMediaQueryCache(file).putAll(listOf(oldest, middle, latest, tooLarge))

            assertTrue(file.length() in 2_100_000L..4_000_000L)
            val reopened = FileMediaQueryCache(file)
            assertEquals(2, reopened.size)
            assertEquals(middle, reopened.get(middle.receipt.key))
            assertEquals(latest, reopened.get(latest.receipt.key))
            val limited = FileMediaQueryCache(file, maxEntries = 1)
            assertEquals(1, limited.size)
            assertEquals(latest, limited.get(latest.receipt.key))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun densePersistedQueryAnswersUseTheSnapshotBudget() {
        val dir = Files.createTempDirectory("media-cache-dense").toFile()
        try {
            val file = dir.resolve("queries.json")
            val entries = (1..600).map { n ->
                val receipt = MediaMetadataCacheReceipt(MediaMetadataCacheKey("tvmaze", "query", "$n"),
                    1, 1, n.toLong(), 1_000, MediaMetadataReceiptState.VERIFIED)
                val candidates = (1..3).map { match ->
                    MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", "$n-$match"),
                        MediaKind.TV_SERIES, "Series $n", attribution = MediaAttribution("TVmaze", "CC BY-SA", null))
                }
                CachedLookup(receipt, candidates)
            }
            FileMediaQueryCache(file).putAll(entries)
            val reopened = FileMediaQueryCache(file)
            assertEquals(entries.size, reopened.size)
            assertEquals(entries, entries.map { reopened.get(it.receipt.key) })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedStreamPublicationPreservesTheExistingSnapshot() {
        val dir = Files.createTempDirectory("media-cache-publication").toFile()
        try {
            val file = dir.resolve("queries.json")
            MediaFiles.atomicWrite(file, """{"v":1,"entries":[]}""")
            assertThrows(IOException::class.java) {
                MediaFiles.atomicWrite(file) { output ->
                    output.write("""{"v":1,"entries":[""".toByteArray())
                    throw IOException("Fixture interrupted the staging writer")
                }
            }
            assertEquals("""{"v":1,"entries":[]}""", file.readText())
            assertEquals(listOf(file.name), dir.list()?.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun offlineUsesCacheOrReportsOffline() {
        val http = FakeMediaHttp().on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
        val s = service(http, TvMazeProvider())
        val q = (MediaQuerySanitizer.manual(MediaKind.TV_SERIES, "Babylon 5", year = 1993) as MediaQueryDecision.Allowed).query
        s.lookup(q, consent, online)
        clock.now += MediaEnrichmentService.FOUND_TTL_MS + 1
        val off = MediaNetworkState(online = false, metered = false)
        val stale = s.lookup(q, consent, off)
        assertEquals(MediaLookupStatus.MATCHED, stale.status); assertEquals("Found (cached, offline)", stale.attempts.single().outcome)
        assertEquals(MediaLookupStatus.OFFLINE, s.lookup(rec("Other.Show.S01E01.mkv"), consent, off).status)
    }

    @Test fun unauthorizedPausesProviderUntilReset() {
        val http = FakeMediaHttp().on("themoviedb", status = 401)
        val s = service(http, TmdbProvider { "0123456789abcdef0123456789abcdef" })
        val first = s.lookup(rec("Heat.1995.1080p.mkv"), consent, online)
        assertEquals(MediaLookupStatus.NO_PROVIDER, first.status)
        assertTrue("A rejected provider key is not evidence that the title was absent", first.message.contains("key"))
        val second = s.lookup(rec("Heat.1995.1080p.BluRay.mkv"), consent, online)
        assertEquals(MediaLookupStatus.NO_PROVIDER, second.status)
        assertEquals("Paused: check provider key", second.attempts.single().outcome)
        assertEquals("Paused credentials must not generate repeated HTTP", 1, http.requests.size)
        s.resetProviderPause("tmdb")
        http.routes.clear()
        http.on("api.themoviedb.org/3/search/movie", body = """
            {"results":[{"id":949,"title":"Heat","release_date":"1995-12-15","adult":false,"poster_path":"/heat.jpg"}]}
        """.trimIndent())
        // The SAME title can now match. No false negative receipt from the 401 may block it.
        val recovered = s.lookup(rec("Heat.1995.1080p.mkv"), consent, online)
        assertEquals(MediaLookupStatus.MATCHED, recovered.status)
        assertEquals("949", recovered.match!!.ref.externalId)
        assertEquals(2, http.requests.count { !it.contains("credits") })
    }

    @Test fun moviesWithoutUserKeyReportNoProvider() {
        val r = service(FakeMediaHttp(), TvMazeProvider(), TmdbProvider { null }).lookup(rec("Heat.1995.1080p.mkv"), consent, online)
        assertEquals(MediaLookupStatus.NO_PROVIDER, r.status); assertTrue(r.message.contains("key"))
    }

    @Test fun disabledProvidersAreNeverCalled() {
        val http = FakeMediaHttp()
        val r = service(http, OpenLibraryProvider()).lookup(rec("Frank Herbert - Dune.epub"), consent.copy(disabledProviders = setOf("openlibrary")), online)
        assertEquals(MediaLookupStatus.NO_PROVIDER, r.status); assertTrue(http.requests.isEmpty())
    }

    @Test fun bookLookupMatchesAuthorAndTitle() {
        val http = FakeMediaHttp().on("search.json", body = fixture("ol-search-dune.json"))
        val r = service(http, OpenLibraryProvider()).lookup(rec("Frank Herbert - Dune.epub"), consent, online)
        assertEquals(MediaLookupStatus.MATCHED, r.status); assertEquals("OL893414W", r.match!!.ref.externalId)
        assertTrue(http.requests.single { it.contains("search.json") }.contains("title=Dune&author=Frank%20Herbert"))
    }

    @Test fun forbiddenFromKeylessProviderIsTemporaryCooldownNotKeyPause() {
        val http = FakeMediaHttp().on("api.tvmaze.com", status = 403)
        val s = service(http, TvMazeProvider())
        val r = s.lookup(rec("Babylon.5.S02E07.mkv"), consent, online)
        assertEquals(MediaLookupStatus.PROVIDER_COOLDOWN, r.status)
        assertEquals("Access refused; will retry later", r.attempts.single().outcome)
        clock.now += 10 * 60_000L + 1
        http.routes.clear(); http.on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
            .on("/shows/475/episodebynumber", body = fixture("tvmaze-episode-475-s02e07.json")).on("/shows/57926/", status = 404)
        assertEquals(MediaLookupStatus.MATCHED, s.lookup(rec("Babylon.5.S02E07.mkv"), consent, online).status)
    }
}
