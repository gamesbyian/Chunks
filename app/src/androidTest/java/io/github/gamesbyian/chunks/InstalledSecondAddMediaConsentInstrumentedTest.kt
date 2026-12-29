package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Base64
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.media.ChunksMedia
import io.github.gamesbyian.chunks.media.FileMediaAutomationPreferences
import io.github.gamesbyian.chunks.media.MediaPrivacySettings
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** The receiver in the runner counts decrypted HTTP requests from the installed app. */
@RunWith(AndroidJUnit4::class)
class InstalledSecondAddMediaConsentInstrumentedTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val media get() = ChunksMedia.get(context)
    private val add get() = InstalledUniversalAddJourney(rule)
    private val state get() = context.getSharedPreferences("second-add-media-qa", 0)
    private val port = 18091

    private fun fixture(path: String): String =
        URL("http://127.0.0.1:$port/$path").openConnection(Proxy.NO_PROXY).apply {
            connectTimeout = 2_000
            readTimeout = 2_000
        }.getInputStream().bufferedReader().use { it.readText() }

    private fun count(label: String) = JSONObject(fixture("counts")).optInt(label)
    private fun hash(source: String) = fixture("hash/$source").also {
        check(it.matches(Regex("[a-f0-9]{40}")))
    }

    private fun key(hash: String) = MediaTransferKey.of(UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, hash))

    private fun withControlledHttps(block: () -> Unit) {
        assumeTrue("Disposable controlled HTTPS run only", args.getString("chunks_media_consent") == "controlled")
        val qemu = instrumentation.uiAutomation.executeShellCommand("getprop ro.kernel.qemu").let {
            ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().use { reader -> reader.readText().trim() }
        }
        assertEquals("Disposable emulator required", "1", qemu)
        // #2118: automatic background lookup deliberately waits for an unmetered network. The
        // emulator sometimes keeps its metered cellular link as the default for longer than the
        // 45 s lookup wait, so establish the precondition explicitly instead of failing later as
        // "no metadata request". The product gate itself is unchanged and still exercised.
        try {
            requireUnmeteredNetwork()
            controlledHttps(block)
        } finally {
            shell("svc data enable")
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }

    /**
     * Turns the disposable emulator's mobile data off for the whole test, so a metered cellular
     * link cannot become the default mid-run, then waits for an online, unmetered network.
     * The caller re-enables mobile data afterwards.
     */
    private fun requireUnmeteredNetwork() {
        val initial = media.currentNetworkState()
        shell("svc data disable")
        val deadline = android.os.SystemClock.elapsedRealtime() + 60_000
        var net = media.currentNetworkState()
        while (!(net.online && !net.metered) && android.os.SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(500)
            net = media.currentNetworkState()
        }
        if (!(net.online && !net.metered)) {
            throw AssertionError("Environment precondition: no unmetered network within 60 s after disabling mobile data. " +
                "CHUNKS_SAFE_DIAG media-network-precondition initialOnline=${initial.online} " +
                "initialMetered=${initial.metered} online=${net.online} metered=${net.metered}")
        }
        println("CHUNKS_SAFE_DIAG media-network-precondition unmetered initialMetered=${initial.metered}")
    }

    private fun controlledHttps(block: () -> Unit) {
        val originalSelector = ProxySelector.getDefault()
        val originalFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
        val originalSourceFixture = DebugTorrentLinkTransportOverride.fixture
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(
            Base64.decode(requireNotNull(args.getString("chunks_media_cert")), Base64.DEFAULT).inputStream())
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("disposable-https-fixture", cert)
        }
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        // Only this disposable process trusts the ephemeral certificate. Every HTTPS
        // connection is routed to a fixture which cannot forward to any public host.
        val selector = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> =
                listOf(if (uri.scheme == "https") proxy else Proxy.NO_PROXY)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        // The production torrent transport deliberately refuses proxy routing.
        // This fixture is a real counted HTTPS exchange in the test APK, not a
        // production proxy exception. Only debug/QA variants have the in-memory
        // injection point; the release variant always uses pinned direct TLS.
        val controlledSource = TorrentLinkTransport { uri, _, timeout ->
            check(uri.scheme.equals("https", true) && uri.host == "example.com" &&
                uri.rawUserInfo == null && (uri.port == -1 || uri.port == 443))
            val connection = uri.toURL().openConnection(proxy) as HttpsURLConnection
            try {
                connection.sslSocketFactory = tls.socketFactory
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = timeout
                connection.readTimeout = timeout
                connection.setRequestProperty("Accept", "application/x-bittorrent")
                connection.setRequestProperty("User-Agent", "Chunks")
                val code = connection.responseCode
                object : TorrentLinkHop {
                    override val status = code
                    override val contentLength get() = connection.contentLengthLong
                    override fun header(name: String) = connection.getHeaderField(name)
                    override fun body() = connection.inputStream
                    override fun close() = connection.disconnect()
                }
            } catch (failure: Exception) {
                connection.disconnect()
                throw failure
            }
        }
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
        ProxySelector.setDefault(selector)
        // The production fetcher validates the resolver's candidate addresses before
        // transport. This fixture never dials that address, so public DNS is outside the
        // controlled HTTPS journey. The path still goes through normal address validation.
        val fixtureAddress = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(controlledSource) { host ->
            if (host == "example.com") listOf(fixtureAddress) else emptyList()
        }
        try {
            block()
        } finally {
            DebugTorrentLinkTransportOverride.fixture = originalSourceFixture
            ProxySelector.setDefault(originalSelector)
            HttpsURLConnection.setDefaultSSLSocketFactory(originalFactory)
        }
    }

    private fun waitForTag(tag: String) = rule.waitUntil(30_000) {
        rule.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1
    }

    private fun openInventory() {
        add.activate(ChunksSemantics.FOOTER_TRANSFERS)
        waitForTag(ChunksSemantics.TRANSFERS_SEARCH)
    }

    private fun awaitHttpsReview(scenario: ActivityScenario<MainActivity>, source: String, expectedHash: String) {
        try {
            rule.waitUntil(30_000) {
                var reviewed = false
                scenario.onActivity {
                    reviewed = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                        .reviewedTorrent.value?.preview?.infoHashV1 == expectedHash
                }
                reviewed
            }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            // #1838: a 30-second timeout alone cannot distinguish a fixture
            // request never sent from a validated source never adopted by the
            // retained Add owner. Emit only bounded booleans/counts, not URL,
            // query/token, full hash or raw provider response contents.
            val sourceRequests = runCatching { count("source_$source") }.getOrNull()
            val ownerHasReview = runCatching {
                var hasReview = false
                scenario.onActivity {
                    hasReview = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                        .reviewedTorrent.value != null
                }
                hasReview
            }.getOrNull()
            val addFooterVisible = runCatching {
                rule.onAllNodesWithTag(ChunksSemantics.FOOTER_ADD)
                    .fetchSemanticsNodes().isNotEmpty()
            }.getOrNull()
            val sourceFieldVisible = runCatching {
                rule.onAllNodesWithTag(ChunksSemantics.ADD_SOURCE_FIELD)
                    .fetchSemanticsNodes().isNotEmpty()
            }.getOrNull()
            val refusalCategory = runCatching {
                // Examine only whether one of Chunks' fixed public error messages
                // is present. Never copy UI source text, URI, query or credentials.
                listOf(
                    "NO_HOST" to TorrentLinkResult.NO_HOST,
                    "LOCAL_NETWORK" to TorrentLinkResult.LOCAL_NETWORK,
                    "PROXY" to TorrentLinkResult.PROXY,
                    "OFFLINE" to TorrentLinkResult.OFFLINE,
                    "TIMEOUT" to TorrentLinkResult.TIMEOUT,
                    "REFUSED" to TorrentLinkResult.REFUSED,
                    "NOT_FOUND" to TorrentLinkResult.NOT_FOUND,
                    "NOT_TORRENT" to TorrentLinkResult.NOT_TORRENT,
                    "UNEXPECTED" to TorrentLinkResult.UNEXPECTED,
                    "BUSY" to TorrentLinkResult.BUSY,
                    "DOWNGRADE" to TorrentLinkResult.DOWNGRADE,
                    "WEB_PAGE" to TorrentLinkResult.WEB_PAGE,
                    "TOO_LARGE" to TorrentLinkResult.TOO_LARGE
                ).firstOrNull { (_, message) ->
                    rule.onAllNodes(hasText(message, substring = true))
                        .fetchSemanticsNodes().isNotEmpty()
                }?.first ?: "NONE"
            }.getOrDefault("UNAVAILABLE")
            val net = runCatching { media.currentNetworkState() }.getOrNull()
            throw AssertionError(
                "Controlled HTTPS review was not retained: " +
                    "fixtureSourceRequests=${sourceRequests ?: "unavailable"} " +
                    "ownerHasAnyReviewedTorrent=${ownerHasReview ?: "unavailable"} " +
                    "addFooterVisible=${addFooterVisible ?: "unavailable"} " +
                    "sourceFieldVisible=${sourceFieldVisible ?: "unavailable"} " +
                    "intakeProblem=$refusalCategory " +
                    // #2118: whether the network the product sees still allows the fetch.
                    "online=${net?.online ?: "unavailable"} metered=${net?.metered ?: "unavailable"}",
                timeout
            )
        }
    }

    private fun reviewAndAdd(
        scenario: ActivityScenario<MainActivity>,
        source: String,
        expectedHash: String,
        optOut: Boolean
    ) {
        AddFormActions.source(rule)
        LazyComposeActions.replaceText(rule, hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD), "https://example.com/$source.torrent")
        LazyComposeActions.activateOnce(rule, hasText("Get torrent from link") and hasClickAction())
        awaitHttpsReview(scenario, source, expectedHash)
        assertNull("HTTPS review must make no native Add write", LocalEngineHolder.current()?.status(expectedHash))
        add.chooseStopped()
        AddFormActions.options(rule)
        val disclosure = hasText("Artwork & metadata") and hasClickAction()
        if (rule.onAllNodes(disclosure and hasStateDescription("Expanded")).fetchSemanticsNodes().isEmpty()) {
            LazyComposeActions.activateOnce(rule, disclosure and hasStateDescription("Collapsed"))
        }
        val choice = hasTestTag(ChunksSemantics.ADD_ARTWORK_CHOICE)
        fun requireChoice(expected: ToggleableState) {
            rule.waitUntil(15_000) {
                val nodes = rule.onAllNodes(choice).fetchSemanticsNodes()
                if (nodes.isEmpty()) {
                    val scroller = hasScrollToIndexAction()
                    if (rule.onAllNodes(scroller).fetchSemanticsNodes().size == 1) {
                        try {
                            rule.onNode(scroller).performScrollToNode(choice)
                        } catch (failure: AssertionError) {
                            if (!LazyComposeActions.retryableScrollFailure(failure)) throw failure
                        }
                    }
                }
                rule.onAllNodes(choice).fetchSemanticsNodes().singleOrNull()
                    ?.config?.getOrNull(SemanticsProperties.ToggleableState) == expected
            }
        }
        requireChoice(ToggleableState.On)
        if (optOut) {
            add.activate(ChunksSemantics.ADD_ARTWORK_CHOICE)
            requireChoice(ToggleableState.Off)
        }
        val phase = InstrumentationRegistry.getArguments().getString("chunks_media_phase")
        if (phase == "phaseA_submitTwoSourcesAndRefreshInventory" ||
            phase == "phaseB_restoredExclusionAndFreshPositiveControl") {
            android.util.Log.i("ChunksLocalAdd", "CHUNKS_LOCAL_ADD_STAGE fixture-submit phase=$phase")
        }
        add.submit()
        awaitStoppedRegistration(scenario, expectedHash)
        rule.waitUntil(30_000) {
            add.backToAdd()
            rule.onAllNodesWithTag(ChunksSemantics.ADD_ANOTHER).fetchSemanticsNodes().size == 1
        }
    }

    private fun awaitStoppedRegistration(scenario: ActivityScenario<MainActivity>, expectedHash: String) {
        try {
            rule.waitUntil(45_000) { LocalEngineHolder.current()?.status(expectedHash)?.stopped == true }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            var phase = "UNAVAILABLE"
            var ticket = "unavailable"
            var reviewedSourceExact = "unavailable"
            runCatching {
                scenario.onActivity {
                    val owner = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                    phase = owner.session.coordinator.phase.name
                    ticket = (owner.session.attemptedTicket != null).toString()
                    reviewedSourceExact = (owner.reviewedTorrent.value?.preview?.infoHashV1 == expectedHash).toString()
                }
            }
            val native = runCatching {
                val engine = LocalEngineHolder.current() ?: return@runCatching "NO_ENGINE"
                when (engine.status(expectedHash)?.stopped) {
                    true -> "STOPPED"
                    false -> "PRESENT_NOT_STOPPED"
                    null -> "MISSING"
                }
            }.getOrDefault("UNAVAILABLE")
            fun tagVisible(tag: String) = runCatching {
                rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty().toString()
            }.getOrDefault("unavailable")
            val submitEnabled = runCatching {
                rule.onAllNodes(hasTestTag(ChunksSemantics.ADD_SUBMIT) and isEnabled())
                    .fetchSemanticsNodes().isNotEmpty().toString()
            }.getOrDefault("unavailable")
            val visibleReason = runCatching {
                listOf(
                    "PRIOR_NATIVE_ACTION" to "A prior native action needs a fresh confirmed transfer list",
                    "ADMISSION_REFUSED" to "This local Add cannot be authorized",
                    "CLIENT_BUSY" to "Another local Add is still settling",
                    "PLACE_REFUSED" to "Choose a verified local download location before Add",
                    "PLACE_PREFLIGHT_REFUSED" to "The download location or subfolder is unavailable",
                    "ARTWORK_PERSISTENCE" to "The artwork exclusion could not be saved",
                    "DUPLICATE" to "This exact torrent already exists on this device"
                ).firstOrNull { (_, text) ->
                    rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
                }?.first ?: "NONE"
            }.getOrDefault("UNAVAILABLE")
            throw AssertionError("Controlled stopped Add was not observed: phase=$phase ticket=$ticket native=$native " +
                "submitVisible=${tagVisible(ChunksSemantics.ADD_SUBMIT)} " +
                "continuationVisible=${tagVisible(ChunksSemantics.ADD_ANOTHER)} " +
                "reviewedSourceExact=$reviewedSourceExact submitEnabled=$submitEnabled visibleReason=$visibleReason", timeout)
        }
    }

    private fun assertExclusion(hash: String, expected: Boolean) {
        val prefs = FileMediaAutomationPreferences(File(context.filesDir, "media/automation.json"))
        assertEquals("Exact Local job exclusion on disk", expected, prefs.isExcluded(key(hash)))
        val other = MediaTransferKey.of(UnifiedTransferKey.of(EnvironmentId("rtorrent:fixture"), hash))
        assertFalse("Exclusion must not spill into another environment", prefs.isExcluded(other))
    }

    private fun assertNoExcludedRequests() {
        for (category in listOf("search_excluded", "cast_excluded", "episode_excluded", "metadata_unexpected", "artwork")) {
            assertEquals("Independent HTTPS receiver counter for $category", 0, count(category))
        }
    }

    /** Failure-only bounded diagnostics. Never report source names, URLs,
     *  credentials, hashes or provider request contents. */
    private fun awaitFirstMetadataRequest(firstHash: String) {
        try {
            rule.waitUntil(45_000) { count("search_first") > 0 }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            val net = media.currentNetworkState()
            val s = media.loadSettings()
            val localPresent = runCatching {
                LocalEngineHolder.current()?.status(firstHash) != null
            }.getOrDefault(false)
            val kind = media.controller.recognize("Babylon.5.S02E07.mkv").kind
            throw AssertionError(
                "Controlled first metadata request absent: " +
                    "sourceFetched=${count("source_first") > 0} " +
                    "online=${net.online} metered=${net.metered} powerSaver=${net.powerSaver} " +
                    "onlineConsent=${s.onlineLookupConsent} automatic=${s.automaticLookup} " +
                    "showArtwork=${s.showArtwork} downloadArtwork=${s.downloadArtwork} " +
                    "tvmazeEnabled=${"tvmaze" !in s.disabledProviders} " +
                    "localTransferPresent=$localPresent kind=$kind",
                timeout
            )
        }
    }

    @Test fun sharedSignedLinkWaitsForReplacementAndExplicitFetch() = withControlledHttps {
        val original = "https://example.com/first.torrent"
        val shared = "https://example.com/signed.torrent?access=fixture%2Braw%2Ftoken"
        fun share(url: String) = Intent(Intent.ACTION_SEND, null, context, MainActivity::class.java).apply {
            type = "text/plain"
            clipData = ClipData.newPlainText("", url)
        }
        val replace = hasText("Use new source") and hasClickAction()
        val keep = hasText("Keep current draft") and hasClickAction()
        val fetch = hasText("Get torrent from link") and hasClickAction()
        val expectedHash = hash("control")
        val unrelatedHash = hash("first")

        ActivityScenario.launch<MainActivity>(share(original)).use { scenario ->
            fun waitForSource(accepted: String, pending: String? = null) = rule.waitUntil(30_000) {
                var matches = false
                scenario.onActivity {
                    val owner = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                    matches = owner.sourceDraft.value == accepted && owner.pendingSharedMagnet.value == pending
                }
                matches
            }
            fun assertNoAdd() {
                scenario.onActivity {
                    val owner = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                    assertEquals(UniversalAddRouteTarget.Local, owner.addDestination.value)
                    assertNull(owner.session.attemptedTicket)
                }
                // A cold ACTION_SEND opens the review-only Add route. The
                // Local engine may intentionally remain uninitialized until
                // transfers are visited or an authorized Add is submitted.
                // A missing holder cannot have registered a torrent; if the
                // engine exists, independently check both known hashes.
                val engine = LocalEngineHolder.current()
                assertNull(engine?.status(expectedHash))
                assertNull(engine?.status(unrelatedHash))
            }
            fun assertNoRequests() {
                assertEquals("Share review made an unsolicited HTTPS request", 0, JSONObject(fixture("counts")).length())
                assertNoAdd()
            }

            waitForTag(ChunksSemantics.ADD_SOURCE_FIELD)
            waitForSource(original)
            scenario.recreate()
            waitForTag(ChunksSemantics.ADD_SOURCE_FIELD)
            waitForSource(original)
            assertNoRequests()

            scenario.onActivity { it.startActivity(share(shared)) }
            waitForSource(original, shared)
            LazyComposeActions.activateOnce(rule, keep)
            waitForSource(original)
            assertNoRequests()

            scenario.onActivity { it.startActivity(share(shared)) }
            waitForSource(original, shared)
            LazyComposeActions.activateOnce(rule, replace)
            waitForSource(shared)
            add.requireSubmitBlocked()
            rule.onNodeWithText("Torrent link: example.com · signed.torrent").assertExists()
            assertNoRequests()

            LazyComposeActions.activateOnce(rule, fetch)
            awaitHttpsReview(scenario, "signed_share", expectedHash)
            assertEquals("The exact signed link was fetched once", 1, count("source_signed_share"))
            assertEquals("The superseded link was never fetched", 0, count("source_first"))
            assertEquals("The receiver saw no other HTTPS requests", 1, JSONObject(fixture("counts")).length())
            scenario.onActivity {
                val owner = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                assertNull("A fetched URL does not grant document custody", owner.reviewedTorrent.value?.originalDocument)
            }
            assertNoAdd()
        }
    }

    @Test fun phaseA_submitTwoSourcesAndRefreshInventory() = withControlledHttps {
        val first = hash("first")
        val excluded = hash("excluded")
        assertNotEquals(first, excluded)
        assertEquals(0, count("search_first"))
        assertNoExcludedRequests()
        media.updateSettings(MediaPrivacySettings(
            showArtwork = true, downloadArtwork = true, onlineLookupConsent = true, automaticLookup = true,
            disabledProviders = setOf("tmdb", "wikidata", "musicbrainz", "openlibrary")
        ))
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            waitForTag(ChunksSemantics.FOOTER_ADD)
            add.activate(ChunksSemantics.FOOTER_ADD)
            reviewAndAdd(scenario, "first", first, optOut = false)
            assertExclusion(first, false)
            // The canonical Transfers screen publishes the authorized inventory.
            // Trigger automatic lookup through that production source before
            // returning to the first receipt and choosing its next-Add action.
            openInventory()
            awaitFirstMetadataRequest(first)
            assertEquals(1, count("source_first"))

            add.activate(ChunksSemantics.FOOTER_ADD)
            add.activate(ChunksSemantics.ADD_ANOTHER)
            reviewAndAdd(scenario, "excluded", excluded, optOut = true)
            assertEquals(1, count("source_excluded"))
            assertExclusion(excluded, true)
            openInventory()
            scenario.recreate()
            waitForTag(ChunksSemantics.TRANSFERS_SEARCH)
            assertExclusion(excluded, true)
            assertTrue(requireNotNull(LocalEngineHolder.current()).saveResumeDataFor(excluded, 15_000))
            assertNoExcludedRequests()
            assertTrue(state.edit().putInt("phase-a-pid", Process.myPid()).commit())
        }
    }

    @Test fun phaseB_restoredExclusionAndFreshPositiveControl() = withControlledHttps {
        assertTrue("The first phase completed", state.contains("phase-a-pid"))
        assertNotEquals("Force stop must create a new process", state.getInt("phase-a-pid", 0), Process.myPid())
        val excluded = hash("excluded")
        val control = hash("control")
        assertNotEquals(excluded, control)
        assertEquals(0, count("search_control"))
        assertExclusion(excluded, true)
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            waitForTag(ChunksSemantics.FOOTER_TRANSFERS)
            openInventory()
            rule.waitUntil(45_000) { LocalEngineHolder.current()?.status(excluded)?.stopped == true }
            assertNoExcludedRequests()
            add.activate(ChunksSemantics.FOOTER_ADD)
            reviewAndAdd(scenario, "control", control, optOut = false)
            assertExclusion(control, false)
            openInventory()
            rule.waitUntil(45_000) { count("search_control") > 0 }
            assertEquals(1, count("source_control"))
            assertExclusion(excluded, true)
            assertNoExcludedRequests()
        }
    }
}
