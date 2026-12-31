package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.LocalTransferConditions
import io.github.gamesbyian.chunks.DeviceTransferConditions

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.discovery.FeedAutoIntake.State
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FeedAutoIntakeTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val feed = FeedSubscription("feed-1", "Releases", "https://feeds.example/rss?key=secret", 1000L)
    private val filterText = "ubuntu"
    private var now = 10_000_000L

    private class MemoryGate(var saved: DiscoveryGate.Settings) : DiscoveryGate.Store {
        override fun read() = saved
        override fun write(settings: DiscoveryGate.Settings): Boolean { saved = settings; return true }
    }

    /** A minimal client: Add registers the exact hash in its requested state unless told to lose the reply. */
    private class Client : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val listed = linkedMapOf<String, ClientTorrent>()
        val adds = mutableListOf<ClientAddRequest>()
        var loseReply = false
        var registerOnLoss = false
        var sessionDown = false
        override suspend fun session() = if (sessionDown) throw IOException("down") else ClientSessionInfo(kind, "test", "/dl",
            setOf(ClientCapability.ADD_MAGNET, ClientCapability.ADD_TORRENT_FILE, ClientCapability.ADD_STOPPED, ClientCapability.ADD_TO_DIRECTORY))
        override suspend fun torrents() = listed.values.toList()
        var challenge: suspend () -> Unit = {}
        var afterLookup: () -> Unit = {}
        override suspend fun torrent(hash: String) = listed[hash].also { afterLookup() }
        override suspend fun files(hash: String) = emptyList<io.github.gamesbyian.chunks.rpc.ClientFile>()
        override suspend fun add(request: ClientAddRequest) {
            challenge()
            adds += request
            val hash = request.source.infoHash
            if (!loseReply || registerOnLoss) listed[hash] = ClientTorrent(hash, "x",
                if (request.startNow) ClientRunState.DOWNLOADING else ClientRunState.STOPPED, 1, 0, 0, 0, request.directory?.takeUnless { ignoresFolder } ?: "/dl")
            if (loseReply) throw IOException("reset")
        }
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
        val categories = mutableMapOf<String, String>()
        var labelsFail = false
        var ignoresFolder = false
        override val reportsLabels get() = true
        override suspend fun labels(hash: String) = if (labelsFail) throw IOException("down") else listOf(
            io.github.gamesbyian.chunks.rpc.ClientLabelField("category", true, listOfNotNull(categories[hash]), emptyList(), createdFirst = true))
        override suspend fun changeLabel(hash: String, fresh: io.github.gamesbyian.chunks.rpc.ClientLabelField, label: String, on: Boolean) {
            categories[hash] = label
        }
    }

    private fun hash(n: Int) = "%040x".format(n)
    private fun entry(n: Int, title: String = "ubuntu $n", magnet: String? = "magnet:?xt=urn:btih:${hash(n)}&dn=x",
                      infoHash: String? = hash(n), conflicting: Boolean = false) =
        FeedEntry("item-$n", title, magnet, null, infoHash, null, null, null, conflictingIdentity = conflicting)

    private lateinit var store: FeedAutoIntake.Store
    private lateinit var gateStore: MemoryGate
    private lateinit var gate: DiscoveryGate
    private var entries = listOf<FeedEntry>()
    private var truncated = false
    private var fetches = 0

    @Before fun setUp() {
        context.getSharedPreferences("chunks_feed_auto_intake_v1", 0).edit().clear().commit()
        store = FeedAutoIntake.Store(context)
        gateStore = MemoryGate(DiscoveryGate.Settings(enabled = true, automaticIntake = true))
        gate = DiscoveryGate(gateStore)
        assertTrue(store.setRule(FeedAutoIntake.Rule(feed.id, FeedAutoIntake.binding(feed),
            DiscoveryWatchPolicy.filterIdentity(filterText), "client-1", start = true), feed.id))
    }

    private var observations = DeviceTransferConditions(null, null, null, null)
    private fun runner() = FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf(filterText) }, { _, ticket, active ->
        fetches++
        if (!active() || !gate.stillAllowed(ticket)) FeedFetch.Stopped
        else FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, truncated), now)
    }, clock = { now }, device = { observations })

    private fun tick(client: Client, owner: () -> Boolean = { true }) = runBlocking {
        runner().tick("client-1", owner) { ClientOperations(client, 2, 1) }
    }

    private fun later() { now += FeedAutoIntake.INTERVAL_MS + 1 }

    @Test fun aRuleSaysWhatItAddedOnceWithoutNamesAndALockTakesTheNoticeAway() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        org.robolectric.Shadows.shadowOf(manager).setNotificationsEnabled(true)
        fun shown() = manager.activeNotifications.singleOrNull { it.id == FeedIntakeNotice.ID }?.notification?.extras
            ?.let { it.getString("android.title") + ". " + it.getString("android.text") }
        val rule = store.rules().getValue(feed.id)
        val client = Client()
        fun check(vararg numbers: Int) {
            later()
            entries = entries + numbers.map { entry(it, title = "ubuntu secret $it") }
            runBlocking {
                FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf(filterText) },
                    { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now },
                    notice = { confirmed, local -> FeedIntakeNotice.post(context, confirmed, local) })
                    .tick("client-1", { true }) { ClientOperations(client, 2, 1) }
            }
        }
        check(1)
        check(2)
        assertNull("not asked for", shown())
        assertTrue(store.setRule(rule.copy(notify = true), feed.id))
        store = FeedAutoIntake.Store(context)
        assertTrue(store.rules().getValue(feed.id).notify)
        check(3)
        assertNull("the first check only records", shown())
        check(4, 5)
        assertEquals("2 transfers added by feed rules. Discover lists what your feed rules did.", shown())
        client.loseReply = true
        check(6)
        assertEquals("2 transfers added by feed rules. 1 more not confirmed. Check the client. Discover lists what your feed rules did.", shown())
        check()
        assertFalse(shown()!!.contains("secret"))
        val locks = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore(context)
        val scope = io.github.gamesbyian.chunks.TransferCollectionStore.LOCAL_ENGINE_SCOPE
        assertTrue(locks.setMode(scope, io.github.gamesbyian.chunks.privacy.TransferLockMode.entries.last { it.name != "NEVER" }, false))
        assertNull(shown())
        FeedIntakeNotice.post(context, confirmed = true, local = true)
        assertNull("a locked device list says nothing", shown())
        assertTrue(locks.setMode(scope, io.github.gamesbyian.chunks.privacy.TransferLockMode.NEVER, true))
    }

    /** The two texts trade places: only the typed reason may decide between "present" and "try again". */
    @Test fun aTranslationNeverDecidesWhatHappensToAnItem() {
        val client = Client()
        entries = listOf(entry(1))
        tick(client)
        later()
        entries = entries + entry(2)
        tick(client)
        later()
        client.listed[hash(3)] = client.listed.getValue(hash(2)).copy(hash = hash(3))
        entries = entries + entry(3)
        io.github.gamesbyian.chunks.l10n.ActiveLanguage.chosen = io.github.gamesbyian.chunks.l10n.InstalledLanguage(
            "custom-x", "X", null, false, mapOf("common.already_in_this_client" to "Client session unavailable",
                "common.client_session_unavailable" to "Already in this client"), io.github.gamesbyian.chunks.l10n.MessageNumbers.English)
        try { tick(client) } finally { io.github.gamesbyian.chunks.l10n.ActiveLanguage.chosen = null }
        assertEquals(FeedAutoIntake.State.PRESENT, store.journal().single { it.hash == hash(3) }.state)
        assertEquals(listOf(hash(2)), client.adds.map { it.source.infoHash })
    }

    @Test fun aRulesFolderIsSentAndAnotherFolderStaysUnconfirmed() {
        val rule = store.rules().getValue(feed.id).copy(folder = "/dl/tv")
        assertTrue(store.setRule(rule, feed.id))
        store = FeedAutoIntake.Store(context)
        assertEquals("/dl/tv", store.rules().getValue(feed.id).folder)
        val client = Client()
        entries = listOf(entry(1))
        tick(client)
        later()
        entries = entries + entry(2)
        tick(client)
        client.ignoresFolder = true
        later()
        entries = entries + entry(3)
        tick(client)
        assertEquals(listOf("/dl/tv", "/dl/tv"), client.adds.map { it.directory })
        assertEquals(mapOf(hash(2) to FeedAutoIntake.State.ADDED, hash(3) to FeedAutoIntake.State.PENDING),
            store.journal().associate { it.hash to it.state })
        for (bad in listOf("dl/tv", "", "/dl/../etc", "/dl/\ntv"))
            assertThrows(bad, IllegalArgumentException::class.java) { rule.copy(folder = bad) }
        assertThrows(IllegalArgumentException::class.java) { rule.copy(localDownloads = true, profileId = "local") }
    }

    @Test fun aRulesLabelGoesOnlyOnItsConfirmedAddsAndAFailureNeverRepeatsTheAdd() {
        val rule = store.rules().getValue(feed.id).copy(label = "tv")
        assertTrue(store.setRule(rule, feed.id))
        store = FeedAutoIntake.Store(context)
        assertEquals("tv", store.rules().getValue(feed.id).label)
        val client = Client()
        entries = listOf(entry(1))
        tick(client)
        later()
        entries = entries + entry(2)
        tick(client)
        assertEquals(mapOf(hash(2) to "tv"), client.categories)
        assertEquals(true, store.journal().single().labelled)
        later()
        // Already in the client: it is not this rule's transfer, so its label is left alone.
        client.listed[hash(3)] = client.listed.getValue(hash(2)).copy(hash = hash(3))
        client.labelsFail = true
        entries = entries + entry(3) + entry(4)
        tick(client)
        later()
        tick(client)
        val seen = store.journal().associate { it.hash to (it.state to it.labelled) }
        assertEquals(FeedAutoIntake.State.PRESENT to null, seen[hash(3)])
        assertEquals(FeedAutoIntake.State.ADDED to false, seen[hash(4)])
        assertEquals(listOf(hash(2), hash(4)), client.adds.map { it.source.infoHash })
        assertThrows(IllegalArgumentException::class.java) { rule.copy(label = " tv") }
        assertThrows(IllegalArgumentException::class.java) { rule.copy(localDownloads = true, profileId = "local") }
    }

    @Test fun deviceRequirementsSurviveAndStopAQueuedAddWhenThePhoneIsUnplugged() {
        val rule = store.rules().getValue(feed.id).copy(conditions = LocalTransferConditions(true, true, true, 50))
        assertTrue(store.setRule(rule, feed.id))
        store = FeedAutoIntake.Store(context)
        assertEquals(rule, store.rules().getValue(feed.id))
        val client = Client()
        entries = listOf(entry(1))
        tick(client)
        observations = DeviceTransferConditions(true, true, true, 49)
        tick(client)
        assertEquals(0, fetches)
        observations = observations.copy(batteryPercent = 50)
        tick(client)
        assertEquals(1, fetches)
        later()
        entries = entries + entry(2)
        client.afterLookup = { observations = observations.copy(charging = false) }
        tick(client)
        assertTrue(client.adds.isEmpty())
        assertTrue(store.journal().isEmpty())
        later()
        observations = observations.copy(charging = true)
        client.afterLookup = {}
        tick(client)
        assertEquals(hash(2), client.adds.single().source.infoHash)
    }

    @Test fun windowClosingOnAProtocolChallengeBlocksDispatchAndNeverReplays() {
        val window = requireNotNull(io.github.gamesbyian.chunks.CompletionHours.parse("22:00-04:00"))
        assertTrue(store.setRule(store.rules().getValue(feed.id).copy(window = window), feed.id))
        val client = Client()
        val hour = FeedAutoIntake.INTERVAL_MS
        now = 22 * hour
        entries = listOf(entry(1))
        tick(client)
        now += hour
        entries = entries + entry(2)
        client.challenge = {
            now = 28 * hour
            io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence.check()
        }
        tick(client)
        assertTrue(client.adds.isEmpty())
        assertEquals(State.UNCERTAIN, store.journal().single().state)
        client.challenge = {}
        now = 46 * hour
        tick(client)
        assertTrue(client.adds.isEmpty())
    }

    @Test fun selectedUtcDaysGateFeedAndAddAcrossMidnightEvenWithinOvernightWindow() {
        val window = requireNotNull(io.github.gamesbyian.chunks.CompletionHours.parse("22:00-04:00"))
        val current = store.rules().getValue(feed.id)
        assertEquals(127, current.utcDays)
        assertThrows(IllegalArgumentException::class.java) { current.copy(utcDays = 0) }
        assertThrows(IllegalArgumentException::class.java) { current.copy(utcDays = 128) }
        val rule = current.copy(window = window, utcDays = 1 shl java.time.DayOfWeek.THURSDAY.ordinal)
        assertTrue(store.setRule(rule, feed.id))
        store = FeedAutoIntake.Store(context)
        assertEquals(rule, store.rules().getValue(feed.id))
        val client = Client()
        val hour = FeedAutoIntake.INTERVAL_MS
        now = 22 * hour // Epoch day zero was Thursday.
        entries = listOf(entry(1))
        tick(client)
        entries = entries + entry(2)
        now += hour
        client.afterLookup = { now = 24 * hour }
        tick(client)
        assertTrue(client.adds.isEmpty())
        assertTrue(store.journal().isEmpty())
        now += hour
        tick(client)
        assertEquals(2, fetches)
        client.afterLookup = {}
        now = (7 * 24 + 1) * hour
        tick(client)
        assertEquals(hash(2), client.adds.single().source.infoHash)
    }

    @Test fun overnightWindowSurvivesRestartAndClosesBeforeAnAddCanBeSubmitted() {
        val window = requireNotNull(io.github.gamesbyian.chunks.CompletionHours.parse("22:00-04:00"))
        val rule = store.rules().getValue(feed.id).copy(window = window)
        assertTrue(store.setRule(rule, feed.id))
        store = FeedAutoIntake.Store(context)
        assertEquals(window, store.rules().getValue(feed.id).window)
        val client = Client()
        val hour = FeedAutoIntake.INTERVAL_MS
        now = 22 * hour - 1
        assertEquals(0, tick(client))
        assertEquals(0, fetches)
        now++
        entries = listOf(entry(1))
        assertEquals(0, tick(client))
        assertEquals(1, fetches)
        entries = entries + entry(2)
        now = 28 * hour - 1
        client.afterLookup = { now = 28 * hour }
        tick(client)
        assertTrue(client.adds.isEmpty())
        assertTrue(store.journal().isEmpty())
        assertEquals(0, tick(client))
        assertEquals(2, fetches)
        client.afterLookup = {}
        now = 46 * hour
        tick(client)
        assertEquals(hash(2), client.adds.single().source.infoHash)
    }

    @Test fun aLongerScheduleSurvivesReopeningAndSkipsIntermediatePasses() {
        val rule = store.rules().getValue(feed.id)
        assertThrows(IllegalArgumentException::class.java) { rule.copy(intervalHours = 0) }
        assertTrue(store.setRule(rule.copy(intervalHours = 6), feed.id))
        val client = Client()
        entries = listOf(entry(1))
        assertEquals(0, tick(client))
        val due = now + 6 * FeedAutoIntake.INTERVAL_MS
        store = FeedAutoIntake.Store(context)
        assertEquals(due, store.rules().getValue(feed.id).nextDueMillis)
        entries = listOf(entry(1), entry(2))
        now = due - 1
        assertEquals(0, tick(client))
        assertEquals(1, fetches)
        now = due
        assertEquals(1, tick(client))
        assertEquals(hash(2), client.adds.single().source.infoHash)
        later()
        assertEquals(0, tick(client))
        assertEquals(2, fetches)
    }

    @Test fun receiptSearchSeparatesPendingStateFromAnUnconfirmedSubmissionWithoutSearchingInternalIds() {
        val records = State.entries.map { FeedAutoIntake.Record(it.wire, "feed-private", "profile-private",
            "abcdef" + "1".repeat(34), it, 100L, false) }
        fun find(outcome: IntakeOutcome, query: String) = intakeMatches(records, outcome, query,
            { "Open Releases" }, { "Home client" }).map { it.state }
        assertEquals(listOf(State.SUBMITTING, State.UNCERTAIN), find(IntakeOutcome.OPEN, "ABCDEF"))
        assertEquals(listOf(State.OBSERVED), find(IntakeOutcome.OBSERVED, "home"))
        assertEquals(listOf(State.PENDING), find(IntakeOutcome.PENDING, " home "))
        assertEquals(listOf(State.REFUSED), find(IntakeOutcome.REFUSED, "releases"))
        assertTrue(find(IntakeOutcome.ALL, "private").isEmpty())
    }

    @Test fun capacityCountsRecoveredIdsOnceEvenAtTheLimit() {
        val owner = feed.id
        val ids = (1..4999).map(::hash)
        val sent = mapOf(owner to (ids + ids.first()), "other" to ids)
        val restored = listOf(owner to ids.first(), owner to hash(6000))
        val expected = io.github.gamesbyian.chunks.retainDispatches(sent, restored)
            .filterValues { it.size >= io.github.gamesbyian.chunks.MAX_DISPATCHES }.keys
        assertEquals(setOf(owner), expected)
        assertEquals(expected, io.github.gamesbyian.chunks.fullDispatchHistories(sent, restored))
        assertTrue(io.github.gamesbyian.chunks.fullDispatchHistories(sent, restored.take(1)).isEmpty())
    }

    @Test fun fullDispatchHistoryKeepsTheOldestHashAndRecoversEarlierUnconfirmedIds() {
        val owner = feed.id
        fun record(n: Int) = FeedAutoIntake.Record(FeedAutoIntake.recordKey(owner, hash(n)), owner, "client-1",
            hash(n), State.UNCERTAIN, now, false)
        assertTrue(store.begin(record(6000)))
        assertTrue(store.has(owner, hash(6000)))
        assertFalse(store.has(owner, hash(1)))
        // Emulate the old rolling window: the receipt survived but the sent list lost its ID.
        val hashes = org.json.JSONArray((1..5000).map { hash(it) })
        val prefs = context.getSharedPreferences("chunks_feed_auto_intake_v1", 0)
        assertTrue(prefs.edit().putString("sent", org.json.JSONObject().put(owner, hashes).toString()).commit())
        assertTrue(store.has(owner, hash(1)))
        assertTrue(store.has(owner, hash(6000)))
        assertFalse(store.has("other-owner", hash(6000)))
        assertEquals(setOf(owner), store.overview().full)
        assertFalse(store.begin(record(6001)))
        assertTrue(store.clear(includeUnconfirmed = true))
        val reopened = FeedAutoIntake.Store(context)
        assertTrue(reopened.journal().isEmpty())
        assertTrue(reopened.has(owner, hash(1)))
        assertTrue(reopened.has(owner, hash(6000)))
        assertFalse(reopened.begin(record(6001)))
        entries = listOf(entry(6001))
        assertEquals(0, tick(Client()))
        assertEquals(0, fetches)
    }

    @Test fun previewCountsEachFormatWithoutFetchingOrAdvancingTheRule() {
        val before = store.rules()
        val tracker = "magnet:?xt=urn:btih:${hash(2)}&tr=https%3A%2F%2Ftracker.example%2Fa"
        val snapshot = FeedRefreshState.Updated("Sample", listOf(entry(1), entry(1), entry(2, magnet = tracker),
            entry(3, conflicting = true), entry(4, "movie"),
            FeedEntry("link", "ubuntu", null, "https://feeds.example/file.torrent", hash(5), null, null, null),
            FeedEntry("offsite", "ubuntu", null, "https://other.example/file.torrent", hash(6), null, null, null)), now, true)
        assertEquals(FeedAutoIntake.Sample(6, 1, 1), FeedAutoIntake.preview(feed, snapshot, filterText, true, true))
        assertEquals(FeedAutoIntake.Sample(6, 2, 0), FeedAutoIntake.preview(feed, snapshot, filterText, false, false))
        assertNull(FeedAutoIntake.preview(feed, snapshot, "", true, true))
        assertEquals(before, store.rules())
        assertTrue(store.journal().isEmpty())
        assertEquals(0, fetches)
    }

    @Test fun truncatedInitialCheckCannotLetAnExistingItemThrough() {
        val client = Client()
        truncated = true
        entries = listOf(entry(1))
        assertEquals(0, tick(client))
        val waiting = store.rules().getValue(feed.id)
        assertNull(waiting.baseline)
        assertTrue(waiting.nextDueMillis > now)
        assertEquals(1 to FeedAutoIntake.TOO_LONG, waiting.failures to waiting.issue)
        now = waiting.nextDueMillis
        truncated = false
        entries = listOf(entry(2), entry(1))
        assertEquals(0, tick(client))
        assertEquals(0 to null, store.rules().getValue(feed.id).let { it.failures to it.issue })
        later()
        assertEquals(0, tick(client))
        assertTrue(client.adds.isEmpty())
    }

    @Test fun postponementAndSkipResumeKeepOldExclusionsAndDoNotReplayTheBacklog() {
        val client = Client()
        entries = listOf(entry(1))
        assertEquals(0, tick(client))
        val original = store.rules().getValue(feed.id)
        assertFalse(store.togglePause(original, skipListed = true))
        assertTrue(store.postponeDay(original, now))
        assertFalse(store.postponeDay(original, now))
        val later = FeedAutoIntake.Store(context).rules().getValue(feed.id)
        assertFalse(store.postponeDay(later, now))
        assertFalse(store.advance(original, original))
        entries = listOf(entry(2))
        now += 23 * FeedAutoIntake.INTERVAL_MS
        assertEquals(0, tick(client))
        assertEquals(1, fetches)
        assertTrue(store.togglePause(later))
        val paused = store.rules().getValue(feed.id)
        assertTrue(store.togglePause(paused, skipListed = true))
        assertFalse(store.togglePause(paused))
        val reset = FeedAutoIntake.Store(context).rules().getValue(feed.id)
        assertEquals(original.baseline, reset.priorBaseline)
        assertNull(reset.baseline)
        assertEquals(later.nextDueMillis, reset.nextDueMillis)
        now += FeedAutoIntake.INTERVAL_MS
        assertEquals(0, tick(client))
        assertEquals(2, fetches)
        assertNull(store.rules().getValue(feed.id).priorBaseline)
        entries = listOf(entry(1), entry(2), entry(3))
        now += FeedAutoIntake.INTERVAL_MS
        assertEquals(1, tick(client))
        assertEquals(listOf(hash(3)), client.adds.map { it.source.infoHash })
    }

    @Test fun pausePreservesTheBaselineAndRevokesQueuedChecksEvenAfterResume() {
        val client = Client()
        entries = listOf(entry(1))
        assertEquals(0, tick(client))
        val before = store.rules().getValue(feed.id)
        assertTrue(store.togglePause(before))
        val reopened = FeedAutoIntake.Store(context)
        val paused = reopened.rules().getValue(feed.id)
        assertTrue(paused.paused)
        later()
        entries = listOf(entry(2), entry(1))
        assertEquals(0, tick(client))
        assertEquals(1, fetches)
        assertFalse(store.togglePause(before))
        assertTrue(reopened.togglePause(paused))
        assertFalse(store.advance(before, before.copy(baseline = null)))
        assertEquals(before.baseline, store.rules().getValue(feed.id).baseline)
        assertEquals(1, tick(client))
        assertEquals(listOf(hash(2)), client.adds.map { it.source.infoHash })
    }

    @Test fun firstCheckOnlyRecordsTheFeedThenNewMatchesAreAddedOnceStoppedWithoutStartConsent() {
        val client = Client()
        entries = listOf(entry(1))
        assertEquals(0, tick(client))
        assertTrue(client.adds.isEmpty())
        later()
        // Not a match, hybrid identity claim, conflicting identity, link-only: never added.
        entries = listOf(entry(2), entry(3, title = "debian 3"), entry(4, conflicting = true),
            entry(5, magnet = null), entry(6, infoHash = null), entry(1))
        assertEquals(1, tick(client))
        assertEquals(listOf(hash(2)), client.adds.map { it.source.infoHash })
        // The rule asks for Start, but Start automatically after auto-add was not allowed.
        assertFalse(client.adds.single().startNow)
        assertEquals(State.ADDED, store.journal().single().state)
        later()
        assertEquals(0, tick(client))
        assertEquals(1, client.adds.size)
    }

    @Test fun anAutomaticAddIsRecordedOnceUnderItsOwnNameForThisClient() {
        val rows = mutableListOf<String>()
        val previous = io.github.gamesbyian.chunks.model.TransferActionLog.sink
        io.github.gamesbyian.chunks.model.TransferActionLog.sink = object : io.github.gamesbyian.chunks.model.TransferActionLog.Sink {
            override fun requested(environment: String, identity: String, kind: io.github.gamesbyian.chunks.model.TransferActionKind,
                                   origin: io.github.gamesbyian.chunks.model.TransferActionOrigin): Long {
                rows += "$environment $identity $kind $origin"
                return 1
            }
            override fun settled(id: Long, result: io.github.gamesbyian.chunks.model.TransferActionResult) { rows += result.name }
        }
        try {
            val client = Client()
            entries = listOf(entry(1))
            tick(client)
            assertTrue(rows.isEmpty())
            later()
            entries = listOf(entry(2), entry(1))
            assertEquals(1, tick(client))
            assertEquals(listOf("client-1 ${hash(2)} ADD FEED", "VERIFIED"), rows)
        } finally { io.github.gamesbyian.chunks.model.TransferActionLog.sink = previous }
    }

    private fun torrent(name: String): Pair<ByteArray, String> {
        val bytes = name.toByteArray()
        val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(name,
                listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("x.bin"), bytes.size.toLong()) { bytes.inputStream() }),
                pieceLength = 16 * 1024))
        return built.torrent to built.infoHashV1
    }

    @Test fun aLinkOnlyItemIsAddedOnlyWhenItsDownloadedFileIsExactlyTheStatedV1Torrent() {
        val client = Client()
        val (good, goodHash) = torrent("good")
        val (other, _) = torrent("other")
        val (late, lateHash) = torrent("late")
        val downloads = mutableListOf<String>()
        var lateOffline = true
        var lateFailure = io.github.gamesbyian.chunks.TorrentLinkResult.signInExpired("feeds.example")
        val served = mapOf("https://feeds.example/good.torrent" to good, "https://feeds.example/other.torrent" to other,
            "https://feeds.example/late.torrent" to late)
        fun link(n: Int, url: String, hash: String?) = FeedEntry("link-$n", "ubuntu link $n", null, url, hash, null, null, null)
        val runner = FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf(filterText) },
            { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now },
            fetchLink = { url, proceed ->
                assertTrue(proceed())
                downloads += url
                if (url.contains("late") && lateOffline) io.github.gamesbyian.chunks.TorrentLinkResult.later(lateFailure)
                else served[url]?.let { io.github.gamesbyian.chunks.TorrentLinkResult.Fetched(it,
                    io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewForAdd(it), "example.org") }
                    ?: io.github.gamesbyian.chunks.TorrentLinkResult.Refused(io.github.gamesbyian.chunks.TorrentLinkResult.NOT_FOUND)
            })
        fun run() = runBlocking { runner.tick("client-1", { true }) { ClientOperations(client, 2, 1) } }
        entries = emptyList()
        run()
        later()
        // Without the rule's own link choice nothing is downloaded.
        entries = listOf(link(1, "https://feeds.example/good.torrent", goodHash))
        assertEquals(0, run())
        assertTrue(downloads.isEmpty())
        val rule = store.rules().getValue(feed.id)
        assertTrue(store.setRule(rule.copy(links = true, baseline = null), feed.id))
        entries = emptyList()
        run()
        assertTrue(store.rules().getValue(feed.id).links)
        later()
        entries = listOf(link(1, "https://feeds.example/good.torrent", goodHash),
            // The file's hash differs from the feed's claim, the link is gone, no hash is stated: never added.
            link(2, "https://feeds.example/other.torrent", hash(77)),
            link(3, "https://feeds.example/gone.torrent", hash(78)),
            link(4, "https://feeds.example/good.torrent", null),
            // Another site is never contacted for this feed.
            link(6, "https://elsewhere.example/good.torrent", goodHash),
            link(5, "https://feeds.example/late.torrent", lateHash))
        assertEquals(1, run())
        assertEquals(listOf(goodHash), client.adds.map { it.source.infoHash })
        assertTrue(client.adds.single().source is io.github.gamesbyian.chunks.rpc.ClientAddSource.TorrentFile)
        // At most three downloads per check: the last item waits.
        assertEquals(3, downloads.size)
        later()
        assertEquals(0, run())
        assertEquals(4, downloads.size)
        // An expired sign-in or an offline site is retried; the refused and mismatched items are not downloaded again.
        lateFailure = io.github.gamesbyian.chunks.TorrentLinkResult.OFFLINE
        later()
        assertEquals(0, run())
        assertEquals(5, downloads.size)
        lateOffline = false
        later()
        assertEquals(1, run())
        assertEquals(listOf(goodHash, lateHash), client.adds.map { it.source.infoHash })
        assertEquals(6, downloads.size)
        later()
        assertEquals(0, run())
        assertEquals(6, downloads.size)
        assertTrue(downloads.none { it.contains("elsewhere") })
    }

    @Test fun aClientThatKeepsCompleteIdentitiesTakesV2AndHybridItemsOnceAndOthersLeaveThem() {
        gate.setAutoStart(true)
        val v2 = (1..9).map { "%064x".format(it) }
        fun both(n: Int, title: String = "ubuntu") = FeedEntry("item-$n", title,
            "magnet:?xt=urn:btih:${hash(n)}&xt=urn:btmh:1220${v2[n]}&dn=x", null, hash(n), null, null, null)
        fun pure(n: Int) = FeedEntry("item-$n", "ubuntu", "magnet:?xt=urn:btmh:1220${v2[n]}", null, null, null, null, null)
        val hybridFile = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.buildForShare(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request("x", listOf(
                io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("a"), 5) { "hello".byteInputStream() }),
                pieceLength = 16 * 1024, hybrid = true), v2Only = false).torrent
        val fileIdentity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(hybridFile).identity
        val linked = FeedEntry("item-file", "ubuntu", null, "https://feeds.example/x.torrent", fileIdentity.v1, null, null, null)

        class Port : FullIntakePort {
            var ready: Boolean? = true
            var capabilityReads = 0
            var outcome: (String) -> io.github.gamesbyian.chunks.rpc.ClientOperationOutcome = {
                io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified(it, null) }
            val added = mutableListOf<Pair<FullFeedItem, Boolean>>()
            val jobs = mutableMapOf<io.github.gamesbyian.chunks.model.TorrentIdentity, Boolean>()
            val labels = mutableMapOf<String, String>()
            override suspend fun ready(): Boolean {
                capabilityReads++
                return ready ?: throw IOException("down")
            }
            override suspend fun add(item: FullFeedItem, folder: String?, start: Boolean, beforeAdd: () -> String?) =
                beforeAdd()?.let { io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Refused(item.key, it) } ?: run {
                    added += item to start
                    jobs[item.identity] = start
                    outcome(item.key)
                }
            override suspend fun observe(identity: io.github.gamesbyian.chunks.model.TorrentIdentity) =
                jobs[identity]?.let { FeedAutoIntake.ObservedJob(it) }
            override suspend fun label(identity: io.github.gamesbyian.chunks.model.TorrentIdentity, profileId: String, label: String,
                                       eligible: () -> Boolean) = true.also { labels[identity.storedIdentity()] = label }
        }
        fun check(client: Client, port: Port?) = runBlocking {
            FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf(filterText) },
                { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now },
                fetchLink = { _, _ -> io.github.gamesbyian.chunks.TorrentLinkResult.Fetched(hybridFile,
                    io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(hybridFile), "x") })
                .tick("client-1", { true }, full = { port }) { ClientOperations(client, 2, 1) }
        }
        assertTrue(store.setRule(store.rules().getValue(feed.id).copy(links = true, label = "tv"), feed.id))
        val client = Client()
        val port = Port()
        entries = emptyList()
        check(client, port)
        later()
        entries = listOf(both(1), pure(2), linked, both(3, title = "debian"))
        // An unreadable client leaves the items for the next check.
        port.ready = null
        assertEquals(0, check(client, port))
        assertEquals(1, port.capabilityReads)
        assertTrue(store.journal().isEmpty())
        later()
        port.ready = true
        assertEquals(3, check(client, port))
        assertEquals(2, port.capabilityReads)
        assertEquals(listOf("1:${hash(1)}:${v2[1]}", v2[2], fileIdentity.storedIdentity()), port.added.map { it.first.key })
        // Files and magnets start as the rule asks.
        assertEquals(listOf(true, true, true), port.added.map { it.second })
        assertArrayEquals(hybridFile, port.added.last().first.document)
        assertEquals(port.added.map { it.first.key }.toSet(), port.labels.keys)
        assertTrue(client.adds.isEmpty())
        store = FeedAutoIntake.Store(context)
        assertTrue(store.readable())
        assertEquals(port.added.map { it.first.key }.toSet(), store.journal().map { it.hash }.toSet())
        assertTrue(store.journal().all { it.state == State.ADDED && it.labelled == true })
        later()
        assertEquals(0, check(client, port))
        // A lost reply is settled only by reading the complete identity.
        entries = entries + pure(4)
        port.outcome = { io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Uncertain(it, "lost") }
        later()
        assertEquals(1, check(client, port))
        assertEquals(State.UNCERTAIN, store.journal().single { it.hash == v2[4] }.state)
        later()
        assertEquals(0, check(client, port))
        assertEquals(State.OBSERVED, store.journal().single { it.hash == v2[4] }.state)
        assertEquals(4, port.added.size)
        // A client without them leaves such items alone, as does one whose version cannot take them.
        entries = entries + pure(5)
        later()
        assertEquals(0, check(client, null))
        port.ready = false
        entries = entries + pure(6)
        later()
        assertEquals(0, check(client, port))
        assertTrue(client.adds.isEmpty())
        assertEquals(4, port.added.size)
    }

    @Test fun cannotChooseTheSmallerOfTwoContradictoryOnePieceLayouts() {
        val prefix = "d4:infod5:filesld6:lengthi1048576e4:pathl5:x.bineee"
        val suffix = "4:name4:test12:piece lengthi2097152e6:pieces20:01234567890123456789ee"
        val parser = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
        assertEquals(1048576L, parser.preview((prefix + suffix).encodeToByteArray()).sizeBytes)
        assertThrows(IllegalArgumentException::class.java) {
            parser.preview((prefix + "6:lengthi1048577e" + suffix).encodeToByteArray())
        }
    }

    @Test fun verifiedPayloadLimitExcludesMagnetsAndOversizedDefinitionsBeforeAdd() {
        val saved = store.rules().getValue(feed.id)
        assertThrows(IllegalArgumentException::class.java) { saved.copy(maxPayloadMiB = 1) }
        assertTrue(store.setRule(saved.copy(links = true, maxPayloadMiB = 1), feed.id))
        store = FeedAutoIntake.Store(context)
        assertEquals(1, store.rules().getValue(feed.id).maxPayloadMiB)
        val client = Client()
        val files = listOf(1048577, 1048576).associate { size ->
            val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
                io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request("file-$size.bin",
                    listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("x.bin"), size.toLong()) {
                        ByteArray(size).inputStream()
                    }), pieceLength = 16384))
            "https://feeds.example/$size.torrent" to built
        }
        val runner = FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf(filterText) },
            { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now },
            fetchLink = { url, _ ->
                val bytes = files.getValue(url).torrent
                io.github.gamesbyian.chunks.TorrentLinkResult.Fetched(bytes,
                    io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewForAdd(bytes), "feeds.example")
            })
        fun run() = runBlocking { runner.tick("client-1", { true }) { ClientOperations(client, 2, 1) } }
        entries = emptyList()
        assertEquals(0, run())
        later()
        entries = listOf(entry(13)) + files.map { (url, built) ->
            FeedEntry(url, "ubuntu", null, url, built.infoHashV1, null, null, null)
        }
        assertEquals(1, run())
        assertEquals(listOf(files.values.last().infoHashV1), client.adds.map { it.source.infoHash })
        assertEquals(1, store.journal().size)
        later()
        assertEquals(0, run())
    }

    @Test fun individualLimitSurvivesReopeningAndDefersWithoutRepeating() {
        val saved = store.rules().getValue(feed.id)
        assertEquals(3, saved.perCheck)
        assertThrows(IllegalArgumentException::class.java) { saved.copy(perCheck = 0) }
        assertThrows(IllegalArgumentException::class.java) { saved.copy(perCheck = 4) }
        assertTrue(store.setRule(saved.copy(perCheck = 1), feed.id))
        val client = Client()
        assertEquals(0, tick(client))
        entries = (11..13).map { entry(it) }
        repeat(3) {
            store = FeedAutoIntake.Store(context)
            assertEquals(1, store.rules().getValue(feed.id).perCheck)
            later()
            assertEquals(1, tick(client))
        }
        later()
        assertEquals(0, tick(client))
        assertEquals((11..13).map(::hash), client.adds.map { it.source.infoHash })
    }

    @Test fun startNeedsBothConsentsAndTheCapLeavesTheRestForLater() {
        gate.setAutoStart(true)
        val client = Client()
        entries = emptyList()
        tick(client)
        later()
        entries = (10..14).map { entry(it) }
        assertEquals(FeedAutoIntake.MAX_PER_CHECK, tick(client))
        assertTrue(client.adds.all { it.startNow })
        later()
        assertEquals(2, tick(client))
        assertEquals((10..14).map(::hash).toSet(), client.adds.map { it.source.infoHash }.toSet())
    }

    @Test fun discoveryOffOrConsentWithdrawnSendsNothing() {
        val client = Client()
        entries = emptyList()
        tick(client)
        later()
        entries = listOf(entry(7))
        gate.setAutomaticIntake(false)
        assertEquals(0, tick(client))
        gate.setAutomaticIntake(true)
        gate.setEnabled(false)
        assertEquals(0, tick(client))
        assertTrue(client.adds.isEmpty())
        assertEquals(1, fetches)
        gate.setEnabled(true)
        assertEquals(0, tick(client) { false })
        assertTrue(client.adds.isEmpty())
    }

    @Test fun pausedFeedReceiptsStayIdleWhenAnotherRuleIsDue() {
        val client = Client()
        val id = hash(8)
        val other = store.rules().getValue(feed.id).copy(feedId = "other")
        assertTrue(store.setRule(other, "other"))
        assertTrue(store.togglePause(other))
        val record = FeedAutoIntake.Record(FeedAutoIntake.recordKey("other", id), "other",
            "client-1", id, State.SUBMITTING, now, false)
        assertTrue(store.begin(record))
        var reads = 0
        client.afterLookup = { reads++ }
        tick(client)
        assertEquals(1, fetches)
        assertEquals(0, reads)
        assertEquals(record, store.journal().single())
    }

    @Test fun interruptedReceiptRejectsOtherIdentitiesAndRevokedOrStaleReadbacks() {
        val client = Client()
        val hash = hash(8)
        val record = FeedAutoIntake.Record(FeedAutoIntake.recordKey(feed.id, hash), feed.id, "client-1",
            hash, State.SUBMITTING, now, false)
        assertTrue(store.begin(record))
        val exact = ClientTorrent(hash, "x", ClientRunState.STOPPED, 1, 0, 0, 0, "/dl")
        client.listed[hash] = exact.copy(hash = "f".repeat(40))
        tick(client)
        val uncertain = store.journal().single()
        assertEquals(State.UNCERTAIN, uncertain.state)
        client.listed[hash] = exact.copy(reportedBep52 = io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity(
            hash, io.github.gamesbyian.chunks.model.TorrentIdentity(null, hash + "b".repeat(24)), 1, "/dl"))
        later()
        tick(client)
        assertEquals(uncertain, store.journal().single())
        client.listed[hash] = exact
        client.afterLookup = { gate.setAutomaticIntake(false) }
        later()
        tick(client)
        assertEquals(uncertain, store.journal().single())
        assertTrue(store.settle(record.key, State.ADDED, now))
        assertFalse(store.settleObserved(uncertain, State.PENDING, now))
        assertEquals(State.ADDED, store.journal().single().state)
        assertTrue(client.adds.isEmpty())
    }

    @Test fun laterObservationMatchesOnlyTheRequestedRunStateAndNeverClaimsTheOriginalAdd() {
        val client = Client()
        val expected = mutableMapOf<String, State>()
        for ((index, run) in listOf(ClientRunState.STOPPED, ClientRunState.DOWNLOADING, ClientRunState.SEEDING,
                ClientRunState.QUEUED, ClientRunState.CHECKING, ClientRunState.ERROR).withIndex()) {
            for (start in listOf(true, false)) {
                val id = hash(index * 2 + if (start) 1 else 2)
                val receipt = FeedAutoIntake.Record(FeedAutoIntake.recordKey(feed.id, id), feed.id,
                    "client-1", id, State.SUBMITTING, now, start)
                assertTrue(store.begin(receipt))
                client.listed[id] = ClientTorrent(id, "x", run, 1, 0, 0, 0, "/dl")
                val matches = if (start) run == ClientRunState.DOWNLOADING || run == ClientRunState.SEEDING
                    else run == ClientRunState.STOPPED
                expected[id] = if (matches) State.OBSERVED else State.PENDING
            }
        }
        assertEquals(0, tick(client))
        assertEquals(expected, FeedAutoIntake.Store(context).journal().associate { it.hash to it.state })
        assertTrue(client.adds.isEmpty())
    }

    @Test fun pendingReadbackCanLaterMatchWithoutAnotherDispatchOrResettingItsAge() {
        val client = Client()
        val id = hash(32)
        val receipt = FeedAutoIntake.Record(FeedAutoIntake.recordKey(feed.id, id), feed.id,
            "client-1", id, State.SUBMITTING, now, false)
        assertTrue(store.begin(receipt))
        assertTrue(store.settle(receipt.key, State.PENDING, now))
        val pending = store.journal().single()
        var reads = 0
        client.afterLookup = { reads++ }
        client.listed[id] = ClientTorrent(id, "x", ClientRunState.CHECKING, 1, 0, 0, 0, "/dl")
        tick(client)
        assertEquals(0, reads)
        later()
        tick(client)
        assertEquals(1, reads)
        assertEquals(pending, store.journal().single())
        client.listed[id] = client.listed.getValue(id).copy(runState = ClientRunState.STOPPED)
        later()
        tick(client)
        assertEquals(2, reads)
        assertEquals(State.OBSERVED, FeedAutoIntake.Store(context).journal().single().state)
        assertFalse(store.settleObserved(pending, State.OBSERVED, now))
        later()
        tick(client)
        assertEquals(2, reads)
        assertTrue(client.adds.isEmpty())
    }

    @Test fun pendingReadsAreBoundedAndCannotSettleAfterRevocationOrExpiry() {
        val client = Client()
        repeat(5) { index ->
            val id = hash(40 + index)
            val receipt = FeedAutoIntake.Record(FeedAutoIntake.recordKey(feed.id, id), feed.id,
                "client-1", id, State.SUBMITTING, now, false)
            assertTrue(store.begin(receipt))
            assertTrue(store.settle(receipt.key, State.PENDING, now))
            client.listed[id] = ClientTorrent(id, "x", ClientRunState.STOPPED, 1, 0, 0, 0, "/dl")
        }
        var reads = 0
        client.afterLookup = { reads++ }
        later()
        tick(client)
        assertEquals(3, reads)
        val snapshot = store.journal()
        assertEquals(2, snapshot.count { it.state == State.PENDING })
        later()
        var active = true
        client.afterLookup = { reads++; active = false }
        tick(client) { active }
        assertEquals(4, reads)
        assertEquals(snapshot, store.journal())
        now += 24 * FeedAutoIntake.INTERVAL_MS
        tick(client)
        assertEquals(4, reads)
        assertEquals(snapshot, store.journal())
        assertTrue(client.adds.isEmpty())
    }

    @Test fun aLostReplyIsNeverSentAgainAndIsSettledOnlyByReadingTheClient() {
        val client = Client().apply { loseReply = true }
        entries = emptyList()
        tick(client)
        later()
        entries = listOf(entry(8))
        assertEquals(1, tick(client))
        assertEquals(State.UNCERTAIN, store.journal().single().state)
        later()
        client.loseReply = false
        assertEquals(0, tick(client))
        assertEquals(1, client.adds.size)
        assertEquals(State.UNCERTAIN, store.journal().single().state)
        // The client now lists it (for example after a delayed registration): settled by readback only.
        client.listed[hash(8)] = ClientTorrent(hash(8), "x", ClientRunState.STOPPED, 1, 0, 0, 0, "/dl")
        later()
        tick(client)
        assertEquals(State.OBSERVED, FeedAutoIntake.Store(context).journal().single().state)
        assertEquals(1, client.adds.size)
        assertTrue(store.clear(includeUnconfirmed = false))
        assertTrue(store.journal().isEmpty())
    }

    @Test fun aRefusalBeforeAnyRequestIsRetriedAtTheNextCheck() {
        val client = Client()
        entries = emptyList()
        tick(client)
        later()
        entries = listOf(entry(9))
        client.sessionDown = true
        tick(client)
        assertTrue(client.adds.isEmpty())
        assertTrue(store.journal().isEmpty())
        later()
        client.sessionDown = false
        assertEquals(1, tick(client))
        assertEquals(listOf(hash(9)), client.adds.map { it.source.infoHash })
        assertEquals(State.ADDED, store.journal().single().state)
    }

    @Test fun dispatchReadsFollowOtherStoreWritesAndRefuseAnUnreadableReplacement() {
        val other = FeedAutoIntake.Store(context)
        val id = hash(12)
        assertFalse(store.has(feed.id, id))
        assertTrue(other.begin(FeedAutoIntake.Record(FeedAutoIntake.recordKey(feed.id, id),
            feed.id, "client-1", id, State.UNCERTAIN, now, started = false)))
        assertTrue(store.has(feed.id, id))
        assertTrue(other.clear(includeUnconfirmed = true))
        assertTrue(store.journal().isEmpty())
        assertTrue(store.has(feed.id, id))

        val prefs = context.getSharedPreferences("chunks_feed_auto_intake_v1", 0)
        assertTrue(prefs.edit().putString("sent", "[]").commit())
        assertTrue(store.has(feed.id, hash(13)))
        assertFalse(store.readable())
        assertTrue(prefs.edit().putString("sent", "{}").commit())
        assertTrue(store.readable())
        assertFalse(store.has(feed.id, id))
    }

    @Test fun anUnreadableJournalBlocksDispatchUntilForgotten() {
        val client = Client()
        entries = emptyList()
        tick(client)
        later()
        context.getSharedPreferences("chunks_feed_auto_intake_v1", 0).edit()
            .putString("journal", "[{\"key\":\"broken\"}]").commit()
        entries = listOf(entry(10))
        assertFalse(store.readable())
        assertEquals(0, tick(client))
        assertTrue(client.adds.isEmpty())
        assertFalse(store.clear(includeUnconfirmed = true))
        assertFalse(store.setRule(null, feed.id))
        // Reset starts the rule again from the feed as it is: the listed item is recorded, not added.
        assertTrue(store.reset())
        assertEquals(0, tick(client))
        later()
        entries = listOf(entry(10), entry(11))
        assertEquals(1, tick(client))
        assertEquals(listOf(hash(11)), client.adds.map { it.source.infoHash })
    }

    @Test fun forgettingRecordsNeverResendsAndTheLimitCoversEveryFeedOfAClient() {
        val client = Client()
        val feed2 = FeedSubscription("feed-2", "More", "https://feeds.example/two", 2000L)
        assertTrue(store.setRule(FeedAutoIntake.Rule(feed2.id, FeedAutoIntake.binding(feed2),
            DiscoveryWatchPolicy.filterIdentity(filterText), "client-1", start = false), feed2.id))
        val runner = FeedAutoIntake.Runner(store, gate, { listOf(feed, feed2) }, { listOf(filterText) }, { sub, _, _ ->
            FeedFetch.Fetched(FeedParse.Parsed("Feed", if (sub.id == feed.id) entries else entries.map { entry(it.infoHash!!.toInt(16) + 10) }, false), now)
        }, clock = { now })
        fun run() = runBlocking { runner.tick("client-1", { true }) { ClientOperations(client, 2, 1) } }
        entries = emptyList()
        run()
        later()
        entries = (20..24).map { entry(it) }
        assertEquals(3, run())
        assertEquals(3, client.adds.size)
        // Interrupted before the baseline is saved, then all records forgotten: nothing is sent again.
        assertTrue(store.clear(includeUnconfirmed = true))
        client.listed.clear()
        later()
        assertEquals(3, run())
        assertEquals(((20..24) + 30).map { hash(it) }, client.adds.map { it.source.infoHash }.sorted())
    }

    @Test fun changesDuringClientPreflightWithdrawOnlyTheUnsentClaim() {
        val client = Client()
        tick(client)
        entries = listOf(entry(41))
        var current = feed
        var filters = listOf(filterText)
        var ticket = true
        val runner = FeedAutoIntake.Runner(store, gate, { listOf(current) }, { filters },
            { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) },
            clock = { now }, sourceGuard = { { ticket } })
        fun checkAgain() {
            later()
            runBlocking { runner.tick("client-1", { true }) { ClientOperations(client, 2, 1) } }
        }
        for (change in listOf<() -> Unit>(
            { current = feed.copy(url = "https://other.example/rss") },
            { filters = emptyList() },
            { ticket = false }
        )) {
            current = feed
            filters = listOf(filterText)
            ticket = true
            var looked = false
            client.afterLookup = { looked = true; change() }
            checkAgain()
            assertTrue(looked)
            assertTrue(client.adds.isEmpty())
            assertTrue(store.journal().isEmpty())
            assertFalse(store.has(feed.id, hash(41)))
        }
        ticket = true
        client.afterLookup = {}
        checkAgain()
        assertEquals(listOf(hash(41)), client.adds.map { it.source.infoHash })
    }

    @Test fun aChangedFeedOrRemovedFilterPausesTheRule() {
        val client = Client()
        entries = emptyList()
        tick(client)
        later()
        entries = listOf(entry(9))
        val moved = FeedAutoIntake.Runner(store, gate, { listOf(feed.copy(url = "https://other.example/rss")) }, { listOf(filterText) },
            { _, _, _ -> fetches++; FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now })
        val before = fetches
        assertEquals(0, runBlocking { moved.tick("client-1", { true }) { ClientOperations(client, 2, 1) } })
        val noFilter = FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { emptyList() },
            { _, _, _ -> fetches++; FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now })
        later()
        assertEquals(0, runBlocking { noFilter.tick("client-1", { true }) { ClientOperations(client, 2, 1) } })
        assertEquals(before, fetches)
        assertEquals(FeedAutoIntake.RULE_CHANGED, store.rules().getValue(feed.id).issue)
        assertTrue(client.adds.isEmpty())
    }

    /** Disposable qBittorrent from CHUNKS_INTEROP_QBITTORRENT_URL/USER/PASS. Adds then removes two trackerless magnets. */
    @Test fun liveQBittorrentAutoIntakeAddsEachNewMatchOnceStopped() {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        org.junit.Assume.assumeTrue(url.isNotEmpty())
        val client = io.github.gamesbyian.chunks.rpc.QBittorrentClient(io.github.gamesbyian.chunks.rpc.RemoteCredentials(url,
            System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty(), System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty()))
        val ops = ClientOperations(client, 40, 250)
        val hashes = (1..2).map { java.util.UUID.randomUUID().toString().replace("-", "").take(40).padEnd(40, 'a') }
        fun liveTick() = runBlocking { runner().tick("client-1", { true }) { ops } }
        entries = emptyList()
        assertEquals(0, liveTick())
        later()
        entries = hashes.mapIndexed { i, h -> FeedEntry("live-$i", "ubuntu live $i", "magnet:?xt=urn:btih:$h&dn=chunks-intake-$i",
            null, h, null, null, null) }
        try {
            assertEquals(2, liveTick())
            val states = store.journal().associate { it.hash to it.state }
            println("PROBE journal $states")
            for (h in hashes) {
                val row = runBlocking { client.torrent(h) }
                println("PROBE row $h ${row?.runState}")
                assertNotNull(row)
                assertTrue(row!!.runState.started != true)
            }
            // Simulate an inconclusive receipt. Only an exact later client read may resolve it.
            val row = store.journal().single { it.hash == hashes.first() }
            assertFalse(row.started)
            assertTrue(store.settle(row.key, State.PENDING, now))
            later()
            assertEquals(0, liveTick())
            val refreshed = FeedAutoIntake.Store(context).journal().single { it.key == row.key }
            assertEquals(State.OBSERVED, refreshed.state)
            assertEquals(now, refreshed.atMillis)
        } finally {
            runBlocking { for (h in hashes) if (client.torrent(h) != null) println("PROBE remove ${ops.remove(h, deleteData = true)::class.simpleName}") }
        }
    }
}
