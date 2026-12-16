package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.MediaRelationIndex
import io.github.gamesbyian.chunks.model.MediaRelationKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaRelationBridgeTest {
    private val attr = MediaAttribution("TVmaze", "CC BY-SA 4.0", null)
    private fun key(env: String, n: Int) = UnifiedTransferKey.of(EnvironmentId(env), "%040x".format(n))
    private fun episode(show: String, s: Int, e: Int, title: String = "Babylon 5") =
        MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", show), MediaKind.TV_EPISODE, title, season = s, episode = e, attribution = attr)
    private fun assigned(k: UnifiedTransferKey, c: MediaCandidate, st: MediaAssignmentState = MediaAssignmentState.AUTOMATIC) =
        k to TransferMediaAssignment(MediaTransferKey.of(k), st, c)

    @Test fun confirmedEpisodesBecomeAdjacentAndSameSeriesRelations() {
        val e7 = key("local", 1); val e8 = key("rtorrent:a", 2); val other = key("local", 3); val suggested = key("local", 4)
        val members = MediaRelationBridge.members(listOf(
            assigned(e7, episode("475", 2, 7)), assigned(e8, episode("475", 2, 8), MediaAssignmentState.CHOSEN_BY_USER),
            // Same title, different provider identity (TVmaze 57926): must never relate by title.
            assigned(other, episode("57926", 2, 8)),
            assigned(suggested, episode("475", 2, 9), MediaAssignmentState.SUGGESTED)))
        assertEquals(4, members.size)
        assertTrue(members.single { it.key == suggested }.members.isEmpty())
        val index = MediaRelationIndex.build(members)
        val related = index.similar(e7, setOf(e7, e8, other, suggested))
        assertEquals(listOf(e8), related.map { it.key })
        assertTrue(related.single().evidence.any { it.kind == MediaRelationKind.ADJACENT_EPISODE || it.kind == MediaRelationKind.SAME_SERIES })
    }

    @Test fun sameShowFromDifferentProvidersRelatesOnlyThroughStatedExternalIds() {
        val imdb = MediaMetadataCacheKey("imdb", "title", "tt0105946")
        val tvmazeEp = episode("475", 2, 7).copy(crossReferences = listOf(imdb, MediaMetadataCacheKey("thetvdb", "series", "70726")))
        val tmdbEp = MediaCandidate(MediaMetadataCacheKey("tmdb", "tv", "3137"), MediaKind.TV_EPISODE, "Babylon 5", season = 2, episode = 8,
            attribution = MediaAttribution("TMDB", "TMDB", null), crossReferences = listOf(MediaMetadataCacheKey("thetvdb", "series", "70726")))
        val anime = MediaCandidate(MediaMetadataCacheKey("anilist", "anime", "1"), MediaKind.TV_SERIES, "X", attribution = attr,
            crossReferences = listOf(MediaMetadataCacheKey("myanimelist", "anime", "1")))
        val mal = MediaCandidate(MediaMetadataCacheKey("anilist", "anime", "2"), MediaKind.TV_SERIES, "X 2", attribution = attr,
            crossReferences = listOf(MediaMetadataCacheKey("myanimelist", "anime", "1")))
        val a = key("local", 51); val b = key("rtorrent:a", 52); val c = key("local", 53); val d = key("local", 54); val e = key("local", 55)
        val sameTitleOnly = MediaCandidate(MediaMetadataCacheKey("tmdb", "tv", "999"), MediaKind.TV_EPISODE, "Babylon 5", season = 2, episode = 8,
            attribution = attr)
        val index = MediaRelationIndex.build(MediaRelationBridge.members(listOf(assigned(a, tvmazeEp), assigned(b, tmdbEp),
            assigned(c, anime), assigned(d, mal), assigned(e, sameTitleOnly))))
        val related = index.similar(a, setOf(a, b, c, d, e))
        assertEquals(listOf(b), related.map { it.key })
        assertEquals(MediaRelationKind.ADJACENT_EPISODE, related.single().strongestRelation)
        assertEquals(1 to 1, related.single().matchedMembers to related.single().observedMembers)
        assertTrue("Per-season anime ids are not equivalence", index.similar(c, setOf(c, d)).isEmpty())
    }

    @Test fun filmsInTheSameProviderCollectionAreTheSameSeries() {
        val tmdb = MediaAttribution("TMDB", "TMDB", null)
        val col = MediaCreatorRef("tmdb:collection:422837", "Blade Runner Collection")
        fun film(id: String, title: String, fr: MediaCreatorRef?) =
            MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", id), MediaKind.MOVIE, title, attribution = tmdb, franchise = fr)
        val a = key("local", 41); val b = key("rtorrent:a", 42); val c = key("local", 43); val d = key("local", 44)
        val related = MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            assigned(a, film("78", "Blade Runner", col)), assigned(b, film("335984", "Blade Runner 2049", col)),
            assigned(c, film("1", "Other", null)),
            // A collection id from another provider's namespace is not trusted on a TMDB film.
            assigned(d, film("2", "Imposter", MediaCreatorRef("wikidata:collection:Q1", "Blade Runner Collection")))))).similar(a, setOf(a, b, c, d))
        assertEquals(listOf(b), related.map { it.key })
        assertEquals(MediaRelationKind.SAME_SERIES, related.single().evidence.single().kind)
    }

    @Test fun tvmazeCastRelatesDifferentShowsAndEpisodeWritersStayOnTheEpisode() {
        val actor = MediaCreatorRef("tvmaze:cast:25300", "Bruce Boxleitner")
        val b5 = key("local", 31); val other = key("rtorrent:a", 32); val writerEp = key("local", 33)
        val related = MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            assigned(b5, episode("475", 1, 1).copy(creatorRefs = listOf(actor))),
            assigned(other, MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", "999"), MediaKind.TV_SERIES, "Scarecrow",
                creatorRefs = listOf(actor), attribution = attr)),
            // An actor ref on a non-TVmaze identity is not trusted.
            assigned(writerEp, MediaCandidate(MediaMetadataCacheKey("tmdb", "tv", "1"), MediaKind.TV_SERIES, "X",
                creatorRefs = listOf(actor), attribution = attr))))).similar(b5, setOf(b5, other, writerEp))
        assertEquals(listOf(other), related.map { it.key })
        assertTrue(related.single().evidence.any { it.kind == MediaRelationKind.SHARED_ACTOR })
    }

    @Test fun providerIdentifiedArtistsAndAuthorsRelateDifferentWorksButNamesAloneNeverDo() {
        val mb = MediaAttribution("MusicBrainz", "CC0", null)
        val radiohead = MediaCreatorRef("musicbrainz:artist:a74b1b7f-71a5-4011-9441-d0b5e4122711", "Radiohead")
        fun album(id: String, title: String, refs: List<MediaCreatorRef>) = MediaCandidate(
            MediaMetadataCacheKey("musicbrainz", "release-group", id), MediaKind.MUSIC_ALBUM, title,
            creators = refs.map { it.name }.ifEmpty { listOf("Radiohead") }, creatorRefs = refs, attribution = mb)
        val ok = key("local", 21); val kid = key("rtorrent:a", 22); val namesOnly = key("local", 23)
        val members = MediaRelationBridge.members(listOf(
            assigned(ok, album("b1392450-e666-3926-a536-22c65f834433", "OK Computer", listOf(radiohead))),
            assigned(kid, album("8b8a38a9-a290-4560-84f6-3d4466e8d791", "Kid A", listOf(radiohead))),
            assigned(namesOnly, album("0b6b4ba0-d36f-47bd-b4ea-6a5b91842d29", "Pablo Honey", emptyList()))))
        val related = MediaRelationIndex.build(members).similar(ok, setOf(ok, kid, namesOnly))
        assertEquals(listOf(kid), related.map { it.key })
        assertEquals(MediaRelationKind.SAME_ARTIST, related.single().strongestRelation)
        assertEquals("Radiohead", related.single().evidence.first().name)

        val ol = MediaAttribution("Open Library", "CC0", null)
        val king = MediaCreatorRef("openlibrary:author:OL2162284A", "Stephen King")
        fun book(w: String, t: String) = MediaCandidate(MediaMetadataCacheKey("openlibrary", "work", w), MediaKind.BOOK, t,
            creatorRefs = listOf(king), attribution = ol)
        val carrie = key("local", 31); val it = key("local", 32)
        val books = MediaRelationIndex.build(MediaRelationBridge.members(listOf(assigned(carrie, book("OL81633W", "Carrie")),
            assigned(it, book("OL81613W", "It")))))
        assertEquals(MediaRelationKind.SHARED_WRITER, books.similar(carrie, setOf(carrie, it)).single().strongestRelation)
        // A role is only trusted from its own provider and kind: an author ID on an album adds nothing.
        assertTrue(MediaRelationBridge.members(ok, assigned(ok, album("b1392450-e666-3926-a536-22c65f834433", "OK Computer",
            listOf(king))).second).members.single().credits.isEmpty())
    }

    @Test fun providerCreatorIdentitiesAreParsedAlignedAndPersisted() {
        val fixture = javaClass.classLoader!!.getResource("media-fixtures/mb-releasegroup-search-ok-computer.json")!!.readText()
        val found = io.github.gamesbyian.chunks.media.providers.MusicBrainzProvider().search(
            (MediaQuerySanitizer.manual(MediaKind.MUSIC_ALBUM, "OK Computer") as MediaQueryDecision.Allowed).query,
            FakeMediaHttp().on("musicbrainz.org", body = fixture)) as MediaProviderOutcome.Found
        assertEquals("musicbrainz:artist:a74b1b7f-71a5-4011-9441-d0b5e4122711", found.candidates.first().creatorRefs.single().id)
        val various = """{"release-groups":[{"id":"11111111-2222-3333-4444-555555555555","title":"Hits","artist-credit":[
            {"name":"Various Artists","artist":{"id":"89ad4ac3-39f7-470e-963a-56509c546377","name":"Various Artists"}}]}]}"""
        val v = io.github.gamesbyian.chunks.media.providers.MusicBrainzProvider().search(
            (MediaQuerySanitizer.manual(MediaKind.MUSIC_ALBUM, "Hits") as MediaQueryDecision.Allowed).query,
            FakeMediaHttp().on("musicbrainz.org", body = various)) as MediaProviderOutcome.Found
        assertTrue("Various Artists never becomes a shared artist", v.candidates.single().creatorRefs.isEmpty())

        fun refs(json: String) = io.github.gamesbyian.chunks.media.providers.OpenLibraryProvider.authorRefs(Json.parse(json))
        assertEquals(listOf(MediaCreatorRef("openlibrary:author:OL2162284A", "Stephen King")),
            refs("""{"author_key":["OL2162284A"],"author_name":["Stephen King"]}"""))
        assertTrue("Misaligned arrays add no identity", refs("""{"author_key":["OL1A","OL2A"],"author_name":["A"]}""").isEmpty())
        assertTrue(refs("""{"author_key":["../x"],"author_name":["A"]}""").isEmpty())

        val c = found.candidates.first()
        assertEquals(c.creatorRefs, MediaCodec.candidate(Json.parse(MediaCodec.candidate(c).encode()))!!.creatorRefs)
    }

    @Test fun unconfirmedOrCategoryOnlyContributesNoMediaFacetsButKeepsExactIdentity() {
        val k = key("local", 9)
        val same = key("rtorrent:a", 9)
        val unrelated = key("local", 10)
        assertTrue(MediaRelationBridge.members(k, null).members.isEmpty())
        assertTrue(MediaRelationBridge.members(k, TransferMediaAssignment(MediaTransferKey.of(k), MediaAssignmentState.CATEGORY_ART_BY_USER,
            episode("475", 1, 1))).members.isEmpty())
        assertTrue(MediaRelationBridge.members(k, assigned(unrelated, episode("475", 1, 1)).second).members.isEmpty())
        assertTrue(MediaRelationBridge.members(k, assigned(k, episode("475", -1, 1)).second).members.isEmpty())
        val movie = MediaCandidate(MediaMetadataCacheKey("tmdb", "movie", "949"), MediaKind.MOVIE, "Heat", 1995, attribution = attr)
        assertEquals("tmdb:movie:949", MediaRelationBridge.members(k, TransferMediaAssignment(MediaTransferKey.of(k),
            MediaAssignmentState.AUTOMATIC, movie)).members.single().workId)

        val index = MediaRelationIndex.build(MediaRelationBridge.members(listOf(
            k to null, assigned(same, episode("475", 1, 1), MediaAssignmentState.SUGGESTED),
            assigned(unrelated, episode("475", 1, 1), MediaAssignmentState.SUGGESTED))))
        val visible = setOf(k, same, unrelated)
        val related = index.similar(k, visible).single()
        assertEquals(same, related.key)
        assertEquals(MediaRelationKind.SAME_TORRENT, related.strongestRelation)
        assertEquals(0, related.observedMembers)
        assertTrue(index.similar(k, visible - same).isEmpty())
        assertTrue(index.similar(k, visible, sameEnvironmentOnly = true).isEmpty())
        assertTrue(index.similar(k, visible - k).isEmpty())
        assertFalse(index.similar(same, visible).isEmpty())
    }
}
