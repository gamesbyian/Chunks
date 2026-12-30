package io.github.gamesbyian.chunks.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import io.github.gamesbyian.chunks.media.artwork.ArtworkDiskCache
import io.github.gamesbyian.chunks.media.artwork.ArtworkRepository
import io.github.gamesbyian.chunks.media.providers.TvMazeProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class TransferMediaControllerTest {
    private val clock = FakeClock()
    private var settings = MediaPrivacySettings(onlineLookupConsent = false) // Explicit opt-out fixture; production default is ON.
    private val dir: File = Files.createTempDirectory("media").toFile()
    private val local = MediaTransferKey.of(UnifiedTransferKey.of(EnvironmentId("local"), "a".repeat(40)))
    private val server = MediaTransferKey.of(UnifiedTransferKey.of(EnvironmentId("rtorrent:seedbox-2"), "a".repeat(40)))
    private val name = "Babylon.5.S02E07.Soul.Mates.1080p.WEB-DL.mkv"

    private fun jpeg(): ByteArray {
        val b = Bitmap.createBitmap(680, 1000, Bitmap.Config.ARGB_8888); Canvas(b).drawColor(Color.BLUE)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    private val http = FakeMediaHttp().on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
        .on("/shows/475/episodebynumber?season=2&number=7", body = fixture("tvmaze-episode-475-s02e07.json"))
        .on("/shows/57926/episodebynumber", status = 404)
        .onBytes("static.tvmaze.com", jpeg(), headers = mapOf("Content-Type" to "image/jpeg"))

    private fun controller(httpOverride: MediaHttp = http,
                           artDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined,
                           assignmentStore: (() -> TransferMediaAssignmentStore)? = null,
                           owner: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)): TransferMediaController {
        val tv = TvMazeProvider()
        val service = MediaEnrichmentService(listOf(tv), httpOverride, FileMediaQueryCache(File(dir, "q.json")), { clock.now }, clock::sleep)
        return TransferMediaController(service,
            ArtworkRepository(httpOverride, ArtworkDiskCache(File(dir, "art")), hostPolicyFor = { tv.info.artworkHostPolicy }, memoryBytes = 4_000_000),
            assignmentStore ?: { FileTransferMediaAssignmentStore(File(dir, "assign.json")) },
            { settings }, { MediaNetworkState(true, false) },
            owner, Dispatchers.Unconfined, artDispatcher, { clock.now },
            automationStoreFactory = { FileMediaAutomationPreferences(File(dir, "automation.json")) })
    }

    @Test fun assignmentViewsShareAReadAndReleaseTheLastProjection() = runBlocking {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val backing = InMemoryTransferMediaAssignmentStore().apply {
            put(TransferMediaAssignment(local, MediaAssignmentState.CATEGORY_ART_BY_USER, categoryOverride = MediaKind.MOVIE))
        }
        val counted = object : TransferMediaAssignmentStore by backing {
            override fun all(): List<TransferMediaAssignment> {
                reads.incrementAndGet()
                return backing.all()
            }
        }
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val view = controller(assignmentStore = { counted }, owner = owner).chosenKindView
            assertEquals(0, reads.get())
            val reader = launch(start = CoroutineStart.UNDISPATCHED) { view.collect {} }
            try {
                val expected = mapOf(local to MediaKind.MOVIE)
                assertEquals(expected, withTimeout(5_000) { view.first { it.isNotEmpty() } })
                assertEquals(expected, withTimeout(5_000) { view.first() })
                assertEquals(1, reads.get())
            } finally {
                reader.cancelAndJoin()
            }
            withTimeout(5_000) {
                while (view.value.isNotEmpty()) delay(5)
            }
        } finally {
            owner.cancel()
        }
        assertTrue(http.requests.isEmpty())
    }

    @Test fun failedResetKeepsTheImportedArtworkAndCanBeRetried() {
        val file = File(dir, "assign.json")
        val c = controller()
        val displayed = c.observe(local, name)
        c.importUserImage(local, jpeg())
        val before = requireNotNull(displayed.value.assignment)
        assertNotNull(before.userArtwork)
        val good = File(dir, "last-good.json")
        assertTrue(file.renameTo(good))
        assertTrue(file.mkdir())
        File(file, "occupied").writeText("keep")

        c.reset(local)
        assertEquals(before, displayed.value.assignment)
        assertEquals(before, FileTransferMediaAssignmentStore(good).get(local))
        assertFalse(displayed.value.busy)
        assertNotNull(displayed.value.message)
        assertTrue(c.canUndo(local))

        assertTrue(file.deleteRecursively())
        assertTrue(good.renameTo(file))
        val reopened = controller()
        val reopenedState = reopened.observe(local, name)
        assertEquals(before.userArtwork, reopenedState.value.userArtwork)
        assertNotNull(reopenedState.value.artwork)
        c.reset(local)
        assertNull(displayed.value.assignment)
        assertNull(FileTransferMediaAssignmentStore(file).get(local))
    }

    @Test fun offlineCollectionHintsRespectExclusionAfterReopenWithoutProviderAccess() {
        val c = controller()
        val name = "Babylon.5.S02E07.Soul.Mates.1080p.WEB-DL.mkv"
        assertEquals("Babylon 5", c.collectionHint(local, name)?.title)
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        assertNull(controller().collectionHint(local, name))
        assertEquals("Babylon 5", c.collectionHint(server, name)?.title)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun similarUsesPersistedPreferencesAndExactVisibleHashWithoutAnObserver() = kotlinx.coroutines.runBlocking {
        val source = UnifiedTransferKey.of(EnvironmentId("local"), "a".repeat(40))
        val duplicate = UnifiedTransferKey.of(EnvironmentId("rtorrent:seedbox-2"), source.infoHash)
        val unrelated = (1..TransferMediaController.MAX_SIMILAR_INVENTORY).map {
            UnifiedTransferKey.of(source.environment, "%040x".format(it))
        }
        val backing = InMemoryTransferMediaAssignmentStore()
        val reads = mutableListOf<MediaTransferKey>()
        val counted = object : TransferMediaAssignmentStore by backing {
            override fun get(key: MediaTransferKey): TransferMediaAssignment? {
                reads += key
                return backing.get(key)
            }
        }
        settings = settings.copy(onlineLookupConsent = true, automaticLookup = true,
            showSimilarTransfers = false, similarSameEnvironmentOnly = true)
        val c = controller(assignmentStore = { counted })
        assertFalse(c.presentation.value.showSimilarTransfers)
        assertTrue(c.presentation.value.similarSameEnvironmentOnly)
        val visible = listOf(source) + unrelated + duplicate
        assertTrue(c.similarFor(source, visible).isEmpty())
        assertTrue(reads.isEmpty())

        settings = settings.copy(showSimilarTransfers = true)
        c.onSettingsChanged()
        assertTrue(c.similarFor(source, visible).isEmpty())
        reads.clear()
        settings = settings.copy(similarSameEnvironmentOnly = false)
        c.onSettingsChanged()
        assertTrue(c.similarFor(source, visible.drop(1)).isEmpty())
        assertTrue(reads.isEmpty())
        val begin = System.nanoTime()
        val exact = c.similarFor(source, visible).single()
        val elapsed = (System.nanoTime() - begin) / 1_000_000.0
        assertEquals(duplicate, exact.key)
        assertEquals(io.github.gamesbyian.chunks.model.MediaRelationKind.SAME_TORRENT, exact.strongestRelation)
        assertEquals(listOf(MediaTransferKey.of(source)), reads)
        println("CHUNKS_SIMILAR_QUERY unclassified_5002 elapsed_ms=$elapsed assignment_reads=${reads.size}")
        assertTrue(http.requests.isEmpty())
    }

    @Test fun similarConfirmedSourceReadsOnlyBoundedAuthorizedAssignments() = kotlinx.coroutines.runBlocking {
        val source = UnifiedTransferKey.of(EnvironmentId("local"), "a".repeat(40))
        val duplicate = UnifiedTransferKey.of(EnvironmentId("rtorrent:seedbox-2"), source.infoHash)
        val hidden = UnifiedTransferKey.of(EnvironmentId("rtorrent:locked"), source.infoHash)
        val others = (1..TransferMediaController.MAX_SIMILAR_INVENTORY).map {
            UnifiedTransferKey.of(source.environment, "%040x".format(it))
        }
        val attr = MediaAttribution("TVmaze", "CC BY-SA 4.0", null)
        val match = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_EPISODE, "Babylon 5", season = 2, episode = 7, attribution = attr)
        val backing = InMemoryTransferMediaAssignmentStore()
        for (key in listOf(source, hidden) + others.take(10)) {
            backing.put(TransferMediaAssignment(MediaTransferKey.of(key), MediaAssignmentState.CHOSEN_BY_USER, match))
        }
        val reads = mutableListOf<MediaTransferKey>()
        val counted = object : TransferMediaAssignmentStore by backing {
            override fun get(key: MediaTransferKey): TransferMediaAssignment? {
                reads += key
                return backing.get(key)
            }
        }
        val c = controller(assignmentStore = { counted })
        val begin = System.nanoTime()
        val result = c.similarFor(source, listOf(source) + others + duplicate)
        val elapsed = (System.nanoTime() - begin) / 1_000_000.0
        assertEquals(duplicate, result.first().key)
        assertTrue(result.none { it.key == hidden })
        assertEquals(TransferMediaController.MAX_SIMILAR_INVENTORY, reads.size)
        assertEquals(reads.size, reads.toSet().size)
        assertFalse(MediaTransferKey.of(hidden) in reads)
        assertTrue(result.drop(1).any { it.key == others.first() })
        println("CHUNKS_SIMILAR_QUERY confirmed_5002 elapsed_ms=$elapsed assignment_reads=${reads.size}")
        assertTrue(http.requests.isEmpty())
    }

    @Test fun displayingNeverCallsNetworkAndShowsCategoryArt() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false) // consent alone does not auto-lookup
        val s = controller().observe(local, name).value
        assertTrue(http.requests.isEmpty())
        assertEquals(MediaKind.TV_EPISODE, s.displayKind); assertEquals(MediaAssignmentState.NOT_LOOKED_UP, s.state); assertNull(s.artwork)
    }

    @Test fun explicitLookupMatchesFetchesArtworkAndPersists() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller()
        val flow = c.observe(local, name)
        c.lookup(local)
        val s = flow.value
        assertEquals(MediaAssignmentState.AUTOMATIC, s.state)
        assertEquals("Babylon 5", s.match!!.title); assertEquals("Soul Mates", s.match!!.episodeTitle)
        assertNotNull(s.artwork); assertTrue(s.artwork!!.height >= s.artwork!!.width)
        // Same hash on another server is an independent transfer: no assignment leaks across.
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, c.observe(server, name).value.state)
        // New process: assignment and artwork restored from disk without any network.
        val before = http.requests.size
        val restored = controller().observe(local, name).value
        assertEquals(MediaAssignmentState.AUTOMATIC, restored.state); assertNotNull(restored.artwork)
        assertEquals(before, http.requests.size)
    }

    @Test fun lookupWithoutConsentSendsNothing() {
        val c = controller(); val flow = c.observe(local, name)
        c.lookup(local)
        assertTrue(http.requests.isEmpty()); assertEquals(MediaAssignmentState.NOT_LOOKED_UP, flow.value.state)
        assertTrue(flow.value.message!!.contains("off"))
    }

    @Test fun userChoiceWinsOverLaterLookupsAndResetRestoresAutomatic() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val flow = c.observe(local, name)
        val other = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "57926"), MediaKind.TV_SERIES,
            "Babylon 5", attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null))
        c.choose(local, other)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, flow.value.state)
        c.lookup(local)
        assertEquals("57926", flow.value.match!!.ref.externalId) // never overwritten by automatic lookup
        // Only the chosen show's own episode details were asked for; the lookup searched nothing.
        assertTrue(http.requests.all { it.contains("/shows/57926/") })
        c.reset(local)
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, flow.value.state)
        c.lookup(local)
        assertEquals("475", flow.value.match!!.ref.externalId)
    }

    @Test fun categoryArtChoiceAndAdultSafety() {
        val c = controller(); val flow = c.observe(local, name)
        c.useCategoryArt(local, MediaKind.DOCUMENT)
        assertEquals(MediaKind.DOCUMENT, flow.value.displayKind); assertEquals(MediaAssignmentState.CATEGORY_ART_BY_USER, flow.value.state)
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val adultKey = MediaTransferKey("local|" + "b".repeat(40))
        val adult = c.observe(adultKey, "Something.XXX.1080p.mp4")
        c.lookup(adultKey)
        assertEquals(MediaKind.ADULT, adult.value.displayKind); assertNull(adult.value.match)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun automaticLookupForVisibleTransfersOnlyWhenOptedIn() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val s = controller().observe(local, name).value
        assertEquals(MediaAssignmentState.AUTOMATIC, s.state)
    }

    @Test fun aCategoryTurnedOffIsNotIdentifiedAutomaticallyButStillOnRequest() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true, automaticOffFamilies = setOf("tv"))
        val c = controller()
        val tv = c.observe(local, name)
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, tv.value.state)
        assertTrue(http.requests.isEmpty())
        assertEquals("Automatic identification switched off for this category in Options", tv.value.automaticMessage)
        c.lookup(local)
        assertEquals("An explicit lookup still works", MediaAssignmentState.AUTOMATIC, tv.value.state)
        settings = settings.copy(automaticOffFamilies = emptySet())
        c.onSettingsChanged()
        assertEquals(MediaAssignmentState.AUTOMATIC, c.observe(server, name).value.state)
    }

    @Test fun enablingAutomaticLookupRescansAlreadyObservedTransfersAcrossEnvironments() {
        val c = controller()
        val local = c.observe(local, name)
        val remote = c.observe(server, name)
        assertTrue(http.requests.isEmpty())
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        c.onSettingsChanged()
        assertEquals(MediaAssignmentState.AUTOMATIC, local.value.state)
        assertEquals(MediaAssignmentState.AUTOMATIC, remote.value.state)
    }

    @Test fun disablingAutomaticLookupDoesNotSendRequestsForNewTransfers() {
        settings = MediaPrivacySettings(onlineLookupConsent = false, automaticLookup = true)
        val c = controller()
        c.observe(local, name)
        assertTrue(http.requests.isEmpty())
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        c.onSettingsChanged()
        c.observe(server, name)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun revisedMovieTitleRecoversFromOriginalMissAndLowConfidenceOriginalCandidate() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings()
            val tmdb = io.github.gamesbyian.chunks.media.providers.TmdbProvider {
                "0123456789abcdef0123456789abcdef"
            }
            val result = """{"results":[{"id":199,"title":"Star Trek: First Contact",
                "release_date":"1996-11-22","poster_path":"/contact.jpg"}]}"""
            val empty = """{"results":[]}"""
            val release = "Star Trek VIII First Contact 1996 m1080p BluRay x264"
            for (originalFound in listOf(false, true)) {
                val wire = FakeMediaHttp().on("query=Star%20Trek%20VIII%20First%20Contact", body = if (originalFound) result else empty)
                    .on("query=Star%20Trek%20First%20Contact", body = if (originalFound) empty else result)
                    .onBytes("image.tmdb.org", jpeg(), headers = mapOf("Content-Type" to "image/jpeg"))
                val cache = InMemoryMediaQueryCache()
                val service = MediaEnrichmentService(listOf(tmdb), wire, cache, { clock.now }, clock::sleep)
                val recognition = MediaRecognizer.recognize(release)
                val query = (MediaQuerySanitizer.fromRecognition(recognition) as MediaQueryDecision.Allowed).query
                // Simulates the cached response and unresolved assignment written by the previous strategies.
                service.lookup(query, settings, MediaNetworkState(true, false))
                val assignments = InMemoryTransferMediaAssignmentStore()
                assignments.put(TransferMediaAssignment(server,
                    if (originalFound) MediaAssignmentState.SUGGESTED else MediaAssignmentState.COULDNT_IDENTIFY,
                    lastStatus = if (originalFound) MediaLookupStatus.NEEDS_REVIEW else MediaLookupStatus.NOT_FOUND,
                    recognizerVersion = 1, updatedAtMs = clock.now))
                val repository = ArtworkRepository(wire, ArtworkDiskCache(File(dir, "franchise-$originalFound")),
                    hostPolicyFor = { tmdb.info.artworkHostPolicy })
                val c = TransferMediaController(service, repository, { assignments }, { settings },
                    { MediaNetworkState(true, false) }, CoroutineScope(Dispatchers.Unconfined),
                    Dispatchers.Unconfined, Dispatchers.Unconfined, { clock.now })
                c.enrichInventory(listOf(server to release))

                val found = requireNotNull(assignments.get(server))
                assertEquals(MediaAssignmentState.AUTOMATIC, found.state)
                assertEquals("199", found.match?.ref?.externalId)
                assertEquals(1996, found.match?.year)
                assertTrue(found.match?.artwork?.any { it.provider == "tmdb" } == true)
                assertTrue(wire.requests.any { "First%20Contact" in it && "year=1996" in it })
                assertTrue(wire.requests.none { "BluRay" in it || "m1080p" in it || server.value in it })
            }
        }

    @Test fun inventoryEnrichesUnrenderedLocalAndServerAndRestoresFromDisk() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val c = controller()
            c.enrichInventory(listOf(local to name, server to name))
            val records = FileTransferMediaAssignmentStore(File(dir, "assign.json"))
            assertEquals(MediaAssignmentState.AUTOMATIC, records.get(local)?.state)
            assertEquals(MediaAssignmentState.AUTOMATIC, records.get(server)?.state)
            val requests = http.requests.size
            controller().enrichInventory(listOf(local to name, server to name))
            assertEquals(requests, http.requests.size)
        }

    @Test fun inventoryWithoutConsentSendsNoProviderRequestsAndPreservesUserChoice() =
        kotlinx.coroutines.runBlocking {
            val c = controller()
            c.enrichInventory(listOf(local to name, server to name))
            assertTrue(http.requests.isEmpty())
            c.observe(local, name)
            c.useCategoryArt(local, MediaKind.DOCUMENT)
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            c.enrichInventory(listOf(local to name, server to name))
            assertEquals(MediaAssignmentState.CATEGORY_ART_BY_USER,
                FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(local)?.state)
            assertEquals(MediaAssignmentState.AUTOMATIC,
                FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(server)?.state)
        }

    @Test fun blockedAutomaticLookupExplainsConsentAndGlobalArtworkGatesWithoutRequests() {
        val c = controller()
        val flow = c.observe(local, name)
        assertTrue(flow.value.automaticMessage!!.contains("consent"))
        assertTrue(http.requests.isEmpty())
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true, showArtwork = false)
        c.onSettingsChanged()
        assertTrue(flow.value.automaticMessage!!.contains("collection switched off"))
        assertTrue(http.requests.isEmpty())
    }

    @Test fun verifiedArtlessMatchDescribesMeteredArtworkPolicyTruthfully() {
        val network = MediaNetworkState(online = true, metered = true)
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true,
            artworkOnMeteredNetwork = true)
        val previous = MediaCandidate(
            io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_EPISODE, "Babylon 5", 1993, season = 2, episode = 7,
            attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null))
        val assignments = InMemoryTransferMediaAssignmentStore().apply {
            put(TransferMediaAssignment(server, MediaAssignmentState.AUTOMATIC, match = previous,
                updatedAtMs = clock.now))
        }
        val wire = FakeMediaHttp()
        val tv = TvMazeProvider()
        val c = TransferMediaController(
            MediaEnrichmentService(listOf(tv), wire, InMemoryMediaQueryCache(),
                { clock.now }, clock::sleep),
            ArtworkRepository(wire, ArtworkDiskCache(File(dir, "metered-status")),
                hostPolicyFor = { tv.info.artworkHostPolicy }),
            { assignments }, { settings }, { network },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
            Dispatchers.Unconfined, { clock.now })
        val flow = c.observe(server, name)
        assertEquals(MediaAssignmentState.AUTOMATIC, flow.value.state)
        assertTrue("Mobile data permits known image downloads, but not background provider searches",
            flow.value.automaticMessage!!.contains("searching providers for a poster waits for an unmetered"))
        assertTrue("Automatic metadata discovery still waits for Wi-Fi", wire.requests.isEmpty())
        settings = settings.copy(artworkOnMeteredNetwork = false)
        c.onSettingsChanged()
        assertTrue("Disabled mobile artwork must be described as paused",
            flow.value.automaticMessage!!.contains("metered network"))
        assertTrue(wire.requests.isEmpty())
        // With no artwork provider, Wi-Fi cannot repair the missing image either.
        settings = settings.copy(artworkOnMeteredNetwork = true, disabledProviders = setOf("tvmaze"))
        c.onSettingsChanged()
        assertTrue("Unconfigured provider takes precedence over a misleading Wi-Fi explanation",
            flow.value.automaticMessage!!.contains("no artwork provider is configured"))
        assertEquals(previous.ref, assignments.get(server)?.match?.ref)
    }

    @Test fun unavailableConfiguredProviderIsReportedWithoutPretendingANameWasVerified() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true,
            disabledProviders = setOf("tvmaze"))
        val flow = controller().observe(local, name)
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, flow.value.state)
        assertTrue(flow.value.automaticMessage!!.contains("No enabled provider"))
        assertTrue(http.requests.isEmpty())
    }

    @Test fun revokingFullInventoryAuthorizationDuringHttpPreventsAssignmentCommit() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val granted = java.util.concurrent.atomic.AtomicBoolean(true)
            val guarded = object : MediaHttp by http {
                override fun get(url: String, hosts: MediaHostPolicy,
                                 headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                    val result = http.get(url, hosts, headers, maxBytes)
                    granted.set(false)
                    return result
                }
            }
            val c = controller(guarded)
            c.enrichInventory(listOf(local to name)) { granted.get() }
            assertTrue(http.requests.isNotEmpty())
            assertNull(FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(local))
        }

    @Test fun settingTmdbKeyCompletesMissingWikidataMovieArtworkWithoutChangingIdentity() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val keyReady = java.util.concurrent.atomic.AtomicBoolean(false)
        val tmdb = io.github.gamesbyian.chunks.media.providers.TmdbProvider {
            if (keyReady.get()) "0123456789abcdef0123456789abcdef" else null
        }
        val wiki = io.github.gamesbyian.chunks.media.providers.WikidataProvider()
        val wire = FakeMediaHttp()
            .on("api.themoviedb.org/3/search/movie", body = """
                {"results":[{"id":123,"title":"Hackers","release_date":"1995-09-15",
                    "adult":false,"poster_path":"/abc123.jpg"}]}
            """.trimIndent())
            .on("www.wikidata.org", body = """
                {"search":[{"id":"Q12345","label":"Hackers",
                    "description":"1995 film by Iain Softley"}]}
            """.trimIndent())
            .onBytes("image.tmdb.org", jpeg(), headers = mapOf("Content-Type" to "image/jpeg"))
        val providers = listOf(tmdb, wiki)
        val service = MediaEnrichmentService(providers, wire, FileMediaQueryCache(File(dir, "movie-q.json")),
            { clock.now }, clock::sleep)
        val c = TransferMediaController(service,
            ArtworkRepository(wire, ArtworkDiskCache(File(dir, "movie-art")),
                hostPolicyFor = { id -> providers.firstOrNull { it.info.id == id }?.info?.artworkHostPolicy },
                memoryBytes = 4_000_000),
            { FileTransferMediaAssignmentStore(File(dir, "movie-assign.json")) },
            { settings }, { MediaNetworkState(true, false) }, CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined, Dispatchers.Unconfined, { clock.now },
            automationStoreFactory = { FileMediaAutomationPreferences(File(dir, "movie-automation.json")) })
        val flow = c.observe(local, "Hackers.1995.1080p.BluRay.mkv")
        assertEquals(MediaAssignmentState.AUTOMATIC, flow.value.state)
        assertEquals("wikidata", flow.value.match?.ref?.provider)
        assertEquals(1995, flow.value.match?.year)
        assertNull(flow.value.artwork)
        assertTrue(flow.value.automaticMessage!!.contains("no artwork provider"))
        val before = wire.requests.size
        keyReady.set(true)
        c.onProviderConfigurationChanged()
        assertEquals("wikidata", flow.value.match?.ref?.provider)
        assertEquals("Q12345", flow.value.match?.ref?.externalId)
        assertNotNull("Poster fetched after TMDB setup without an Identify tap", flow.value.artwork)
        assertEquals("tmdb", flow.value.artworkSource?.provider)
        assertNull(flow.value.automaticMessage)
        assertTrue(wire.requests.size > before)
        assertTrue(wire.requests.none { it.contains("1080p") || it.contains("BluRay") ||
            it.contains("rtorrent") || it.contains(local.value) })
    }

    @Test fun manualSearchOffersButNeverAutoApplies() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val flow = c.observe(local, "unknown_file")
        c.search(local, MediaKind.TV_SERIES, "Babylon 5")
        val results = flow.value.searchResults!!
        assertTrue(results.isNotEmpty()); assertEquals(MediaAssignmentState.NOT_LOOKED_UP, flow.value.state)
        c.search(local, MediaKind.TV_SERIES, "https://tracker/announce?passkey=1")
        assertTrue(flow.value.message!!.contains("link"))
    }

    @Test fun clearAllPurgesAssignmentsCacheAndArtwork() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val flow = c.observe(local, name); c.lookup(local)
        val art = ArtworkDiskCache(File(dir, "art"))
        c.clearAllMediaData({ File(dir, "q.json").delete() }, { art.clear() })
        assertNull(flow.value.assignment); assertNull(flow.value.artwork)
        assertEquals(0L, art.sizeBytes())
        assertTrue(FileTransferMediaAssignmentStore(File(dir, "assign.json")).all().isEmpty())
    }

    private fun png(color: Int): ByteArray {
        val b = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888); Canvas(b).drawColor(color)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    @Test fun userImageWorksOfflineWinsOverProviderArtAndSurvivesRestart() {
        val c = controller(); val flow = c.observe(local, name)
        c.importUserImage(local, png(Color.GREEN))
        val s = flow.value
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, s.state); assertTrue(s.mayShowRealArt)
        assertEquals(LOCAL_PROVIDER, s.artworkSource!!.provider); assertEquals(Color.GREEN, s.artwork!!.getPixel(192, 192))
        assertTrue(http.requests.isEmpty()) // no consent, no network: local images still work
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        c.lookup(local)
        assertEquals(LOCAL_PROVIDER, flow.value.artworkSource!!.provider) // lookup never overrides the user's choice
        // Restart; the pinned import survives heavy cache churn.
        val art = ArtworkDiskCache(File(dir, "art"), maxBytes = 1)
        art.put("%040x".format(99), ByteArray(4000))
        val restored = controller().observe(local, name).value
        assertEquals(LOCAL_PROVIDER, restored.artworkSource!!.provider)
    }

    @Test fun copiedChosenIdentitySurvivesRestartWithoutCarryingProviderUrls() {
        val pin = io.github.gamesbyian.chunks.media.artwork.ArtworkBytesPolicy.cacheKey(
            "natural|https://example.org/image.jpg", ArtworkRole.SQUARE, ArtworkRepository.SQUARE_SIZE)
        ArtworkDiskCache(File(dir, "art")).pin(pin)
        val c = controller()
        c.observe(local, name)
        val target = c.observe(server, name)
        val show = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_EPISODE, "Babylon 5", season = 2, episode = 7,
            artwork = listOf(ArtworkCandidate("tvmaze", "https://example.org/image.jpg", ArtworkRole.POSTER)),
            attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", "https://www.tvmaze.com/shows/475"))
        c.choose(local, show)
        fun carry() = kotlinx.coroutines.runBlocking { c.carryJobArt("a".repeat(40), "local", "rtorrent:seedbox-2") { true } }
        assertEquals(TransferMediaController.CarriedArt.MATCH, carry())
        val expected = show.copy(artwork = emptyList(), attribution = show.attribution.copy(pageUrl = null))
        assertEquals(expected, target.value.assignment?.match)
        assertEquals(expected, controller().observe(server, name).value.match)
        c.importUserImage(local, png(Color.GREEN))
        assertEquals(TransferMediaController.CarriedArt.ALREADY_SET, carry())
        c.reset(server)
        assertEquals(TransferMediaController.CarriedArt.MATCH_WITH_IMPORT, carry())
        c.removeUserImage(server)
        assertTrue(ArtworkDiskCache(File(dir, "art")).isPinned(pin))
        c.reset(local)
        assertFalse(ArtworkDiskCache(File(dir, "art")).isPinned(pin))
        assertEquals(expected, controller().observe(server, name).value.match)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun verifiedJobPresentationCopyRetainsImportedImageWithoutSharingLookupConsent() {
        val c = controller()
        c.observe(local, name)
        val target = c.observe(server, name)
        c.importUserImage(local, png(Color.GREEN))
        fun carry(current: Boolean) = kotlinx.coroutines.runBlocking { c.carryJobArt("a".repeat(40), "local", "rtorrent:seedbox-2") { current } }
        assertEquals(TransferMediaController.CarriedArt.UNCONFIRMED, carry(false))
        assertNull(target.value.assignment)
        assertEquals(TransferMediaController.CarriedArt.IMPORT, carry(true))
        // The persistent import is a quality-88 JPEG. Compare every decoded pixel with a cold source read.
        val durable = controller().observe(local, name).value
        assertEquals(durable.artworkSource, target.value.artworkSource)
        assertTrue(durable.artwork!!.sameAs(target.value.artwork!!))
        assertNull(target.value.assignment?.match)
        c.removeUserImage(local)
        assertNotNull(controller().observe(server, name).value.artwork)
        c.useCategoryArt(local, MediaKind.DOCUMENT)
        assertEquals(TransferMediaController.CarriedArt.ALREADY_SET, carry(true))
        c.reset(server)
        assertEquals(TransferMediaController.CarriedArt.CATEGORY, carry(true))
        assertEquals(MediaKind.DOCUMENT, controller().observe(server, name).value.displayKind)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun missingDurableImportCannotBeLinkedFromMemoryWithoutTargetObserver() {
        val c = controller()
        c.observe(local, name)
        c.importUserImage(local, png(Color.GREEN))
        ArtworkDiskCache(File(dir, "art")).clear()
        val outcome = kotlinx.coroutines.runBlocking {
            c.carryJobArt("a".repeat(40), "local", "rtorrent:seedbox-2") { true }
        }
        assertEquals(TransferMediaController.CarriedArt.UNCONFIRMED, outcome)
        assertNull(controller().observe(server, name).value.assignment)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun sharedImportIsKeptUntilTheLastReferenceIsRemoved() {
        val c = controller()
        val f1 = c.observe(local, name); val f2 = c.observe(server, name)
        c.importUserImage(local, png(Color.RED)); c.importUserImage(server, png(Color.RED))
        assertEquals(f1.value.userArtwork, f2.value.userArtwork)
        c.removeUserImage(local)
        assertNull(f1.value.userArtwork)
        val reopened = controller().observe(server, name).value
        assertNotNull("other transfer's identical image must survive", reopened.artwork)
        c.reset(server)
        assertNull(f2.value.assignment)
    }

    @Test fun detailFocusIsIndependentPersistentUndoableAndBoundToTheChosenImage() {
        val c = controller()
        val name = "Blade.Runner.1982.Final.Cut.mkv"
        val flow = c.observe(local, name)
        val wide = ArtworkCandidate("tmdb", "https://image.tmdb.org/t/p/w780/back.jpg", ArtworkRole.BANNER)
        val poster = ArtworkCandidate("tmdb", "https://image.tmdb.org/t/p/w500/p.jpg", ArtworkRole.POSTER)
        val film = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tmdb", "movie", "78"), MediaKind.MOVIE,
            "Blade Runner", 1982, attribution = MediaAttribution("TMDB", "TMDB", null), artwork = listOf(poster, wide))
        c.choose(local, film)
        c.choosePoster(local, poster)
        c.chooseBanner(local, wide)
        c.setSquareCrop(local, -1)
        val original = flow.value.assignment!!
        c.setDetailFocus(original, ArtworkRole.BANNER, TileFocus.encode(37))
        c.setDetailFocus(original, ArtworkRole.POSTER, 1)
        assertNull(flow.value.assignment!!.posterFocus)
        c.setDetailFocus(flow.value.assignment!!, ArtworkRole.POSTER, TileFocus.encode(72))
        val saved = controller().observe(local, name).value.assignment!!
        assertEquals(TileFocus.encode(37), saved.bannerFocus)
        assertEquals(TileFocus.encode(72), saved.posterFocus)
        assertEquals(-1, saved.squareCrop)
        c.undo(local)
        assertNull(flow.value.assignment!!.posterFocus)
        assertEquals(TileFocus.encode(37), flow.value.assignment!!.bannerFocus)
        c.removeBanner(local)
        assertNull(flow.value.assignment!!.bannerFocus)
    }

    @Test fun squareCropIsAPersistedUndoablePresentationChoice() {
        val c = controller(); val flow = c.observe(local, name)
        c.setSquareCrop(local, 0)
        assertNull("Nothing to crop without an assignment", flow.value.assignment)
        c.importUserImage(local, png(Color.RED))
        c.setSquareCrop(local, -1)
        assertEquals(-1, flow.value.assignment!!.squareCrop)
        c.setSquareCrop(local, 7) // out of range: ignored
        assertEquals(-1, controller().observe(local, name).value.assignment!!.squareCrop)
        c.undo(local)
        assertNull(flow.value.assignment!!.squareCrop)
        for (position in 0..100) {
            val encoded = TileFocus.encode(position)
            assertTrue(TileFocus.valid(encoded))
            assertEquals(position, TileFocus.percent(encoded))
        }
        c.setSquareCrop(local, TileFocus.encode(37))
        assertEquals(TileFocus.encode(37), controller().observe(local, name).value.assignment!!.squareCrop)
        c.undo(local)
        assertNull(flow.value.assignment!!.squareCrop)
        assertNotNull("Undoing the crop keeps the image", flow.value.userArtwork)
    }

    @Test fun undoRestoresTheReplacedImportedImageAndDiscardsTheNewOne() {
        val c = controller(); val flow = c.observe(local, name)
        assertFalse(c.canUndo(local))
        c.importUserImage(local, png(Color.RED))
        val red = flow.value.userArtwork!!
        c.importUserImage(local, png(Color.BLUE))
        val blue = flow.value.userArtwork!!
        assertTrue(red != blue); assertTrue(c.canUndo(local))
        c.undo(local)
        assertEquals("The replaced import was kept for Undo", red, flow.value.userArtwork)
        assertEquals(Color.RED, flow.value.artwork!!.getPixel(100, 100))
        assertFalse("One step only", c.canUndo(local))
        // A new process sees the restored image; the undone import is gone from storage.
        val restored = controller().observe(local, name).value
        assertEquals(red, restored.userArtwork); assertNotNull(restored.artwork)
        val repo = ArtworkRepository(http, ArtworkDiskCache(File(dir, "art")), hostPolicyFor = { null }, memoryBytes = 1_000)
        assertFalse(repo.loadOne(blue, ArtworkRole.SQUARE, false) is io.github.gamesbyian.chunks.media.artwork.ArtworkLoadResult.Loaded)
    }

    @Test fun undoBringsBackRemovedImageAndResetChoicesButNeverAStaleState() {
        val c = controller(); val flow = c.observe(local, name)
        c.importUserImage(local, png(Color.GREEN))
        val green = flow.value.userArtwork
        c.removeUserImage(local)
        assertNull(flow.value.assignment)
        c.undo(local)
        assertEquals(green, flow.value.userArtwork); assertEquals(Color.GREEN, flow.value.artwork!!.getPixel(100, 100))

        c.useCategoryArt(local, MediaKind.MOVIE)
        c.reset(local)
        assertNull(flow.value.assignment)
        c.undo(local)
        assertEquals(MediaAssignmentState.CATEGORY_ART_BY_USER, flow.value.state)
        assertEquals(MediaKind.MOVIE, flow.value.assignment?.categoryOverride)

        // A change applied from a related transfer is itself undoable on this transfer.
        c.reset(local)
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val other = c.observe(server, name); c.lookup(server)
        c.choose(server, other.value.match!!)
        c.applyChoiceTo(server, listOf(local))
        assertEquals("Applied from a related transfer", flow.value.assignment?.lastMessage)
        assertTrue(c.canUndo(local))
        c.undo(local)
        assertNull(flow.value.assignment)
    }

    @Test fun rejectedImportsExplainWithoutChangingAssignment() {
        val c = controller(); val flow = c.observe(local, name)
        c.importUserImage(local, "<svg/>".padEnd(500).toByteArray())
        assertNull(flow.value.assignment); assertEquals("Unsupported image format", flow.value.message)
    }

    @Test fun removingImportedImageRestoresAutomaticProvenance() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val flow = c.observe(local, name)
        c.lookup(local); assertEquals(MediaAssignmentState.AUTOMATIC, flow.value.state)
        c.importUserImage(local, png(Color.GREEN)); assertEquals(MediaAssignmentState.CHOSEN_BY_USER, flow.value.state)
        c.removeUserImage(local)
        assertEquals(MediaAssignmentState.AUTOMATIC, flow.value.state); assertEquals("475", flow.value.match!!.ref.externalId)
    }

    @Test fun explicitLookupOnUserChoiceExplainsInsteadOfSilentlyDoingNothing() {
        val c = controller(); val flow = c.observe(local, name)
        c.useCategoryArt(local, MediaKind.MOVIE)
        c.lookup(local)
        assertTrue(flow.value.message!!.contains("Reset to automatic"))
    }

    @Test fun replacingAChoiceUnpinsTheOldArtwork() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val flow = c.observe(local, name)
        c.lookup(local)
        val first = flow.value.match!!
        c.choose(local, first)
        val art = ArtworkDiskCache(File(dir, "art"))
        val k = io.github.gamesbyian.chunks.media.artwork.ArtworkBytesPolicy.cacheKey("natural|" + flow.value.artworkSource!!.url, first.kind.preferredArtworkRole, 720)
        assertTrue(art.isPinned(k))
        c.useCategoryArt(local, MediaKind.TV_SERIES)
        assertTrue(!ArtworkDiskCache(File(dir, "art")).isPinned(k))
    }

    @Test fun posterRoleLoadsOnRequestWithOriginalAspect() {
        // Network poster loading requires both provider consent and automatic
        // artwork collection; simply opening Details cannot override Options.
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val c = controller(); val flow = c.observe(local, name)
        c.lookup(local)
        assertNull(flow.value.poster) // never loaded for list rows
        c.requestPoster(local)
        val poster = flow.value.poster!!
        assertTrue(poster.height > poster.width) // 680x1000 source keeps its portrait aspect
        assertTrue(poster.height <= 720)
    }

    @Test fun posterRoleDoesNotFetchWhenAutomaticArtworkCollectionIsOff() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val flow = c.observe(local, name)
        c.lookup(local)
        val before = http.requests.size
        c.requestPoster(local)
        // Natural-ratio rows (2026-11-15 artwork design) display the same POSTER-role image
        // Details uses, so Details may reuse that already-held bitmap; it may never collect
        // a new one while automatic collection is off.
        flow.value.poster?.let { poster ->
            assertTrue("A Details render must not bypass the global collection opt-out",
                poster === flow.value.artwork)
        }
        assertEquals("No poster HTTP after collection is disabled", before, http.requests.size)
    }

    @Test fun refreshDetailsCompletesAnOlderChoiceFromItsOwnProviderAndKeepsTheChoice() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val flow = c.observe(local, "Babylon.5.S02E07.Soul.Mates.mkv")
        // Chosen before credits existed: an episode match with no people.
        val old = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_EPISODE,
            "Babylon 5", 1993, season = 2, episode = 7, episodeTitle = "Soul Mates",
            attribution = MediaAttribution("TVmaze", "CC", null))
        c.choose(local, old)
        http.on("episodebynumber?season=2&number=7", body = fixture("tvmaze-episode-475-s02e07.json"))
            .on("/episodes/43454/guestcrew", body = fixture("tvmaze-guestcrew-43454.json"))
            .on("/shows/475/cast", body = fixture("tvmaze-cast-475.json"))
        assertTrue(c.canRefreshDetails(local))
        assertEquals(true, kotlinx.coroutines.runBlocking { c.refreshDetails(local) })
        val m = flow.value.match!!
        assertTrue(m.creatorRefs.any { it.id.startsWith("tvmaze:cast:") })
        assertTrue(m.creatorRefs.any { it.id.startsWith("tvmaze:person:") })
        assertEquals("Babylon 5", m.title); assertEquals(old.ref, m.ref)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, flow.value.state)
        settings = settings.copy(onlineLookupConsent = false)
        assertFalse("No consent, no refresh", c.canRefreshDetails(local))
    }

    @Test fun findMoreImagesIsOneExplicitRequestThatAddsChoicesWithoutChangingTheTile() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val flow = c.observe(local, "Babylon.5.S01E01.mkv")
        assertFalse("Nothing to extend before a match", c.canFindMoreImages(local))
        val show = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_SERIES,
            "Babylon 5", 1993, artwork = listOf(ArtworkCandidate("tvmaze", "https://static.tvmaze.com/uploads/images/original_untouched/0/1000.jpg", ArtworkRole.POSTER)),
            attribution = MediaAttribution("TVmaze", "CC", null))
        c.choose(local, show)
        val tile = flow.value.artwork
        // Not answered (rate limited): reported as such, nothing stored, and TVmaze cools down.
        http.on("/shows/475/images", status = 429)
        assertEquals(null, kotlinx.coroutines.runBlocking { c.findMoreImages(local) })
        assertFalse("A provider cooling down is not asked again", c.canFindMoreImages(local))
        clock.now += 61_000
        http.routes.removeIf { it.contains == "/shows/475/images" }
        http.on("/shows/475/images", body = fixture("tvmaze-show-images-475.json"))
        assertTrue(c.canFindMoreImages(local))
        val before = http.requests.size
        assertEquals(3, kotlinx.coroutines.runBlocking { c.findMoreImages(local) }) // the known poster is not repeated
        assertEquals(1, http.requests.drop(before).count { it.contains("/images") })
        assertEquals(4, flow.value.match!!.artwork.size)
        assertEquals("Automatic tile image is unchanged", tile, flow.value.artwork)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, flow.value.state)
        assertFalse("Offered once per match", c.canFindMoreImages(local))
        assertEquals("Stored with the match", 4, controller().observe(local, "Babylon.5.S01E01.mkv").value.match!!.artwork.size)
    }

    @Test fun applyChoiceToRelatedTransfersIsPreviewedExplicitAndKeepsEpisodes() {
        // External image download requires the same provider consent as ordinary enrichment.
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller()
        val k = { n: Int -> MediaTransferKey("local|" + "%040x".format(n)) }
        c.observe(k(1), "Babylon.5.S02E07.Soul.Mates.mkv"); val e8 = c.observe(k(2), "Babylon 5 - S02E08 - Gropos.mkv")
        val pack = c.observe(k(3), "Babylon.5.S03.1080p.WEB-DL"); val other = c.observe(k(4), "Babylon.Berlin.S01E01.mkv")
        val excluded = c.observe(k(5), "babylon_5_S04E01.mkv"); val decided = c.observe(k(6), "Babylon.5.S01E01.mkv")
        val elsewhere = MediaTransferKey("remote-profile|" + "%040x".format(9))
        val otherAccount = c.observe(elsewhere, "Babylon.5.S02E09.mkv", isAuthorized = { false }) // e.g. a locked profile
        c.useCategoryArt(k(6), MediaKind.DOCUMENT)
        val show = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_EPISODE,
            "Babylon 5", 1993, season = 2, episode = 7, episodeTitle = "Soul Mates",
            artwork = listOf(ArtworkCandidate("tvmaze", "https://static.tvmaze.com/p.jpg", ArtworkRole.POSTER)), attribution = MediaAttribution("TVmaze", "CC", null))
        assertTrue(c.relatedForChoice(k(1)).isNotEmpty()) // preview is available before and after choosing
        c.choose(k(1), show)
        val preview = c.relatedForChoice(k(1)).map { it.key }
        assertEquals(listOf(k(2), k(3), k(5)).toSet(), preview.toSet()) // not Babylon Berlin, the decided one or a hidden profile's
        assertEquals("The decided one is counted, not offered", 1, c.relatedKeptCount(k(1)))
        assertTrue(http.requests.size <= 1) // only the shared artwork download, no per-episode lookups
        c.applyChoiceTo(k(1), preview - k(5) + elsewhere)
        assertEquals("Another account's transfer is never changed", MediaAssignmentState.NOT_LOOKED_UP, otherAccount.value.state)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, e8.value.state)
        assertEquals(8, e8.value.match!!.episode); assertNull(e8.value.match!!.episodeTitle)
        assertEquals(MediaKind.TV_SEASON, pack.value.match!!.kind); assertEquals(3, pack.value.match!!.season)
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, excluded.value.state)
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, other.value.state)
        assertEquals(MediaKind.DOCUMENT, decided.value.displayKind)
        assertNotNull(e8.value.artwork)
    }

    @Test fun chosenSearchResultGainsThisTransfersEpisodeOnlyWithConsent() {
        val series = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_SERIES,
            "Babylon 5", 1993, attribution = MediaAttribution("TVmaze", "CC", null))
        // Consent off: the choice lands exactly as picked and nothing is requested.
        val off = controller(); val o = off.observe(local, name)
        off.choose(local, series)
        assertEquals(series, o.value.match); assertTrue(http.requests.none { it.contains("api.tvmaze.com") })
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(); val s = c.observe(server, name)
        c.choose(server, series)
        val m = s.value.match!!
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, s.value.state)
        assertEquals(MediaKind.TV_EPISODE, m.kind); assertEquals(2, m.season); assertEquals(7, m.episode)
        assertEquals("Soul Mates", m.episodeTitle)
        assertTrue(http.requests.filter { it.contains("api.tvmaze.com") }.none { it.contains("Babylon") || it.contains("mkv") })
        // Undo still reverts the whole choice, completed details included.
        assertTrue(c.canUndo(server)); c.undo(server)
        assertNull(s.value.assignment?.match)
    }

    @Test fun seasonPostersAndAutomaticMatchesNeverSpreadToOtherTransfers() {
        val c = controller()
        val k = { n: Int -> MediaTransferKey("local|" + "%040x".format(n)) }
        c.observe(k(1), "Babylon.5.S01.1080p.WEB-DL"); val s3 = c.observe(k(2), "Babylon.5.S03.1080p.WEB-DL")
        val season1 = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_SEASON,
            "Babylon 5", 1993, season = 1, attribution = MediaAttribution("TVmaze", "CC", null), artwork = listOf(
                ArtworkCandidate("tvmaze", "https://static.tvmaze.com/s1.jpg", ArtworkRole.POSTER, season = 1),
                ArtworkCandidate("tvmaze", "https://static.tvmaze.com/show.jpg", ArtworkRole.POSTER)))
        c.choose(k(1), season1)
        c.applyChoiceTo(k(1), listOf(k(2)))
        assertEquals(listOf("https://static.tvmaze.com/show.jpg"), s3.value.match!!.artwork.map { it.url })
        // An automatic match under a user image is not a user choice and does not spread.
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val src = c.observe(local, name); val target = c.observe(MediaTransferKey("local|" + "c".repeat(40)), "Babylon.5.S02E09.mkv")
        c.lookup(local); c.importUserImage(local, png(Color.BLUE))
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, src.value.state)
        c.applyChoiceTo(local, listOf(target.value.key))
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, target.value.state)
    }

    @Test fun chosenDetailPosterSpreadsOnlyWhenAskedAndOnlyWhereItFits() {
        val c = controller()
        val k = { n: Int -> MediaTransferKey("local|" + "%040x".format(n)) }
        c.observe(k(1), "Babylon.5.S01E01.mkv"); val e2 = c.observe(k(2), "Babylon.5.S01E02.mkv")
        val e3 = c.observe(k(3), "Babylon.5.S01E03.mkv"); val s2 = c.observe(k(4), "Babylon.5.S02E01.mkv")
        val alt = ArtworkCandidate("tvmaze", "https://static.tvmaze.com/alt.jpg", ArtworkRole.POSTER)
        val s1 = ArtworkCandidate("tvmaze", "https://static.tvmaze.com/s1.jpg", ArtworkRole.POSTER, season = 1)
        val show = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_EPISODE,
            "Babylon 5", 1993, season = 1, episode = 1, attribution = MediaAttribution("TVmaze", "CC", null), artwork = listOf(
                ArtworkCandidate("tvmaze", "https://static.tvmaze.com/main.jpg", ArtworkRole.POSTER), alt, s1),
            creatorRefs = listOf(MediaCreatorRef("tvmaze:person:73284", "Peter David"), MediaCreatorRef("tvmaze:director:99001", "Example Director"),
                MediaCreatorRef("tmdb:composer:57", "Episode Composer")))
        c.choose(k(1), show); c.choosePoster(k(1), alt)
        c.setDetailFocus(c.confirmedAssignments().getValue(k(1)), ArtworkRole.POSTER, TileFocus.encode(42))
        c.applyChoiceTo(k(1), listOf(k(2)))
        assertNull(e2.value.assignment!!.userPosterUrl) // not without the explicit option
        assertTrue(e2.value.match!!.creatorRefs.isEmpty()) // an episode's writers stay with that episode
        c.applyChoiceTo(k(1), listOf(k(3)), includeImages = true)
        assertEquals(alt.url, e3.value.assignment!!.userPosterUrl)
        assertNull(e2.value.assignment!!.posterFocus)
        assertEquals(TileFocus.encode(42), e3.value.assignment!!.posterFocus)
        c.choosePoster(k(1), s1)
        c.setDetailFocus(c.confirmedAssignments().getValue(k(1)), ArtworkRole.POSTER, TileFocus.encode(16))
        c.applyChoiceTo(k(1), listOf(k(4)), includeImages = true)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, s2.value.state)
        assertNull(s2.value.assignment!!.posterFocus)
        assertNull(s2.value.assignment!!.userPosterUrl) // a season-1 poster never lands on season 2
    }

    @Test fun chosenBannerAndTileCropSpreadOnlyWhenAskedAndNeverFromAnEpisode() {
        val c = controller()
        val k = { n: Int -> MediaTransferKey("local|" + "%040x".format(n)) }
        c.observe(k(1), "Blade.Runner.1982.Final.Cut.mkv"); val plain = c.observe(k(2), "Blade.Runner.1982.720p.mkv")
        val asked = c.observe(k(3), "Blade Runner (1982) 2160p.mkv")
        val wide = ArtworkCandidate("tmdb", "https://image.tmdb.org/t/p/w780/back.jpg", ArtworkRole.BANNER)
        val film = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tmdb", "movie", "78"), MediaKind.MOVIE,
            "Blade Runner", 1982, attribution = MediaAttribution("TMDB", "TMDB", null),
            artwork = listOf(ArtworkCandidate("tmdb", "https://image.tmdb.org/t/p/w500/p.jpg", ArtworkRole.POSTER), wide))
        c.choose(k(1), film); c.chooseBanner(k(1), wide); c.setSquareCrop(k(1), -1)
        c.applyChoiceTo(k(1), listOf(k(2)))
        assertNull(plain.value.assignment!!.userBannerUrl); assertNull(plain.value.assignment!!.squareCrop)
        c.applyChoiceTo(k(1), listOf(k(3)), includeImages = true)
        assertEquals(wide.url, asked.value.assignment!!.userBannerUrl); assertEquals(-1, asked.value.assignment!!.squareCrop)
        // Undo on the target returns it to unidentified.
        c.undo(k(3)); assertNull(asked.value.assignment?.match)

        // An episode's wide image may be its own still: it never reaches another episode.
        val still = ArtworkCandidate("tvmaze", "https://static.tvmaze.com/still.jpg", ArtworkRole.BANNER)
        c.observe(k(4), "Babylon.5.S01E01.mkv"); val e2 = c.observe(k(5), "Babylon.5.S01E02.mkv")
        val ep = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_EPISODE,
            "Babylon 5", 1993, season = 1, episode = 1, attribution = MediaAttribution("TVmaze", "CC", null), artwork = listOf(still))
        c.choose(k(4), ep); c.chooseBanner(k(4), still)
        c.applyChoiceTo(k(4), listOf(k(5)), includeImages = true)
        assertNull(e2.value.assignment!!.userBannerUrl); assertTrue(e2.value.match!!.artwork.none { it.role == ArtworkRole.BANNER })
    }

    @Test fun manualArtOnExcludedTransferRespectsConsentButNotAutomaticExclusion() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val c = controller()
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        val localFlow = c.observe(local, name)
        assertTrue(http.requests.isEmpty())
        val chosen = MediaCandidate(
            io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_EPISODE, "Babylon 5", 1993, season = 2, episode = 7,
            artwork = listOf(ArtworkCandidate("tvmaze",
                "https://static.tvmaze.com/manual-poster.jpg", ArtworkRole.POSTER)),
            attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null))
        c.choose(local, chosen)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, localFlow.value.state)
        assertNotNull("Manual selection may download artwork despite Add-time opt-out", localFlow.value.artwork)
        c.requestPoster(local)
        assertNotNull("Explicit chosen poster can load for Details", localFlow.value.poster)
        assertTrue(http.requests.any { it.contains("static.tvmaze.com") })

        settings = settings.copy(onlineLookupConsent = false)
        assertTrue(c.setAutomaticLookupEnabled(server, false))
        val remote = c.observe(server, name)
        val before = http.requests.size
        c.choose(server, chosen.copy(artwork = listOf(ArtworkCandidate("tvmaze",
            "https://static.tvmaze.com/uncached-poster.jpg", ArtworkRole.POSTER))))
        assertEquals(before, http.requests.size)
        assertNull("No new provider artwork request after consent revocation", remote.value.artwork)
        assertTrue(remote.value.automaticMessage!!.contains("consent"))
    }

    @Test fun disablingProviderDuringHttpRevokesUncommittedBackgroundIdentityAndCache() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val assignments = InMemoryTransferMediaAssignmentStore()
            val tv = TvMazeProvider()
            lateinit var c: TransferMediaController
            var disableOnce = true
            val liveHttp = object : MediaHttp by http {
                override fun get(url: String, hosts: MediaHostPolicy,
                                 headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                    val response = http.get(url, hosts, headers, maxBytes)
                    if (disableOnce && url.contains("api.tvmaze.com/search")) {
                        disableOnce = false
                        settings = settings.copy(disabledProviders = setOf("tvmaze"))
                        c.onProviderConfigurationChanged()
                    }
                    return response
                }
            }
            c = TransferMediaController(
                MediaEnrichmentService(listOf(tv), liveHttp, InMemoryMediaQueryCache(),
                    { clock.now }, clock::sleep),
                ArtworkRepository(liveHttp, ArtworkDiskCache(File(dir, "provider-revoked-artwork")),
                    hostPolicyFor = { tv.info.artworkHostPolicy }),
                { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined,
                { clock.now })
            c.enrichInventory(listOf(local to name))
            assertTrue(http.requests.any { it.contains("api.tvmaze.com/search") })
            assertNull("Revoked provider may not commit identity or cached metadata",
                assignments.get(local))
            val queriedBefore = http.requests.size
            settings = settings.copy(disabledProviders = emptySet())
            c.onProviderConfigurationChanged()
            c.enrichInventory(listOf(local to name))
            assertEquals(MediaAssignmentState.AUTOMATIC, assignments.get(local)?.state)
            assertTrue("Freshly reenabled provider is queried rather than reusing revoked response",
                http.requests.size > queriedBefore)
        }

    @Test fun automaticImageFetchRespectsGlobalOffAndPowerSaverButManualChoiceStillWorks() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val net = java.util.concurrent.atomic.AtomicReference(MediaNetworkState(true, false, powerSaver = true))
        val tv = TvMazeProvider()
        val wire = FakeMediaHttp().onBytes("static.tvmaze.com", jpeg(),
            headers = mapOf("Content-Type" to "image/jpeg"))
        val stored = InMemoryTransferMediaAssignmentStore()
        val auto = MediaCandidate(
            io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_EPISODE, "Babylon 5", 1993, season = 2, episode = 7,
            artwork = listOf(ArtworkCandidate("tvmaze",
                "https://static.tvmaze.com/auto-withheld.jpg", ArtworkRole.POSTER)),
            attribution = MediaAttribution("TVmaze", "CC", null))
        stored.put(TransferMediaAssignment(server, MediaAssignmentState.AUTOMATIC, match = auto))
        val c = TransferMediaController(
            MediaEnrichmentService(listOf(tv), wire, InMemoryMediaQueryCache(),
                { clock.now }, clock::sleep),
            ArtworkRepository(wire, ArtworkDiskCache(File(dir, "global-gated-posters")),
                hostPolicyFor = { tv.info.artworkHostPolicy }),
            { stored }, { settings }, { net.get() },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
            Dispatchers.Unconfined, { clock.now })
        val observed = c.observe(server, name)
        assertEquals(MediaAssignmentState.AUTOMATIC, observed.value.state)
        assertTrue("Globally disabled automation must not download a stored match's poster",
            wire.requests.isEmpty())
        settings = settings.copy(automaticLookup = true)
        c.onSettingsChanged()
        assertTrue("Power saver must block automatic image downloads", wire.requests.isEmpty())
        net.set(MediaNetworkState(true, false, powerSaver = false))
        c.onSettingsChanged()
        assertNotNull("When enabled on unmetered Wi-Fi, cached identity can fill its poster",
            observed.value.artwork)
        assertEquals(1, wire.requests.size)

        // A deliberate correction is distinct from automatic enrichment. It may
        // retrieve another official-provider image only with independent consent.
        settings = settings.copy(automaticLookup = false)
        net.set(MediaNetworkState(true, false, powerSaver = true))
        val manual = auto.copy(artwork = listOf(ArtworkCandidate("tvmaze",
            "https://static.tvmaze.com/manual-chosen.jpg", ArtworkRole.POSTER)))
        val chosen = c.observe(local, name)
        c.choose(local, manual)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, chosen.value.state)
        assertNotNull(chosen.value.artwork)
        assertEquals(2, wire.requests.size)
        assertTrue(wire.requests.none { it.contains("rtorrent") || it.contains("seedbox") })
    }

    @Test fun clearingMediaDataDuringProviderHttpCannotRecreateAssignmentOrQueryCache() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val assignments = InMemoryTransferMediaAssignmentStore()
            val queryCache = InMemoryMediaQueryCache()
            val artCache = ArtworkDiskCache(File(dir, "clear-query-artwork"))
            val tv = TvMazeProvider()
            lateinit var service: MediaEnrichmentService
            lateinit var c: TransferMediaController
            var cleared = false
            val guardedHttp = object : MediaHttp by http {
                override fun get(url: String, hosts: MediaHostPolicy,
                                 headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                    val response = http.get(url, hosts, headers, maxBytes)
                    if (!cleared) {
                        cleared = true
                        c.clearAllMediaData({ service.clearLookupHistory() }, { artCache.clear() })
                    }
                    return response
                }
            }
            service = MediaEnrichmentService(listOf(tv), guardedHttp, queryCache,
                { clock.now }, clock::sleep)
            c = TransferMediaController(service,
                ArtworkRepository(guardedHttp, artCache, hostPolicyFor = { tv.info.artworkHostPolicy }),
                { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined,
                { clock.now })
            c.enrichInventory(listOf(local to name))
            assertTrue(cleared)
            assertTrue("A late lookup after Clear may not repopulate assignments", assignments.all().isEmpty())
            assertEquals("A late lookup after Clear may not repopulate query cache", 0, queryCache.size)
        }

    @Test fun clearingMediaDataDuringOffscreenPosterDownloadCannotRecreateArtworkCache() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val tv = TvMazeProvider()
            val match = MediaCandidate(
                io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
                MediaKind.TV_EPISODE, "Babylon 5", 1993,
                artwork = listOf(ArtworkCandidate("tvmaze",
                    "https://static.tvmaze.com/clearposter.jpg", ArtworkRole.POSTER)),
                attribution = MediaAttribution("TVmaze", "CC", null))
            val assignments = InMemoryTransferMediaAssignmentStore()
            assignments.put(TransferMediaAssignment(local, MediaAssignmentState.AUTOMATIC,
                match = match, updatedAtMs = clock.now))
            val artCache = ArtworkDiskCache(File(dir, "clear-poster-artwork"))
            val queryCache = InMemoryMediaQueryCache()
            lateinit var service: MediaEnrichmentService
            lateinit var c: TransferMediaController
            var cleared = false
            val guardedHttp = object : MediaHttp by http {
                override fun get(url: String, hosts: MediaHostPolicy,
                                 headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                    val response = http.get(url, hosts, headers, maxBytes)
                    if (!cleared && url.contains("static.tvmaze.com")) {
                        cleared = true
                        c.clearAllMediaData({ queryCache.clear() }, { artCache.clear() })
                    }
                    return response
                }
            }
            val artworkRepository = ArtworkRepository(guardedHttp, artCache,
                hostPolicyFor = { tv.info.artworkHostPolicy })
            service = MediaEnrichmentService(listOf(tv), guardedHttp, queryCache,
                { clock.now }, clock::sleep)
            c = TransferMediaController(service,
                artworkRepository, { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined,
                { clock.now })
            c.enrichInventory(listOf(local to name))
            assertTrue(cleared)
            assertTrue(assignments.all().isEmpty())
            assertFalse("A late image response after Clear may not recreate cached derivatives",
                artworkRepository.hasCachedSquare(match.artwork, match.kind.preferredArtworkRole))
        }

    @Test fun savedLocalRulesApplyToAuthorizedUnrenderedTransferWithoutOnlineConsent() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings()
            val assignments = InMemoryTransferMediaAssignmentStore()
            val rules = InMemoryMediaRuleStore()
            val candidate = MediaCandidate(
                io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
                MediaKind.TV_EPISODE, "Babylon 5", 1993,
                attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null))
            rules.put(MediaAssignmentRule("future-b5",
                MediaText.withoutArticle(MediaText.normalize("Babylon 5")),
                MediaAssignmentRule.familyOf(MediaKind.TV_EPISODE),
                null, candidate, clock.now))
            val wire = FakeMediaHttp()
            val c = TransferMediaController(
                MediaEnrichmentService(listOf(TvMazeProvider()), wire, InMemoryMediaQueryCache(),
                    { clock.now }, clock::sleep),
                ArtworkRepository(wire, ArtworkDiskCache(File(dir, "offline-rules")),
                    hostPolicyFor = { TvMazeProvider().info.artworkHostPolicy }),
                { assignments }, { settings }, { MediaNetworkState(false, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined,
                { clock.now }, ruleStoreFactory = { rules },
                automationStoreFactory = { InMemoryMediaAutomationPreferences() })
            c.enrichInventory(listOf(server to name)) { false }
            assertNull("Locked inventory can never inherit the rule", assignments.get(server))
            assertTrue(c.setAutomaticLookupEnabled(server, false))
            c.enrichInventory(listOf(server to name))
            assertNull("Exact job opt-out blocks even local automatic rule application", assignments.get(server))
            assertTrue(c.setAutomaticLookupEnabled(server, true))
            settings = settings.copy(showArtwork = false)
            c.enrichInventory(listOf(server to name))
            assertNull("Global disabled artwork blocks even local automatic rule application", assignments.get(server))
            settings = settings.copy(showArtwork = true)
            c.enrichInventory(listOf(server to name))
            assertEquals(MediaAssignmentState.CHOSEN_BY_USER, assignments.get(server)?.state)
            assertEquals("475", assignments.get(server)?.match?.ref?.externalId)
            assertTrue("Offline local rule matching never starts a provider request", wire.requests.isEmpty())
            assertNull("Another client with the same hash is independent", assignments.get(local))
        }

    @Test fun undatedVerifiedTvRecordCanAcquireOwnPosterButNeverBorrowDifferentRecord() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val tv = TvMazeProvider()
            val identical = MediaCandidate(
                io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
                MediaKind.TV_EPISODE, "Babylon 5", year = null, season = 2, episode = 7,
                attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null))
            val unrelated = identical.copy(
                ref = io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "different"))
            val assignments = FileTransferMediaAssignmentStore(File(dir, "yearless-assign.json"))
            assignments.put(TransferMediaAssignment(server, MediaAssignmentState.AUTOMATIC,
                match = identical, updatedAtMs = clock.now))
            assignments.put(TransferMediaAssignment(local, MediaAssignmentState.AUTOMATIC,
                match = unrelated, updatedAtMs = clock.now))
            val wire = FakeMediaHttp()
                .on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
                .on("/shows/475/episodebynumber?season=2&number=7",
                    body = fixture("tvmaze-episode-475-s02e07.json"))
                .on("/shows/57926/episodebynumber", status = 404)
                .onBytes("static.tvmaze.com", jpeg(), headers = mapOf("Content-Type" to "image/jpeg"))
            fun fresh() = TransferMediaController(
                MediaEnrichmentService(listOf(tv), wire,
                    FileMediaQueryCache(File(dir, "yearless-cache.json")),
                    { clock.now }, clock::sleep),
                ArtworkRepository(wire, ArtworkDiskCache(File(dir, "yearless-art")),
                    hostPolicyFor = { tv.info.artworkHostPolicy }),
                { FileTransferMediaAssignmentStore(File(dir, "yearless-assign.json")) },
                { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
                Dispatchers.Unconfined, { clock.now })
            val c = fresh()
            c.enrichInventory(listOf(server to name, local to name))
            val own = requireNotNull(FileTransferMediaAssignmentStore(File(dir, "yearless-assign.json")).get(server))
            assertEquals("Only the original provider record is verified", identical.ref, own.match?.ref)
            assertNull("Do not invent a release year on an already verified identity", own.match?.year)
            assertTrue("An undated verified show can gain artwork from its exact provider ID",
                own.match?.artwork?.isNotEmpty() == true)
            val other = requireNotNull(FileTransferMediaAssignmentStore(File(dir, "yearless-assign.json")).get(local))
            assertEquals("Same title is insufficient for a different provider record", unrelated.ref, other.match?.ref)
            assertTrue("Unknown-year cross-record art must still be refused",
                other.match?.artwork?.isEmpty() == true)
            val before = wire.requests.size
            wire.offline = true
            val restored = fresh().observe(server, name)
            assertEquals(MediaAssignmentState.AUTOMATIC, restored.value.state)
            assertNotNull("The filled poster must remain available from disk offline", restored.value.artwork)
            assertEquals(before, wire.requests.size)
            assertTrue(wire.requests.none { it.contains("WEB-DL") || it.contains("1080p") ||
                it.contains(server.value) || it.contains(local.value) })
        }

    @Test fun offscreenVerifiedIdentityBackfillsEvictedSquareArtAndRestoresOffline() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val record = FileTransferMediaAssignmentStore(File(dir, "assign.json"))
            val match = MediaCandidate(
                io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
                MediaKind.TV_EPISODE, "Babylon 5", 1993, season = 2, episode = 7,
                artwork = listOf(ArtworkCandidate("tvmaze",
                    "https://static.tvmaze.com/verify-poster.jpg", ArtworkRole.POSTER)),
                attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null))
            record.put(TransferMediaAssignment(server, MediaAssignmentState.AUTOMATIC,
                match = match, lastStatus = MediaLookupStatus.MATCHED, updatedAtMs = clock.now))
            val c = controller()
            // Neither a row nor Details has been composed. Only image bytes should be fetched.
            c.enrichInventory(listOf(server to name))
            assertEquals(1, http.requests.size)
            assertTrue(http.requests.single().contains("static.tvmaze.com"))
            c.enrichInventory(listOf(server to name))
            assertEquals("Cached artwork must not be redownloaded", 1, http.requests.size)
            val beforeOffline = http.requests.size
            http.offline = true
            val restored = controller().observe(server, name)
            assertEquals(MediaAssignmentState.AUTOMATIC, restored.value.state)
            assertNotNull("An offscreen background fetch must survive offline restart", restored.value.artwork)
            assertEquals(beforeOffline, http.requests.size)
        }

    /** A historical row StateFlow cannot suppress an authorized offscreen image fetch. */
    @Test fun filteredOutPreviouslyObservedRowStillPrefetchesArtworkFromTheInventory() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
            val c = controller()
            val rowLease: () -> Boolean = { true }
            c.observe(server, name, isAuthorized = rowLease)
            c.stopObserving(server, rowLease)
            assertTrue("No lookup before explicit automatic enable", http.requests.isEmpty())
            settings = settings.copy(automaticLookup = true)
            c.enrichInventory(listOf(server to name)) { true }
            assertEquals(MediaAssignmentState.AUTOMATIC,
                FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(server)?.state)
            assertTrue("The fresh inventory fetches the image without a row lease",
                http.requests.any { it.contains("static.tvmaze.com") })
            val beforeOffline = http.requests.size
            http.offline = true
            val restored = controller().observe(server, name)
            assertNotNull("The offscreen image survives offline process recreation", restored.value.artwork)
            assertEquals(beforeOffline, http.requests.size)
        }

    @Test fun offscreenArtworkPrefetchHonorsConsentExclusionAndRevokedSession() =
        kotlinx.coroutines.runBlocking {
            val original = MediaCandidate(
                io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
                MediaKind.TV_EPISODE, "Babylon 5", 1993, season = 2, episode = 7,
                artwork = listOf(ArtworkCandidate("tvmaze",
                    "https://static.tvmaze.com/uncachedposter.jpg", ArtworkRole.POSTER)),
                attribution = MediaAttribution("TVmaze", "CC", null))
            val assignments = InMemoryTransferMediaAssignmentStore()
            assignments.put(TransferMediaAssignment(server, MediaAssignmentState.AUTOMATIC,
                match = original, updatedAtMs = clock.now))
            val tv = TvMazeProvider()
            val wire = FakeMediaHttp().onBytes("static.tvmaze.com", jpeg(),
                headers = mapOf("Content-Type" to "image/jpeg"))
            val permitted = java.util.concurrent.atomic.AtomicBoolean(true)
            val actualHttp = object : MediaHttp by wire {
                override fun get(url: String, hosts: MediaHostPolicy,
                                 headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                    val response = wire.get(url, hosts, headers, maxBytes)
                    permitted.set(false)
                    return response
                }
            }
            val disk = ArtworkDiskCache(File(dir, "session-prefetch-art"))
            val art = ArtworkRepository(actualHttp, disk, hostPolicyFor = { tv.info.artworkHostPolicy })
            val c = TransferMediaController(
                MediaEnrichmentService(listOf(tv), actualHttp, InMemoryMediaQueryCache(),
                    { clock.now }, clock::sleep),
                art, { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined,
                { clock.now }, automationStoreFactory = { InMemoryMediaAutomationPreferences() })
            settings = MediaPrivacySettings(onlineLookupConsent = false, automaticLookup = true)
            c.enrichInventory(listOf(server to name)) { permitted.get() }
            assertTrue(wire.requests.isEmpty())
            settings = settings.copy(onlineLookupConsent = true)
            assertTrue(c.setAutomaticLookupEnabled(server, false))
            c.enrichInventory(listOf(server to name)) { permitted.get() }
            assertTrue(wire.requests.isEmpty())
            assertTrue(c.setAutomaticLookupEnabled(server, true))
            c.enrichInventory(listOf(server to name)) { permitted.get() }
            assertEquals("One authorized request is attempted", 1, wire.requests.size)
            assertEquals("The revoked session must not cache the received bytes",
                false, art.hasCachedSquare(original.artwork, original.kind.preferredArtworkRole))
        }

    @Test fun offscreenArtlessMovieRetriesFailedPosterProviderAfterShortCooldownWithoutChangingIdentity() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val wiki = io.github.gamesbyian.chunks.media.providers.WikidataProvider()
            val tmdb = io.github.gamesbyian.chunks.media.providers.TmdbProvider {
                "0123456789abcdef0123456789abcdef"
            }
            val wire = FakeMediaHttp()
                .on("www.wikidata.org", body = """
                    {"search":[{"id":"Q12345","label":"Hackers","description":"1995 film by Iain Softley"}]}
                """.trimIndent())
                .on("api.themoviedb.org/3/search/movie", status = 500)
                .onBytes("image.tmdb.org", jpeg(), headers = mapOf("Content-Type" to "image/jpeg"))
            val providers = listOf(wiki, tmdb)
            val assignments = InMemoryTransferMediaAssignmentStore()
            val c = TransferMediaController(
                MediaEnrichmentService(providers, wire, InMemoryMediaQueryCache(),
                    { clock.now }, clock::sleep),
                ArtworkRepository(wire, ArtworkDiskCache(File(dir, "artless-retry")),
                    hostPolicyFor = { id -> providers.firstOrNull { it.info.id == id }?.info?.artworkHostPolicy }),
                { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
                Dispatchers.Unconfined, { clock.now })
            val inventory = listOf(server to "Hackers.1995.1080p.BluRay.mkv")
            // No row or Details composed: Wikidata verifies the film but TMDB fails.
            c.enrichInventory(inventory)
            val original = requireNotNull(assignments.get(server))
            assertEquals(MediaAssignmentState.AUTOMATIC, original.state)
            assertEquals("wikidata", original.match?.ref?.provider)
            assertTrue(original.match?.artwork?.isEmpty() == true)
            fun posterRequests() = wire.requests.count { it.contains("api.themoviedb.org") && !it.contains("credits") }
            assertEquals(1, posterRequests())
            clock.now += 29 * 60_000L
            c.enrichInventory(inventory)
            assertEquals("Artless inventory must not hammer a temporarily failing provider",
                1, posterRequests())
            clock.now += 2 * 60_000L
            c.enrichInventory(inventory)
            assertEquals(2, posterRequests())
            c.enrichInventory(inventory)
            assertEquals("Unchanged inventory after failure must not immediately repeat",
                2, posterRequests())
            wire.routes.removeAll { it.contains == "api.themoviedb.org/3/search/movie" }
            wire.on("api.themoviedb.org/3/search/movie", body = """
                {"results":[{"id":123,"title":"Hackers","release_date":"1995-09-15",
                    "adult":false,"poster_path":"/hackers1995.jpg"}]}
            """.trimIndent())
            clock.now += 31 * 60_000L
            c.enrichInventory(inventory)
            val recovered = requireNotNull(assignments.get(server))
            assertEquals("Identity must survive poster completion", original.match?.ref, recovered.match?.ref)
            assertEquals(1995, recovered.match?.year)
            assertEquals("tmdb", recovered.match?.artwork?.singleOrNull()?.provider)
            assertEquals(3, posterRequests())
            assertTrue("Offscreen artwork should be cached for Details/list after restart",
                ArtworkRepository(wire, ArtworkDiskCache(File(dir, "artless-retry")),
                    hostPolicyFor = { id -> providers.firstOrNull { it.info.id == id }?.info?.artworkHostPolicy })
                    .hasCachedSquare(recovered.match!!.artwork, recovered.match!!.kind.preferredArtworkRole))
            assertTrue(wire.requests.none { it.contains("BluRay") || it.contains("1080p") ||
                it.contains(server.value) })
        }

    @Test fun coldStartRecoversPersistedArtlessWikidataMovieWithoutSettingsTap() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val previous = MediaCandidate(
                io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("wikidata", "item", "Q54321"),
                MediaKind.MOVIE, "Hackers", 1995,
                attribution = MediaAttribution("Wikidata", "CC0", null))
            val assignments = InMemoryTransferMediaAssignmentStore()
            assignments.put(TransferMediaAssignment(local, MediaAssignmentState.AUTOMATIC,
                match = previous, updatedAtMs = clock.now))
            val tmdb = io.github.gamesbyian.chunks.media.providers.TmdbProvider {
                "0123456789abcdef0123456789abcdef"
            }
            val wire = FakeMediaHttp().on("api.themoviedb.org/3/search/movie", body = """
                {"results":[{"id":174,"title":"Hackers","release_date":"1995-09-15",
                    "poster_path":"/hackers1995.jpg"}]}
            """.trimIndent()).onBytes("image.tmdb.org", jpeg(),
                headers = mapOf("Content-Type" to "image/jpeg"))
            val c = TransferMediaController(
                MediaEnrichmentService(listOf(tmdb), wire, InMemoryMediaQueryCache(),
                    { clock.now }, clock::sleep),
                ArtworkRepository(wire, ArtworkDiskCache(File(dir, "cold-provider-art")),
                    hostPolicyFor = { tmdb.info.artworkHostPolicy }),
                { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
                Dispatchers.Unconfined, { clock.now })
            // Simulates first-ever authorized inventory pass after a process restart.
            // No controller.onProviderConfigurationChanged() or Details composition.
            c.enrichInventory(listOf(local to "Hackers.1995.1080p.BluRay.mkv"))
            val got = requireNotNull(assignments.get(local))
            assertEquals(MediaAssignmentState.AUTOMATIC, got.state)
            assertEquals("wikidata", got.match?.ref?.provider)
            assertEquals("Q54321", got.match?.ref?.externalId)
            assertEquals(1995, got.match?.year)
            assertTrue(got.match?.artwork?.any { it.provider == "tmdb" } == true)
            assertTrue(wire.requests.any { it.contains("api.themoviedb.org") })
            assertTrue(wire.requests.none { it.contains("1080p") || it.contains("BluRay") ||
                it.contains(local.value) })
        }

    @Test fun cachedNegativeRestartCheckDoesNotPostponeOriginalRetryDeadline() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            http.routes.removeAll { it.contains == "/search/shows" }
            http.on("/search/shows", status = 404)
            val original = controller()
            original.enrichInventory(listOf(local to name))
            // Controllers re-open the app-private file on restart. A previously
            // constructed FileTransferMediaAssignmentStore keeps an in-memory
            // snapshot and cannot witness writes by the new controller.
            fun persisted() = FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(local)
            val first = requireNotNull(persisted())
            assertEquals(MediaAssignmentState.COULDNT_IDENTIFY, first.state)
            val requestsBefore = http.requests.size
            http.routes.removeAll { it.contains == "/search/shows" }
            http.on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
            clock.now += MediaEnrichmentService.NOT_FOUND_TTL_MS - 1
            val restarted = controller()
            restarted.enrichInventory(listOf(local to name))
            assertEquals(requestsBefore, http.requests.size)
            assertEquals("Cached negative rechecks cannot extend the original TTL",
                first.updatedAtMs, requireNotNull(persisted()).updatedAtMs)
            clock.now += 2
            restarted.enrichInventory(listOf(local to name))
            assertEquals(MediaAssignmentState.AUTOMATIC, persisted()?.state)
            assertTrue(http.requests.size > requestsBefore)
        }

    @Test fun newlyConfiguredTmdbImmediatelyRetriesRecentWikidataNotFoundOnUnrenderedInventory() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val configured = java.util.concurrent.atomic.AtomicBoolean(false)
            val tmdb = io.github.gamesbyian.chunks.media.providers.TmdbProvider {
                if (configured.get()) "0123456789abcdef0123456789abcdef" else null
            }
            val wiki = io.github.gamesbyian.chunks.media.providers.WikidataProvider()
            val wire = FakeMediaHttp()
                .on("www.wikidata.org", body = """{"search":[]}""")
                .on("api.themoviedb.org/3/search/movie", body = """
                    {"results":[{"id":123,"title":"Hackers","release_date":"1995-09-15",
                        "poster_path":"/hackersposter.jpg"}]}
                """.trimIndent())
                .onBytes("image.tmdb.org", jpeg(), headers = mapOf("Content-Type" to "image/jpeg"))
            val providers = listOf(wiki, tmdb)
            val assignments = InMemoryTransferMediaAssignmentStore()
            val c = TransferMediaController(
                MediaEnrichmentService(providers, wire, InMemoryMediaQueryCache(),
                    { clock.now }, clock::sleep),
                ArtworkRepository(wire, ArtworkDiskCache(File(dir, "unrendered-artwork")),
                    hostPolicyFor = { id -> providers.firstOrNull { it.info.id == id }?.info?.artworkHostPolicy }),
                { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined,
                { clock.now })
            val inventory = listOf(local to "Hackers.1995.1080p.BluRay.mkv")
            c.enrichInventory(inventory)
            assertEquals(MediaAssignmentState.COULDNT_IDENTIFY, assignments.get(local)?.state)
            assertEquals(MediaLookupStatus.NOT_FOUND, assignments.get(local)?.lastStatus)
            assertTrue(wire.requests.none { it.contains("api.themoviedb.org") })
            configured.set(true)
            c.onProviderConfigurationChanged()
            // The negative Wikidata receipt is still fresh, but a newly available TMDB
            // provider must be queried now without composing any transfer row or opening Details.
            c.enrichInventory(inventory)
            assertEquals(MediaAssignmentState.AUTOMATIC, assignments.get(local)?.state)
            assertEquals("tmdb", assignments.get(local)?.match?.ref?.provider)
            assertTrue(assignments.get(local)?.match?.artwork?.isNotEmpty() == true)
            assertTrue(wire.requests.any { it.contains("api.themoviedb.org") })
            assertTrue(wire.requests.none { it.contains("1080p") || it.contains("BluRay") ||
                it.contains(local.value) })
        }

    @Test fun newlyConfiguredProviderRechecksOffscreenAmbiguityWithoutFalseConfirmation() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val configured = java.util.concurrent.atomic.AtomicBoolean(false)
            val tvmaze = TvMazeProvider()
            val tmdb = io.github.gamesbyian.chunks.media.providers.TmdbProvider {
                if (configured.get()) "0123456789abcdef0123456789abcdef" else null
            }
            val wire = FakeMediaHttp()
                .on("api.tvmaze.com/search", body = fixture("tvmaze-search-the-office.json"))
                .on("api.themoviedb.org/3/search/tv", body = """
                    {"results":[{"id":2316,"name":"The Office",
                        "first_air_date":"2005-03-24","poster_path":null}]}
                """.trimIndent())
            val providers = listOf(tvmaze, tmdb)
            val assignments = InMemoryTransferMediaAssignmentStore()
            val c = TransferMediaController(
                MediaEnrichmentService(providers, wire, InMemoryMediaQueryCache(),
                    { clock.now }, clock::sleep),
                ArtworkRepository(wire, ArtworkDiskCache(File(dir, "ambiguous-provider")),
                    hostPolicyFor = { id -> providers.firstOrNull { it.info.id == id }?.info?.artworkHostPolicy }),
                { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined,
                { clock.now })
            val inventory = listOf(local to "The.Office.S03.720p.WEB-DL")
            c.enrichInventory(inventory)
            assertEquals(MediaAssignmentState.SUGGESTED, assignments.get(local)?.state)
            assertTrue(wire.requests.none { it.contains("api.themoviedb.org") })
            val initialCalls = wire.requests.size
            c.enrichInventory(inventory)
            assertEquals("Repeated inventory should not search an unchanged ambiguity",
                initialCalls, wire.requests.size)
            configured.set(true)
            c.onProviderConfigurationChanged()
            c.enrichInventory(inventory)
            assertEquals(MediaAssignmentState.SUGGESTED, assignments.get(local)?.state)
            assertNull("A later singleton response does not erase earlier same-title ambiguity",
                assignments.get(local)?.match)
            assertTrue(assignments.get(local)?.suggestions?.any { it.ref.provider == "tmdb" } == true)
            assertTrue(wire.requests.any { it.contains("api.themoviedb.org") })
            assertTrue(wire.requests.none { it.contains("720p") || it.contains("WEB-DL") ||
                it.contains(local.value) })
        }

    @Test fun futureArrivalRuleCannotOverwriteAnAlreadyVerifiedArtlessAssignmentDuringPosterRetry() =
        kotlinx.coroutines.runBlocking {
            settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
            val assignments = InMemoryTransferMediaAssignmentStore()
            val rules = InMemoryMediaRuleStore()
            val verified = MediaCandidate(
                io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("wikidata", "item", "Q9876"),
                MediaKind.MOVIE, "Hackers", 1995,
                attribution = MediaAttribution("Wikidata", "CC0", null))
            val unrelatedChoice = verified.copy(
                ref = io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("other", "movie", "wrong"))
            assignments.put(TransferMediaAssignment(local, MediaAssignmentState.AUTOMATIC,
                match = verified, lastStatus = MediaLookupStatus.MATCHED, updatedAtMs = clock.now))
            rules.put(MediaAssignmentRule("future-rule",
                MediaText.withoutArticle(MediaText.normalize("Hackers")),
                MediaAssignmentRule.familyOf(MediaKind.MOVIE), 1995,
                unrelatedChoice, clock.now))
            val tmdb = io.github.gamesbyian.chunks.media.providers.TmdbProvider {
                "0123456789abcdef0123456789abcdef"
            }
            val network = FakeMediaHttp().on("api.themoviedb.org/3/search/movie",
                body = """{"results":[]}""")
            val c = TransferMediaController(
                MediaEnrichmentService(listOf(tmdb), network, InMemoryMediaQueryCache(),
                    { clock.now }, clock::sleep),
                ArtworkRepository(network, ArtworkDiskCache(File(dir, "rule-artwork")),
                    hostPolicyFor = { tmdb.info.artworkHostPolicy }),
                { assignments }, { settings }, { MediaNetworkState(true, false) },
                CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined,
                { clock.now }, ruleStoreFactory = { rules })
            c.onProviderConfigurationChanged()
            c.enrichInventory(listOf(local to "Hackers.1995.1080p.BluRay.mkv"))
            val actual = assignments.get(local)
            assertEquals(MediaAssignmentState.AUTOMATIC, actual?.state)
            assertEquals("Q9876", actual?.match?.ref?.externalId)
            assertTrue("Artwork retry must never inherit a newly saved future-arrival rule",
                actual?.match?.artwork?.isEmpty() == true)
            assertTrue(network.requests.none { it.contains("1080p") || it.contains("BluRay") })
        }

    @Test fun localEmbeddedTagsDriveTheLookupAndOfferTheirCover() {
        val tagged = javaClass.classLoader!!.getResource("media-fixtures/embedded/tagged.flac")!!.readBytes()
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val mbHttp = FakeMediaHttp().on("musicbrainz.org", body = fixture("mb-releasegroup-search-ok-computer.json"))
        val service = MediaEnrichmentService(listOf(io.github.gamesbyian.chunks.media.providers.MusicBrainzProvider()), mbHttp,
            InMemoryMediaQueryCache(), { clock.now }, clock::sleep)
        val c = TransferMediaController(service, ArtworkRepository(mbHttp, ArtworkDiskCache(File(dir, "art2")), hostPolicyFor = { null }, memoryBytes = 1_000_000),
            { InMemoryTransferMediaAssignmentStore() }, { settings }, { MediaNetworkState(true, false) },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined, { clock.now })
        val files = listOf(
            MediaFileHint("cover.cbz"), MediaFileHint("rip/disc/00.flac", 30_000_000),
            MediaFileHint("rip/02.flac", 30_000_000), MediaFileHint("rip/01.FLAC", 30_000_000)
        )
        val flow = c.observe(local, "rip", files)
        val opened = mutableListOf<String>()
        c.inspectLocalEmbeddedMedia(local, files) {
            opened += it.path
            io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource(tagged)
        }
        assertEquals(listOf("rip/01.FLAC"), opened)
        assertEquals("OK Computer", flow.value.recognition.title); assertTrue(flow.value.embeddedTags!!.picture != null)
        c.lookup(local)
        assertEquals(MediaAssignmentState.AUTOMATIC, flow.value.state)
        assertTrue(mbHttp.requests.single { !it.contains("inc=genres") }.contains("artist%3A%22Radiohead%22"))
        c.importUserImage(local, flow.value.embeddedTags!!.picture!!) // "Use album art from the files"
        assertEquals(LOCAL_PROVIDER, flow.value.artworkSource!!.provider)
    }

    /** ffmpeg-generated M4V (H.264 + PNG `attached_pic`, written as an iTunes `covr` atom, title "Proof Movie"). */
    @Test fun m4vVideoOffersItsCoverButNeverAnAlbumIdentity() {
        val bytes = javaClass.classLoader!!.getResource("media-fixtures/embedded/attached-cover.m4v")!!.readBytes()
        val c = controller()
        val files = listOf(MediaFileHint("Some.Movie.2008/Some.Movie.2008.m4v", 2_000_000_000))
        val flow = c.observe(local, "Some.Movie.2008", files)
        val before = flow.value.recognition
        c.inspectLocalEmbeddedMedia(local, files) { io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource(bytes) }
        val tags = flow.value.embeddedTags!!
        assertTrue(tags.video); assertFalse(tags.hasIdentity)
        assertEquals("image/png", tags.pictureMime)
        assertEquals("Proof Movie", tags.title)
        assertEquals("Recognition is unchanged by a video's tags", before.title, flow.value.recognition.title)
        assertEquals(before.kind, flow.value.recognition.kind)
    }

    @Test fun chosenMovieRuleRequiresKnownYearAndRejectsRemakeAndUndatedTransfer() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller()
        val key = MediaTransferKey("local|" + "d".repeat(40))
        c.observe(key, "The.Thing.1080p.BluRay.mkv")
        val chosen = MediaCandidate(
            io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tmdb", "movie", "1091"),
            MediaKind.MOVIE, "The Thing", 1982,
            attribution = MediaAttribution("TMDB", "TMDB", null))
        c.choose(key, chosen)
        c.saveRuleFrom(key)
        val rule = c.rules().single()
        assertEquals(1982, rule.year)
        assertTrue(rule.matches(MediaRecognizer.recognize("The.Thing.1982.1080p.BluRay.mkv")))
        assertFalse(rule.matches(MediaRecognizer.recognize("The.Thing.2011.1080p.BluRay.mkv")))
        assertFalse(rule.matches(MediaRecognizer.recognize("The.Thing.1080p.BluRay.mkv")))
        assertFalse("Legacy yearless movie rules must fail closed",
            rule.copy(year = null).matches(MediaRecognizer.recognize("The.Thing.2011.mkv")))
        val sameTitleOtherServer = MediaTransferKey("rtorrent:seedbox-2|" + "d".repeat(40))
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP,
            c.observe(sameTitleOtherServer, "The.Thing.2011.1080p.BluRay.mkv").value.state)
    }

    @Test fun futureRuleCarriesChosenBannerAndTileCropAndPersists() {
        val c = controller()
        val key = MediaTransferKey("local|" + "f".repeat(40))
        c.observe(key, "Blade.Runner.1982.Final.Cut.mkv")
        val wide = ArtworkCandidate("tmdb", "https://image.tmdb.org/t/p/w780/back.jpg", ArtworkRole.BANNER)
        val film = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tmdb", "movie", "78"), MediaKind.MOVIE,
            "Blade Runner", 1982, attribution = MediaAttribution("TMDB", "TMDB", null), artwork = listOf(wide))
        c.choose(key, film); c.chooseBanner(key, wide); c.setSquareCrop(key, 1)
        c.setDetailFocus(c.confirmedAssignments().getValue(key), ArtworkRole.BANNER, TileFocus.encode(71))
        c.saveRuleFrom(key)
        val rule = c.rules().single()
        assertEquals(wide.url, rule.bannerUrl); assertEquals(1, rule.squareCrop)
        assertEquals("cropped banner and tile crop", io.github.gamesbyian.chunks.media.ui.ruleImageNames(rule))
        assertEquals(TileFocus.encode(71), rule.bannerFocus)
        // Persists exactly, and lands on a future arrival.
        val file = File(dir, "rules-roundtrip.json")
        FileMediaRuleStore(file).put(rule)
        assertEquals(rule, FileMediaRuleStore(file).all().single())
        val next = c.observe(MediaTransferKey("local|" + "9".repeat(40)), "Blade.Runner.1982.2160p.mkv")
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, next.value.state)
        assertEquals(TileFocus.encode(71), next.value.assignment!!.bannerFocus)
        assertEquals(wide.url, next.value.assignment!!.userBannerUrl); assertEquals(1, next.value.assignment!!.squareCrop)
    }

    @Test fun contradictoryOrUnknownChosenMovieYearDoesNotSeedFutureRule() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller()
        val key = MediaTransferKey("local|" + "e".repeat(40))
        c.observe(key, "The.Thing.2011.1080p.BluRay.mkv")
        val film = MediaCandidate(
            io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tmdb", "movie", "1091"),
            MediaKind.MOVIE, "The Thing", 1982,
            attribution = MediaAttribution("TMDB", "TMDB", null))
        c.choose(key, film)
        c.saveRuleFrom(key)
        assertTrue("A contradictory filename year must not seed a movie rule", c.rules().isEmpty())
        c.choose(key, film.copy(year = null))
        c.saveRuleFrom(key)
        assertTrue("An undated chosen film must not seed a title-only rule", c.rules().isEmpty())
    }
    @Test fun relatedChoiceRequiresTheReviewedNameAndSourceAndLiveAuthorization() {
        val c = controller()
        val source = MediaTransferKey("local|" + "a".repeat(40))
        val target = MediaTransferKey("local|" + "b".repeat(40))
        val origin = c.observe(source, "Babylon.5.S01E01.mkv")
        val other = c.observe(target, "Babylon.5.S01E02.mkv")
        val show = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_EPISODE, "Babylon 5", 1993, season = 1, episode = 1,
            attribution = MediaAttribution("TVmaze", "CC", null))
        c.choose(source, show)
        val choice = requireNotNull(origin.value.assignment)
        val old = c.relatedForChoice(source)
        assertEquals(target, old.single().key)
        c.observe(target, "Babylon.5.S01E03.mkv")
        c.applyChoiceTo(source, listOf(target), reviewed = old)
        assertNull(other.value.assignment)
        c.setSquareCrop(source, 1)
        c.applyChoiceTo(source, listOf(target), choice = choice)
        assertNull(other.value.assignment)
        c.applyChoiceTo(source, listOf(target), current = { false })
        assertNull(other.value.assignment)
        c.applyChoiceTo(source, listOf(target))
        assertEquals(3, other.value.match!!.episode)
        var visible = true
        val remote = MediaTransferKey("other|" + "c".repeat(40))
        val account = c.observe(remote, "Babylon.5.S01E04.mkv", isAuthorized = { visible })
        c.applyChoiceTo(source, listOf(remote))
        assertEquals(1, c.appliedUndoCount(source))
        visible = false
        assertEquals(0, c.appliedUndoCount(source))
        c.undoApplied(source)
        assertEquals(4, account.value.match!!.episode)
        visible = true
        c.undoApplied(source) { false }
        assertEquals(4, account.value.match!!.episode)
        c.undoApplied(source)
        assertNull(account.value.assignment)
    }

    @Test fun applyToRelatedCanBeUndoneExceptWhereChangedSince() {
        val c = controller()
        val k = { n: Int -> MediaTransferKey("local|" + "%040x".format(n)) }
        c.observe(k(1), "Babylon.5.S01E01.mkv"); val e2 = c.observe(k(2), "Babylon.5.S01E02.mkv"); val e3 = c.observe(k(3), "Babylon.5.S01E03.mkv")
        val show = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_EPISODE,
            "Babylon 5", 1993, season = 1, episode = 1, attribution = MediaAttribution("TVmaze", "CC", null))
        c.choose(k(1), show)
        assertEquals(0, c.appliedUndoCount(k(1)))
        c.applyChoiceTo(k(1), listOf(k(2), k(3)))
        assertEquals(2, c.appliedUndoCount(k(1)))
        c.useCategoryArt(k(3), MediaKind.DOCUMENT) // a later explicit change wins
        assertEquals(1, c.appliedUndoCount(k(1)))
        c.undoApplied(k(1))
        assertNull(e2.value.assignment)
        assertEquals(MediaAssignmentState.CATEGORY_ART_BY_USER, e3.value.state)
        assertEquals(0, c.appliedUndoCount(k(1)))
        assertEquals("The source keeps its own choice", MediaAssignmentState.CHOSEN_BY_USER, c.observe(k(1), "Babylon.5.S01E01.mkv").value.state)
    }

    @Test fun seasonRulesWinOverShowRulesAndCarryOnlyAValidChosenPoster() {
        val rules = File(dir, "season-rules.json")
        fun ctl() = TransferMediaController(
            MediaEnrichmentService(listOf(TvMazeProvider()), http, InMemoryMediaQueryCache(), { clock.now }, clock::sleep),
            ArtworkRepository(http, ArtworkDiskCache(File(dir, "art")), hostPolicyFor = { TvMazeProvider().info.artworkHostPolicy }, memoryBytes = 4_000_000),
            { FileTransferMediaAssignmentStore(File(dir, "assign.json")) }, { settings }, { MediaNetworkState(true, false) },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined, { clock.now },
            ruleStoreFactory = { FileMediaRuleStore(rules) })
        val c = ctl()
        val k = { n: Int -> MediaTransferKey("local|" + "%040x".format(n)) }
        val s2Poster = ArtworkCandidate("tvmaze", "https://static.tvmaze.com/s2.jpg", ArtworkRole.POSTER, season = 2)
        val alt = ArtworkCandidate("tvmaze", "https://static.tvmaze.com/alt.jpg", ArtworkRole.POSTER)
        val show = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_EPISODE,
            "Babylon 5", 1993, season = 2, episode = 7, attribution = MediaAttribution("TVmaze", "CC", null), artwork = listOf(
                ArtworkCandidate("tvmaze", "https://static.tvmaze.com/main.jpg", ArtworkRole.POSTER), alt, s2Poster))
        c.observe(k(1), "Babylon.5.S02E07.mkv"); c.choose(k(1), show)
        c.choosePoster(k(1), alt); c.saveRuleFrom(k(1))           // whole show, alternate poster
        c.choosePoster(k(1), s2Poster); c.saveRuleFrom(k(1), seasonOnly = true) // season 2, season poster
        assertEquals(setOf(null, 2), c.rules().map { it.season }.toSet())
        val c2 = ctl() // persisted across a restart
        val s2 = c2.observe(k(2), "Babylon.5.S02E08.mkv"); val s3 = c2.observe(k(3), "Babylon.5.S03E01.mkv")
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, s2.value.state)
        assertEquals(s2Poster.url, s2.value.assignment!!.userPosterUrl)
        assertEquals(alt.url, s3.value.assignment!!.userPosterUrl)
        assertEquals(2, c2.ruleFor(k(2))!!.season); assertNull(c2.ruleFor(k(3))!!.season)
        c2.removeRule(c2.ruleFor(k(2))!!.id)
        val c3 = ctl(); val later = c3.observe(k(4), "Babylon.5.S02E09.mkv")
        assertEquals(listOf<Int?>(null), c3.rules().map { it.season }) // the show rule remains
        assertEquals(alt.url, later.value.assignment!!.userPosterUrl)
    }
    @Test fun futureArrivalRulesFillOnlyUnassignedMatchingTransfersAndPersist() {
        val rules = File(dir, "rules.json")
        fun ctl() = TransferMediaController(
            MediaEnrichmentService(listOf(TvMazeProvider()), http, InMemoryMediaQueryCache(), { clock.now }, clock::sleep),
            ArtworkRepository(http, ArtworkDiskCache(File(dir, "art")), hostPolicyFor = { TvMazeProvider().info.artworkHostPolicy }, memoryBytes = 4_000_000),
            { FileTransferMediaAssignmentStore(File(dir, "assign.json")) }, { settings }, { MediaNetworkState(true, false) },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Dispatchers.Unconfined, { clock.now },
            ruleStoreFactory = { FileMediaRuleStore(rules) })
        val c = ctl()
        val k = { n: Int -> MediaTransferKey("local|" + "%040x".format(n)) }
        c.observe(k(1), "Babylon.5.S02E07.mkv")
        val show = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"), MediaKind.TV_EPISODE,
            "Babylon 5", 1993, season = 2, episode = 7, attribution = MediaAttribution("TVmaze", "CC", null))
        c.choose(k(1), show); c.saveRuleFrom(k(1))
        assertEquals(1, c.rules().size)
        // New process; a future arrival inherits the rule with its own episode, without any lookup.
        val c2 = ctl()
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        kotlinx.coroutines.runBlocking { c2.enrichInventory(listOf(k(2) to "Babylon 5 S04E03 720p.mkv")) }
        val arrival = c2.observe(k(2), "Babylon 5 S04E03 720p.mkv")
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, arrival.value.state); assertEquals(4, arrival.value.match!!.season)
        assertEquals(3, arrival.value.match!!.episode)
        assertTrue(c2.setAutomaticLookupEnabled(k(6), false))
        val excludedArrival = c2.observe(k(6), "Babylon 5 S04E04.mkv")
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, excludedArrival.value.state)
        assertEquals(MediaKind.TV_EPISODE, excludedArrival.value.recognition.kind)
        settings = MediaPrivacySettings(onlineLookupConsent = false)
        val unrelated = c2.observe(k(3), "Babylon.Berlin.S01E01.mkv"); assertEquals(MediaAssignmentState.NOT_LOOKED_UP, unrelated.value.state)
        assertTrue(http.requests.none { it.contains("search/shows") })
        // Existing decisions are never overridden; removing the rule stops future inheritance.
        assertNotNull(c2.ruleFor(k(2)))
        c2.removeRule(c2.rules().single().id)
        assertEquals(MediaAssignmentState.NOT_LOOKED_UP, ctl().observe(k(4), "Babylon.5.S05E01.mkv").value.state)
        assertEquals(MediaAssignmentState.CHOSEN_BY_USER, ctl().observe(k(2), "Babylon 5 S04E03 720p.mkv").value.state)
    }
    @Test fun settingsChangesNeverRescanAnObservationWhoseAuthorizationEnded() {
        var authorized = true
        val c = controller()
        c.observe(server, name, isAuthorized = { authorized })
        authorized = false // privacy gate disposed the remote screen
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        c.onSettingsChanged()
        assertTrue(http.requests.isEmpty())
    }

    @Test fun localV2OptOutStillSuppressesProvidersAfterHybridBinding() {
        val environment = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
        val digest = "b".repeat(64)
        val topic = UnifiedTransferKey.of(environment, digest)
        val full = UnifiedTransferKey.verified(environment,
            io.github.gamesbyian.chunks.model.TorrentIdentity("a".repeat(40), digest))
        val key = MediaTransferKey.of(full)
        assertTrue(controller().prepareForAdd(topic, allowAutomaticLookup = false))
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val restored = controller()
        assertTrue(restored.prepareForAdd(full, allowAutomaticLookup = true))
        assertFalse(restored.observe(key, name).value.automaticLookupEnabled)
        kotlinx.coroutines.runBlocking { restored.enrichInventory(listOf(key to name)) }
        restored.onSettingsChanged()
        assertTrue(http.requests.isEmpty())
        controller().observe(server, name)
        assertTrue(http.requests.isNotEmpty())
    }

    @Test fun manualCopyCarriesOnlyExclusionFromTheExactServerBeforeLocalObservation() {
        val hash = "a".repeat(40)
        val c = controller()
        assertTrue(c.setAutomaticLookupEnabled(server, false))
        assertTrue(c.prepareJobCopy(hash, "rtorrent:seedbox-1", "local"))
        assertTrue(c.observe(local, name).value.automaticLookupEnabled)
        assertTrue(c.prepareJobCopy(hash, "rtorrent:seedbox-2", "local"))
        assertFalse(c.observe(local, name).value.automaticLookupEnabled)
        assertTrue(c.setAutomaticLookupEnabled(server, true))
        assertTrue(c.prepareJobCopy(hash, "rtorrent:seedbox-2", "local"))
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        controller().observe(local, name)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun lateCopyPersistsOnlyExclusionBeforeObservationAndDoesNotLiftPriorOptOut() {
        val hash = "a".repeat(40)
        val remote = "rtorrent:seedbox-2"
        val c = controller()
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        assertTrue(c.prepareLateCopy(hash, remote))
        assertTrue(c.setAutomaticLookupEnabled(local, true))
        assertTrue(c.prepareLateCopy(hash, remote))
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        controller().observe(server, name)
        assertTrue(http.requests.isEmpty())
        controller().observe(local, name)
        assertTrue(http.requests.isNotEmpty())
    }

    @Test fun excludedTransferNeverQueuesProvidersAcrossObservationInventoryAndRestart() {
        val c = controller()
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        c.observe(local, name)
        kotlinx.coroutines.runBlocking { c.enrichInventory(listOf(local to name)) }
        c.onSettingsChanged()
        controller().observe(local, name)
        assertTrue(http.requests.isEmpty())
        controller().observe(server, name)
        assertTrue(http.requests.isNotEmpty()) // same hash, independent environment
    }

    @Test fun consentedFirstAddThenSecondAddOptOutKeepsProviderRequestCountUnchanged() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val client = EnvironmentId("rtorrent:seedbox-2")
        val first = UnifiedTransferKey.of(client, "a".repeat(40))
        val second = UnifiedTransferKey.of(client, "b".repeat(40))
        val secondKey = MediaTransferKey.of(second)
        val secondName = "Firefly.S01E01.1080p.WEB-DL.mkv"
        val c = controller()

        // First Add is authorized. Its provider requests are the positive
        // witness that consent is active and the fake HTTP adapter records use.
        assertTrue(c.prepareForAdd(first, allowAutomaticLookup = true))
        c.observe(server, name)
        kotlinx.coroutines.runBlocking { c.enrichInventory(listOf(server to name)) }
        assertTrue("Consented first Add must exercise the provider", http.requests.isNotEmpty())
        val afterFirst = http.requests.size

        // A second Add on the SAME authenticated client opts out before the
        // exact job can appear in either the visible or full-inventory feed.
        assertTrue(c.prepareForAdd(second, allowAutomaticLookup = false))
        val secondState = c.observe(secondKey, secondName)
        assertFalse("Second Add keeps its own independent opt-out",
            secondState.value.automaticLookupEnabled)
        kotlinx.coroutines.runBlocking {
            c.enrichInventory(listOf(server to name, secondKey to secondName))
        }
        assertEquals("No provider request for opted-out second Add with consent active",
            afterFirst, http.requests.size)

        // Reconnect/restart with the same observed exact job cannot silently
        // resume enrichment from fresh inventory or settings re-evaluation.
        val restored = controller()
        assertFalse(restored.observe(secondKey, secondName).value.automaticLookupEnabled)
        kotlinx.coroutines.runBlocking {
            restored.enrichInventory(listOf(secondKey to secondName))
        }
        restored.onSettingsChanged()
        assertEquals("Second-Add opt-out survives a new controller and inventory",
            afterFirst, http.requests.size)

        // The original title was Babylon 5. Firefly has a different query,
        // never requested before this point; a later, non-excluded control
        // proves that the empty HTTP delta above cannot be a cache hit,
        // disabled provider or withdrawn global consent.
        val control = UnifiedTransferKey.of(client, "c".repeat(40))
        assertTrue(restored.prepareForAdd(control, allowAutomaticLookup = true))
        clock.now += 60_000 // Never mistake a provider cooldown for an opt-out.
        restored.observe(MediaTransferKey.of(control), secondName)
        assertTrue("Same uncached title without opt-out must contact the provider",
            http.requests.size > afterFirst)
    }

    @Test fun addAdmissionExcludesBeforeTheFirstObservationAndSurvivesRestart() {
        val key = UnifiedTransferKey.of(EnvironmentId("local"), "a".repeat(40))
        assertTrue(controller().prepareForAdd(key, allowAutomaticLookup = false))
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        controller().observe(local, name)
        assertTrue(http.requests.isEmpty())
        controller().observe(server, name)
        assertTrue(http.requests.isNotEmpty())
    }

    @Test fun defaultAddAdmissionNeverReenablesAnExistingExclusion() {
        val key = UnifiedTransferKey.of(EnvironmentId("local"), "a".repeat(40))
        val c = controller()
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        assertTrue(c.prepareForAdd(key, allowAutomaticLookup = true))
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        controller().observe(local, name)
        assertTrue(http.requests.isEmpty())
    }

    @Test fun failedOptOutPersistenceRefusesAddAdmissionWithoutProviderRequests() {
        File(dir, "automation.json").writeText("unreadable preferences")
        val key = UnifiedTransferKey.of(EnvironmentId("local"), "a".repeat(40))
        assertFalse(controller().prepareForAdd(key, allowAutomaticLookup = false))
        assertTrue(http.requests.isEmpty())
    }

    @Test fun togglingAutomaticLookupPreservesManualIdentification() {
        val c = controller()
        val flow = c.observe(local, name)
        val choice = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_SERIES, "Babylon 5", attribution = MediaAttribution("TVmaze", "CC", null))
        c.choose(local, choice)
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        assertEquals(choice, flow.value.match)
        assertFalse(flow.value.automaticLookupEnabled)
        c.reset(local)
        assertFalse(c.observe(local, name).value.automaticLookupEnabled)
        assertTrue(c.setAutomaticLookupEnabled(local, true))
        assertTrue(flow.value.automaticLookupEnabled)
    }

    @Test fun exclusionDuringProviderSearchBlocksFurtherRequestsAndDiscardsTheResult() {
        lateinit var c: TransferMediaController
        val gated = object : MediaHttp by http {
            override fun get(url: String, hosts: MediaHostPolicy, headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                val response = http.get(url, hosts, headers, maxBytes)
                assertTrue(c.setAutomaticLookupEnabled(local, false))
                return response
            }
        }
        c = controller(gated)
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val state = c.observe(local, name)
        assertEquals(1, http.requests.size)
        assertNull(state.value.match)
        assertFalse(state.value.automaticLookupEnabled)
        assertNull(FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(local))
    }

    @Test fun committedObserverLoadsAnExistingAssignmentAfterInitiallyDeniedAuthorization() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller()
        val choice = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_SERIES, "Babylon 5", artwork = listOf(ArtworkCandidate("tvmaze", "https://static.tvmaze.com/cover.jpg", ArtworkRole.SQUARE)),
            attribution = MediaAttribution("TVmaze", "CC", null))
        var authorized = false
        val state = c.observe(local, name, isAuthorized = { authorized })
        c.choose(local, choice)
        assertTrue(http.requests.isEmpty())
        authorized = true
        c.refreshAutomatic(local)
        assertNotNull(state.value.artwork)
        assertEquals(1, http.requests.size)
    }

    @Test fun exclusionBeforeQueuedAutomaticArtworkExecutionSendsNoImageRequest() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val tasks = java.util.ArrayDeque<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { tasks.add(block) }
        }
        val c = controller(artDispatcher = dispatcher)
        // A consented automatic match can finish metadata lookup before its image is dispatched.
        // A later exact-job exclusion must fence the queued automatic image request.
        val state = c.observe(local, name)
        assertEquals(MediaAssignmentState.AUTOMATIC, state.value.state)
        assertTrue(tasks.isNotEmpty())
        val metadataRequests = http.requests.size
        assertTrue(metadataRequests > 0)
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
        assertEquals("Queued automatic artwork request was fenced", metadataRequests, http.requests.size)
        assertTrue(http.requests.none { it.contains("static.tvmaze.com") })
        assertNull(state.value.artwork)
    }

    @Test fun anAuthorizedObserverHandoffDoesNotLoseTheInFlightLookup() {
        lateinit var c: TransferMediaController
        var first = true
        val firstPermit = { first }
        val secondPermit = { true }
        var handedOff = false
        val changing = object : MediaHttp by http {
            override fun get(url: String, hosts: MediaHostPolicy, headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                val response = http.get(url, hosts, headers, maxBytes)
                if (!handedOff) {
                    handedOff = true
                    first = false
                    c.stopObserving(local, firstPermit)
                    c.observe(local, name, isAuthorized = secondPermit)
                    c.refreshAutomatic(local)
                }
                return response
            }
        }
        c = controller(changing)
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val state = c.observe(local, name, isAuthorized = firstPermit)
        assertEquals(MediaAssignmentState.AUTOMATIC, state.value.state)
        assertEquals("Babylon 5", state.value.match!!.title)
    }

    @Test fun anUncachedPriorChoiceNeverFetchesArtworkWithoutProviderConsent() {
        val c = controller()
        val state = c.observe(local, name)
        c.choose(local, MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_SERIES, "Babylon 5", artwork = listOf(ArtworkCandidate("tvmaze", "https://static.tvmaze.com/cover.jpg", ArtworkRole.SQUARE)),
            attribution = MediaAttribution("TVmaze", "CC", null)))
        c.requestPoster(local)
        assertTrue(http.requests.isEmpty())
        assertNotNull(state.value.match)
        assertNull(state.value.artwork)
    }

    @Test fun negativeIdentificationExpiresAcrossRestartWithoutOverridingExclusion() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        http.routes.removeAll { it.contains == "/search/shows" }
        http.on("/search/shows", status = 404)
        val c = controller()
        kotlinx.coroutines.runBlocking { c.enrichInventory(listOf(local to name)) }
        assertEquals(MediaAssignmentState.COULDNT_IDENTIFY,
            FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(local)!!.state)
        val before = http.requests.size
        http.routes.removeAll { it.contains == "/search/shows" }
        http.on("/search/shows", body = fixture("tvmaze-search-babylon5.json"))
        clock.now += MediaEnrichmentService.NOT_FOUND_TTL_MS - 1
        kotlinx.coroutines.runBlocking { controller().enrichInventory(listOf(local to name)) }
        assertEquals(before, http.requests.size)
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        clock.now += 2
        kotlinx.coroutines.runBlocking { controller().enrichInventory(listOf(local to name)) }
        assertEquals(before, http.requests.size)
        val restored = controller()
        assertTrue(restored.setAutomaticLookupEnabled(local, true))
        kotlinx.coroutines.runBlocking { restored.enrichInventory(listOf(local to name)) }
        assertEquals(MediaAssignmentState.AUTOMATIC,
            FileTransferMediaAssignmentStore(File(dir, "assign.json")).get(local)!!.state)
        assertTrue(http.requests.size > before)
    }

    @Test fun userChoiceWinsAgainstAnAutomaticResultAtTheStoreCommitBoundary() = choiceWinsAtCommit(true)
    @Test fun userChoiceWinsAgainstAnExplicitLookupAtTheStoreCommitBoundary() = choiceWinsAtCommit(false)


    private fun choiceWinsAtCommit(automatic: Boolean) {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = automatic)
        val parent = kotlinx.coroutines.SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Default)
        val reachedCommit = java.util.concurrent.CountDownLatch(1)
        val releaseCommit = java.util.concurrent.CountDownLatch(1)
        val manualStored = java.util.concurrent.CountDownLatch(1)
        val blockOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val backing = InMemoryTransferMediaAssignmentStore()
        val store = object : TransferMediaAssignmentStore by backing {
            override fun put(a: TransferMediaAssignment) {
                if (a.state == MediaAssignmentState.AUTOMATIC && blockOnce.compareAndSet(true, false)) {
                    reachedCommit.countDown()
                    check(releaseCommit.await(10, java.util.concurrent.TimeUnit.SECONDS))
                }
                backing.put(a)
                if (a.state == MediaAssignmentState.CHOSEN_BY_USER) manualStored.countDown()
            }
        }
        val c = TransferMediaController(
            MediaEnrichmentService(listOf(TvMazeProvider()), http, InMemoryMediaQueryCache(), { clock.now }, clock::sleep),
            ArtworkRepository(http, ArtworkDiskCache(File(dir, "race-art")), hostPolicyFor = { TvMazeProvider().info.artworkHostPolicy }),
            { store }, { settings }, { MediaNetworkState(true, false) }, work,
            Dispatchers.Default, Dispatchers.Default, { clock.now })
        suspend fun awaitIdle() = kotlinx.coroutines.withTimeout(10_000) {
            while (parent.children.any()) kotlinx.coroutines.delay(10)
        }
        try {
            c.observe(local, name)
            if (!automatic) {
                kotlinx.coroutines.runBlocking { awaitIdle() }
                c.lookup(local)
            }
            assertTrue(reachedCommit.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val chosen = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "57926"),
                MediaKind.TV_SERIES, "Chosen deliberately", attribution = MediaAttribution("TVmaze", "CC", null))
            c.choose(local, chosen)
            // Either write order must preserve the deliberate edit. The old path permits the
            // edit to finish before its stale lookup commits; an atomic commit serializes them.
            manualStored.await(2, java.util.concurrent.TimeUnit.SECONDS)
            releaseCommit.countDown()
            kotlinx.coroutines.runBlocking { awaitIdle() }
            assertEquals(MediaAssignmentState.CHOSEN_BY_USER, backing.get(local)!!.state)
            assertEquals(chosen, backing.get(local)!!.match)
            assertEquals(chosen, c.observe(local, name).value.match)
        } finally {
            releaseCommit.countDown()
            parent.cancel()
        }
    }
    @Test fun manualSearchStopsWhenConsentIsWithdrawnDuringTheFirstResponse() = interruptedSearch(true)
    @Test fun manualSearchStopsWhenItsObservationIsClosedDuringTheFirstResponse() = interruptedSearch(false)

    private fun interruptedSearch(withdrawConsent: Boolean) {
        var authorized = true
        val changing = object : MediaHttp by http {
            override fun get(url: String, hosts: MediaHostPolicy, headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                val response = http.get(url, hosts, headers, maxBytes)
                if (withdrawConsent) settings = settings.copy(onlineLookupConsent = false) else authorized = false
                return response
            }
        }
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val c = controller(changing)
        val state = c.observe(local, name, isAuthorized = { authorized })
        c.search(local, MediaKind.TV_EPISODE, "Babylon 5", year = 1993, season = 2, episode = 7)
        assertEquals(1, http.requests.size)
        assertNull(state.value.searchResults)
        assertFalse(state.value.busy)
    }

    @Test fun gallerySquareRequestsStopAfterConsentWithdrawal() = interruptedGallery(false)
    @Test fun galleryPosterRequestsStopAfterConsentWithdrawal() = interruptedGallery(true)

    private fun interruptedGallery(posters: Boolean) {
        val changing = object : MediaHttp by http {
            override fun get(url: String, hosts: MediaHostPolicy, headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                val response = http.get(url, hosts, headers, maxBytes)
                settings = settings.copy(onlineLookupConsent = false)
                return response
            }
        }
        val c = controller(changing)
        c.observe(local, name)
        c.choose(local, galleryChoice()) // offline choice; no image fetched yet
        assertTrue(http.requests.isEmpty())
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val result = kotlinx.coroutines.runBlocking {
            if (posters) c.posterAlternatives(local) else c.alternatives(local)
        }
        assertEquals(1, http.requests.size)
        assertTrue(result.isEmpty())
    }

    @Test fun excludedTransfersStillAllowExplicitArtworkCorrection() {
        val c = controller()
        val state = c.observe(local, name)
        c.choose(local, galleryChoice())
        assertTrue(c.setAutomaticLookupEnabled(local, false))
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = false)
        val result = kotlinx.coroutines.runBlocking { c.alternatives(local) }
        assertEquals(2, result.size)
        assertEquals(2, http.requests.size)
        assertFalse(state.value.automaticLookupEnabled)
    }

    private fun galleryChoice() = MediaCandidate(io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
        MediaKind.TV_SERIES, "Babylon 5", artwork = listOf(
            ArtworkCandidate("tvmaze", "https://static.tvmaze.com/first.jpg", ArtworkRole.POSTER),
            ArtworkCandidate("tvmaze", "https://static.tvmaze.com/second.jpg", ArtworkRole.POSTER)),
        attribution = MediaAttribution("TVmaze", "CC", null))


    @Test fun providerDisableDuringVisibleArtworkHttpCannotPersistLatePoster() {
        settings = MediaPrivacySettings(onlineLookupConsent = true, automaticLookup = true)
        val tv = TvMazeProvider()
        val wire = FakeMediaHttp().onBytes("static.tvmaze.com", jpeg(),
            headers = mapOf("Content-Type" to "image/jpeg"))
        val match = MediaCandidate(
            io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_SERIES, "Babylon 5", 1993,
            artwork = listOf(ArtworkCandidate("tvmaze",
                "https://static.tvmaze.com/late-revoked-poster.jpg", ArtworkRole.POSTER)),
            attribution = MediaAttribution("TVmaze", "CC", null))
        val saved = InMemoryTransferMediaAssignmentStore()
        saved.put(TransferMediaAssignment(local, MediaAssignmentState.AUTOMATIC,
            match = match, updatedAtMs = clock.now))
        val disk = ArtworkDiskCache(File(dir, "provider-revoked-visible"))
        lateinit var controller: TransferMediaController
        var disableOnce = true
        val intercepted = object : MediaHttp by wire {
            override fun get(url: String, hosts: MediaHostPolicy,
                             headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
                val response = wire.get(url, hosts, headers, maxBytes)
                if (disableOnce && url.contains("static.tvmaze.com")) {
                    disableOnce = false
                    settings = settings.copy(disabledProviders = setOf(tv.info.id))
                    controller.onProviderConfigurationChanged()
                }
                return response
            }
        }
        val artworkRepo = ArtworkRepository(intercepted, disk,
            hostPolicyFor = { id ->
                if (id == tv.info.id && settings.providerOn(tv.info))
                    tv.info.artworkHostPolicy else null
            })
        controller = TransferMediaController(
            MediaEnrichmentService(listOf(tv), intercepted, InMemoryMediaQueryCache(),
                { clock.now }, clock::sleep),
            artworkRepo, { saved }, { settings }, { MediaNetworkState(true, false) },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
            Dispatchers.Unconfined, { clock.now })
        val visible = controller.observe(local, name)
        assertTrue(disableOnce.not())
        assertEquals(1, wire.requests.size)
        assertFalse("An in-flight response must not repopulate art after provider revocation",
            artworkRepo.hasCachedSquare(match.artwork, match.kind.preferredArtworkRole))
        assertNull(visible.value.artwork)
        assertEquals(MediaAssignmentState.AUTOMATIC, saved.get(local)?.state)

        settings = settings.copy(disabledProviders = emptySet())
        controller.onProviderConfigurationChanged()
        assertTrue("Re-enabling the provider may fetch the still-verified original poster",
            artworkRepo.hasCachedSquare(match.artwork, match.kind.preferredArtworkRole))
        assertNotNull(visible.value.artwork)
        assertEquals(2, wire.requests.size)

        settings = settings.copy(disabledProviders = setOf(tv.info.id))
        controller.onProviderConfigurationChanged()
        val offline = ArtworkRepository(FakeMediaHttp(), disk, hostPolicyFor = { null })
        assertTrue("Revoking the provider must not destroy already cached legitimate art",
            offline.load(match.artwork, match.kind.preferredArtworkRole, allowNetwork = false)
                is io.github.gamesbyian.chunks.media.artwork.ArtworkLoadResult.Loaded)
    }


    @Test fun disabledProviderWithSavedPosterExplainsConfigurationRatherThanNetworkFailure() {
        val tv = TvMazeProvider()
        settings = MediaPrivacySettings(onlineLookupConsent = true,
            automaticLookup = true, disabledProviders = setOf(tv.info.id))
        val imageUrl = "https://static.tvmaze.com/saved-disabled.jpg"
        val wire = FakeMediaHttp().onBytes("static.tvmaze.com", jpeg(),
            headers = mapOf("Content-Type" to "image/jpeg"))
        val match = MediaCandidate(
            io.github.gamesbyian.chunks.model.MediaMetadataCacheKey("tvmaze", "show", "475"),
            MediaKind.TV_SERIES, "Babylon 5", 1993,
            artwork = listOf(ArtworkCandidate(tv.info.id, imageUrl, ArtworkRole.POSTER)),
            attribution = MediaAttribution("TVmaze", "CC BY-SA 4.0", null))
        val stored = InMemoryTransferMediaAssignmentStore()
        stored.put(TransferMediaAssignment(local, MediaAssignmentState.AUTOMATIC,
            match = match, updatedAtMs = clock.now))
        val c = TransferMediaController(
            MediaEnrichmentService(listOf(tv), wire, InMemoryMediaQueryCache(),
                { clock.now }, clock::sleep),
            ArtworkRepository(wire, ArtworkDiskCache(File(dir, "disabled-art-reason")),
                hostPolicyFor = { id ->
                    if (id == tv.info.id && settings.providerOn(tv.info))
                        tv.info.artworkHostPolicy else null
                }),
            { stored }, { settings }, { MediaNetworkState(true, false) },
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
            Dispatchers.Unconfined, { clock.now })
        val observed = c.observe(local, name)
        assertEquals(MediaAssignmentState.AUTOMATIC, observed.value.state)
        assertNull(observed.value.artwork)
        assertTrue("Saved verified identity needs an actionable provider configuration reason",
            observed.value.automaticMessage.orEmpty().contains("disabled or needs configuration"))
        assertTrue("A disabled provider must receive no image HTTP", wire.requests.isEmpty())
        assertEquals(match.ref, stored.get(local)?.match?.ref)

        settings = settings.copy(disabledProviders = emptySet())
        c.onProviderConfigurationChanged()
        assertNotNull("Re-enabling the provider fetches art for the same saved identity",
            observed.value.artwork)
        assertEquals(match.ref, stored.get(local)?.match?.ref)
        assertEquals(1, wire.requests.size)
        assertNull(observed.value.automaticMessage)
    }

}
