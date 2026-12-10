package io.github.gamesbyian.chunks.discovery

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.AndroidKeystoreSealingKeys
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.DebugTorrentLinkTransportOverride
import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.LazyComposeActions
import io.github.gamesbyian.chunks.LocalAddAttemptOwner
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android scheduling, app storage, and notification delivery with fixture HTTPS responses. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class InstalledDiscoveryWatchInstrumentedTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun addOpensDiscoveryAndAComparedListingReturnsOnlyToAddReview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val gate = DiscoveryRuntime.gate(context)
        val sources = DiscoveryRuntime.sources(context)
        val originallyEnabled = gate.enabled
        val originalTransport = DebugTorrentLinkTransportOverride.fixture
        val subscriptions = mutableListOf<String>()
        val requests = ConcurrentLinkedQueue<String>()
        val hash = "6bc5e89b809bbbc4a8667b88a1a535790aa06491"
        val firstHost = "first-discovery.example"
        val secondHost = "second-discovery.example"
        val address = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val fixture = TorrentLinkTransport { uri, addresses, _ ->
            val listing = when (uri.host) {
                firstHost -> "first" to "3"
                secondHost -> "second" to "19"
                else -> error("Unexpected fixture origin")
            }
            check(addresses == listOf(address) && uri.rawQuery.contains("q=sample") &&
                uri.rawQuery.contains("apikey=${listing.first}-fixture-key"))
            requests.add(uri.host)
            val bytes = """<rss xmlns:torznab="http://torznab.com/schemas/2015/feed"><channel><item>
                <title>Sample ${listing.first} 1080p</title>
                <link>magnet:?xt=urn:btih:$hash&amp;dn=${listing.first}</link>
                <torznab:attr name="seeders" value="${listing.second}"/>
                </item></channel></rss>""".toByteArray()
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = bytes.size.toLong()
                override fun header(name: String): String? = null
                override fun body() = bytes.inputStream()
                override fun close() = Unit
            }
        }
        fun tap(tag: String) = io.github.gamesbyian.chunks.ForegroundFocusWitness.atBoundary(
            io.github.gamesbyian.chunks.ForegroundFocusWitness.Stage.DISCOVERY_ACTION,
            UiDevice.getInstance(instrumentation), context.packageName, { null }) {
            LazyComposeActions.activateOnce(rule, hasTestTag(tag))
        }
        try {
            assertTrue(gate.setEnabled(false))
            DiscoveryResults.clear()
            DiscoveryWatch.sync(context)
            for ((host, key) in listOf(firstHost to "first", secondHost to "second")) {
                val saved = sources.add("$key fixture", "https://$host/api",
                    kind = FeedSubscription.Kind.TORZNAB, apiKey = "$key-fixture-key")
                subscriptions += (saved as FeedSubscriptionStore.Saved.Persisted).subscription.id
            }
            DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(fixture) {
                if (it == firstHost || it == secondHost) listOf(address) else throw UnknownHostException()
            }
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                val device = UiDevice.getInstance(instrumentation)
                val discovery = hasTestTag("chunks.discover")
                val add = hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD)
                fun route(name: String) {
                    var keyboard = false
                    if (scenario.state != Lifecycle.State.DESTROYED) scenario.onActivity { activity ->
                        keyboard = ViewCompat.getRootWindowInsets(activity.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    }
                    println("CHUNKS_DISCOVERY_BACK $name focused=${device.currentPackageName == context.packageName} " +
                        "resumed=${scenario.state == Lifecycle.State.RESUMED} keyboard=$keyboard " +
                        "discover=${rule.onAllNodes(discovery).fetchSemanticsNodes().size} " +
                        "add=${rule.onAllNodes(add).fetchSemanticsNodes().size}")
                }
                tap(ChunksSemantics.FOOTER_ADD)
                tap("chunks.add.discover")
                rule.onNodeWithTag("chunks.discover.enabled").assertIsOff()
                assertTrue(requests.isEmpty())
                rule.waitUntil(15_000) {
                    scenario.state == Lifecycle.State.RESUMED && device.currentPackageName == context.packageName &&
                        rule.onAllNodes(discovery).fetchSemanticsNodes().size == 1
                }
                route("before")
                try {
                    // Back stays inside the same Activity window. Observe the screen after one real key event.
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    rule.waitUntil(15_000) {
                        scenario.state == Lifecycle.State.RESUMED && device.currentPackageName == context.packageName &&
                            rule.onAllNodes(discovery).fetchSemanticsNodes().isEmpty() &&
                            rule.onAllNodes(add).fetchSemanticsNodes().size == 1
                    }
                } finally { route("after") }
                tap("chunks.add.discover")
                tap("chunks.discover.enabled")
                rule.waitUntil(10_000) { gate.enabled && !DiscoveryResults.changingEnabled.value }
                rule.onNodeWithTag("chunks.discover").performScrollToNode(hasTestTag("chunks.discover.query"))
                rule.onNodeWithTag("chunks.discover.query").performTextInput("sample")
                tap("chunks.discover.search")
                rule.waitUntil(15_000) { requests.size == 2 && DiscoveryResults.searchStates.values.all { it is FeedRefreshState.Updated } }
                assertEquals(setOf(firstHost, secondHost), requests.toSet())
                tap("chunks.discover.compare")
                LazyComposeActions.activateOnce(rule, hasText("Next listing") and hasClickAction())
                rule.onNodeWithText("Sample second 1080p").assertExists()
                rule.onNodeWithText("19 seeders (reported by indexer)", substring = true).assertExists()
                tap("chunks.discover.review_add")
            // Marking the listing seen is independent of Compose consuming the retained Add offer.
            val sourceField = hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD)
            rule.waitUntil(15_000) { rule.onAllNodes(sourceField).fetchSemanticsNodes().isNotEmpty() }
            val selectedMagnet = "magnet:?xt=urn:btih:$hash&dn=second"
            rule.onNode(sourceField and hasText(selectedMagnet)).assertExists()
                scenario.onActivity {
                    val add = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                assertEquals(selectedMagnet, add.sourceDraft.value)
                assertNull(add.pendingSharedMagnet.value)
                    assertNull(add.session.attemptedTicket)
                }
            rule.waitUntil(10_000) { DiscoverySeenStore(context).isSeen("btih:$hash") }
                assertNull(LocalEngineHolder.current()?.status(hash))
                assertEquals(2, requests.size)
            }
        } finally {
            gate.setEnabled(false)
            DiscoveryResults.clear()
            subscriptions.forEach { sources.remove(it) }
            DebugTorrentLinkTransportOverride.fixture = originalTransport
            gate.setEnabled(originallyEnabled)
            DiscoveryWatch.sync(context)
        }
    }

    @Test fun installedFeedSignInSurvivesReloadAndRevokesWithoutAnAnonymousRetry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val gate = DiscoveryRuntime.gate(context)
        val sources = DiscoveryRuntime.sources(context)
        val oldGate = gate.enabled
        val oldTransport = DebugTorrentLinkTransportOverride.fixture
        val url = "https://signed-rss-installed.example/rss"
        val host = requireNotNull(URI(url).host)
        val otherHost = "signed-rss-redirect.example"
        val address = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val paths = ConcurrentLinkedQueue<String>()
        val anonymous = AtomicInteger()
        val unexpected = AtomicInteger()
        val redirect = AtomicBoolean()
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop {
                anonymous.incrementAndGet()
                error("Unexpected unsigned discovery request")
            }

            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                if (uri.toString() != url || addresses != listOf(address) ||
                    headers != mapOf("Authorization" to "Bearer signed-feed-fixture")) {
                    unexpected.incrementAndGet()
                    error("Unexpected signed discovery request")
                }
                paths.add(uri.path)
                val statusCode = if (redirect.get()) 302 else 200
                val bytes = "<rss><channel><title>Installed signed feed</title></channel></rss>".toByteArray()
                return object : TorrentLinkHop {
                    override val status = statusCode
                    override val contentLength = bytes.size.toLong()
                    override fun header(name: String) = if (name.equals("Location", ignoreCase = true))
                        "https://$otherHost/rss".takeIf { statusCode == 302 } else null
                    override fun body() = bytes.inputStream()
                    override fun close() = Unit
                }
            }
        }
        fun tap(tag: String) = LazyComposeActions.activateOnce(rule, hasTestTag(tag))
        fun action(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
        fun enter(tag: String, text: String) {
            rule.onNodeWithTag("chunks.discover").performScrollToNode(hasTestTag(tag))
            rule.onNodeWithTag(tag).performTextInput(text)
        }
        fun readSource() = sources.list().singleOrNull { it.url == url }
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        try {
            assertTrue(gate.setEnabled(false))
            DiscoveryWatch.sync(context)
            DiscoveryResults.clear()
            DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(transport) {
                if (it == host || it == otherHost) listOf(address) else throw UnknownHostException()
            }
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                tap(ChunksSemantics.FOOTER_ADD)
                tap("chunks.add.discover")
                tap("chunks.discover.enabled")
                rule.waitUntil(10_000) { gate.enabled && !DiscoveryResults.changingEnabled.value }
                enter("chunks.discover.feed_url", url)
                tap("chunks.discover.require_feed_signin")
                enter("chunks.discover.feed_signin_name", "Authorization")
                enter("chunks.discover.feed_signin_value", "Bearer signed-feed-fixture")
                tap("chunks.discover.save_feed")
                rule.waitUntil(10_000) { readSource()?.signIn != null }
                val id = requireNotNull(readSource()).id
                assertTrue(paths.isEmpty())
                scenario.recreate()
                // Discovery is a transient tool. Return through its public Add entry after a recreation.
                if (rule.onAllNodes(hasTestTag("chunks.discover")).fetchSemanticsNodes().isEmpty()) {
                    tap(ChunksSemantics.FOOTER_ADD)
                    tap("chunks.add.discover")
                }
                tap("chunks.discover.refresh")
                rule.waitUntil(15_000) { DiscoveryResults.states[id] is FeedRefreshState.Updated }
                redirect.set(true)
                tap("chunks.discover.refresh")
                rule.waitUntil(15_000) {
                    (DiscoveryResults.states[id] as? FeedRefreshState.Failed)?.message == DiscoveryFeedFetcher.CROSS_SITE
                }
                action("Remove sign-in…")
                action("Remove feed sign-in")
                rule.waitUntil(10_000) { readSource()?.let { it.requiresSignIn && it.signIn == null } == true &&
                    DiscoveryResults.states[id] == null && runCatching {
                        rule.onNodeWithTag("chunks.discover").performScrollToNode(hasText(DiscoveryFeedFetcher.SIGN_IN_REQUIRED))
                        rule.onNodeWithTag("chunks.discover.refresh").assertIsNotEnabled()
                    }.isSuccess }
                assertEquals(listOf("/rss", "/rss"), paths.toList())
                assertEquals(0, anonymous.get())
                assertEquals(0, unexpected.get())
            }
        } finally {
            gate.setEnabled(false)
            DiscoveryResults.clear()
            readSource()?.let { sources.remove(it.id) }
            DebugTorrentLinkTransportOverride.fixture = oldTransport
            gate.setEnabled(oldGate)
            DiscoveryWatch.sync(context)
        }
    }

    @Test fun revokedAndroidKeystoreSignInCannotBeUsedFromAnOlderRestoredRoster() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("chunks_installed_discovery_revocation_fixture", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().commit())
        fun storeContext(persistence: SharedPreferences): Context = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String?, mode: Int) = persistence
        }
        val working = FeedSubscriptionStore(storeContext(prefs))
        val gate = DiscoveryGate(object : DiscoveryGate.Store {
            override fun read() = DiscoveryGate.Settings(enabled = true)
            override fun write(settings: DiscoveryGate.Settings) = true
        })
        val signIn = DownloadSignIn("https://discovery-revoke.example", DownloadSignIn.Kind.HEADER,
            "Authorization", "Bearer installed-revocation-fixture")
        val saved = (working.add("Revoked fixture", "https://discovery-revoke.example/rss", signIn = signIn)
            as FeedSubscriptionStore.Saved.Persisted).subscription
        try {
            assertEquals(signIn, FeedSubscriptionStore(storeContext(prefs)).list().single().signIn)
            val previous = prefs.getString(FeedSubscriptionStore.K_RECORD, null)
            val unavailable = object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }

                        override fun remove(key: String?): SharedPreferences.Editor {
                            editor.remove(key)
                            return this
                        }

                        override fun commit() = false
                    }
                }
            }
            val failed = FeedSubscriptionStore(storeContext(unavailable))
            assertEquals(saved, failed.list().single())
            assertTrue(failed.changeFeedSignIn(saved, null) is FeedSubscriptionStore.Saved.MemoryOnly)
            assertEquals(previous, prefs.getString(FeedSubscriptionStore.K_RECORD, null))
            val retained = FeedSubscriptionStore(storeContext(prefs)).list().single()
            assertEquals(saved.copy(signIn = null), retained)
            val fetcher = DiscoveryFeedFetcher(gate, { error("Revoked feed cannot resolve a host") },
                TorrentLinkTransport { _, _, _ -> error("Revoked feed cannot contact a host") }, { 1_000L })
            assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.SIGN_IN_REQUIRED),
                fetcher.refresh(retained.url, requireNotNull(gate.begin()), retained))
        } finally {
            working.remove(saved.id)
            prefs.edit().clear().commit()
        }
    }

    @Test fun savedHoldDoesNotConfirmRevocationWhenTheAndroidCredentialRemains() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("chunks_installed_discovery_erasure_fixture", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().commit())
        val fixture = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String?, mode: Int) = prefs
        }
        val rosterKeys = AndroidKeystoreSealingKeys(FeedSubscriptionStore.ALIAS)
        fun sourceKey(id: String) = AndroidKeystoreSealingKeys("chunks_installed_erasure_fixture_$id")
        val success = FeedSubscriptionStore(fixture, rosterKeys, ::sourceKey)
        val signIn = DownloadSignIn("https://discovery-revoke.example", DownloadSignIn.Kind.HEADER,
            "Authorization", "Bearer installed-erasure-fixture")
        val saved = (success.add("Fixture", "https://discovery-revoke.example/rss", signIn = signIn)
            as FeedSubscriptionStore.Saved.Persisted).subscription
        try {
            val denied = FeedSubscriptionStore(fixture, rosterKeys) { id ->
                object : SealingKeys by sourceKey(id) {
                    override fun erase() = Unit
                }
            }
            assertNotNull(sourceKey(saved.id).decryptionKey())
            assertEquals(FeedSubscriptionStore.Saved.Refused(FeedSubscriptionStore.SIGN_IN_CHANGE_UNCONFIRMED),
                denied.changeFeedSignIn(denied.list().single(), null))
            val fresh = FeedSubscriptionStore(fixture, rosterKeys, ::sourceKey).list().single()
            assertEquals(saved.copy(signIn = null), fresh)
            assertNotNull(sourceKey(saved.id).decryptionKey())
            val gate = DiscoveryGate(object : DiscoveryGate.Store {
                override fun read() = DiscoveryGate.Settings(enabled = true)
                override fun write(settings: DiscoveryGate.Settings) = true
            })
            val fetcher = DiscoveryFeedFetcher(gate, { error("A held feed cannot resolve a host") },
                TorrentLinkTransport { _, _, _ -> error("A held feed cannot contact a host") }, { 1_000L })
            assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.SIGN_IN_REQUIRED),
                fetcher.refresh(fresh.url, requireNotNull(gate.begin()), fresh))
        } finally {
            sourceKey(saved.id).erase()
            prefs.edit().clear().commit()
        }
    }

    @Test fun optedInAndroidCheckPostsOnlyCountsAndLeavesTransfersUntouched() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val gate = DiscoveryRuntime.gate(context)
        val sources = DiscoveryRuntime.sources(context)
        val settings = DiscoveryWatchStore(context)
        val originalGate = gate.enabled
        val originalSettings = settings.settings()
        val originalStates = settings.states()
        val originalLastCheck = settings.lastCheckMillis
        val originalTransport = DebugTorrentLinkTransportOverride.fixture
        val hash = "79fc08a483e5a92e644b0d996270edca8819bf49"
        val excludedHash = "71da9264eaefa600179d0bc9d54a8b75be2cc560"
        val itemTitle = "Private fixture release"
        val filterText = "private fixture release"
        val filters = DiscoverySavedFilterStore(context)
        val host = "rss-installed.example"
        val unselectedHost = "rss-unselected-installed.example"
        val feedUrl = "https://$host/rss?token=fixture-key"
        val requests = AtomicInteger()
        val unselectedLookups = AtomicInteger()
        val newItem = AtomicBoolean()
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val fixture = TorrentLinkTransport { uri, addresses, _ ->
            check(uri.toString() == feedUrl && addresses == listOf(ip)) { "Unexpected discovery fixture route" }
            requests.incrementAndGet()
            val items = if (newItem.get()) {
                "<item><title>$itemTitle</title><link>magnet:?xt=urn:btih:$hash</link></item>" +
                    "<item><title>Unrelated feed entry</title><link>magnet:?xt=urn:btih:$excludedHash</link></item>"
            } else ""
            val body = "<rss><channel><title>Private fixture feed</title>$items</channel></rss>".toByteArray()
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = body.size.toLong()
                override fun header(name: String): String? = null
                override fun body() = body.inputStream()
                override fun close() = Unit
            }
        }
        fun pendingJob() = scheduler.getPendingJob(DiscoveryWatch.JOB_ID)
        fun notification() = notifications.activeNotifications
            .singleOrNull { it.id == DiscoveryWatch.NOTIFICATION_ID }?.notification
        fun runCheck() {
            val command = "cmd jobscheduler run -f -u current ${context.packageName} ${DiscoveryWatch.JOB_ID}"
            assertTrue("Android did not start the Discovery check", device.executeShellCommand(command).contains("Running job"))
        }

        fun stage(label: String) = android.util.Log.i("ChunksDiscoveryWitness",
            "CHUNKS_SAFE_DIAG discovery-watch stage=$label")

        var source: FeedSubscription? = null
        var unselectedSource: FeedSubscription? = null
        try {
            stage("entry")
            assertTrue(gate.setEnabled(false))
            assertTrue(settings.setSettings(DiscoveryWatchStore.Settings(selectedSources = emptySet())))
            assertEquals(DiscoverySavedFilterStore.Saved.Persisted, filters.add(filterText))
            DiscoveryWatch.sync(context)
            notifications.cancel(DiscoveryWatch.NOTIFICATION_ID)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            val saved = sources.add("Installed RSS fixture", feedUrl)
            source = when (saved) {
                is FeedSubscriptionStore.Saved.Persisted -> saved.subscription
                is FeedSubscriptionStore.Saved.MemoryOnly -> saved.subscription
                is FeedSubscriptionStore.Saved.Refused -> null
            }
            assertTrue("Fixture subscription must be sealed", saved is FeedSubscriptionStore.Saved.Persisted)
            val feed = requireNotNull(source)
            unselectedSource = (sources.add("Unselected RSS fixture", "https://$unselectedHost/rss")
                as FeedSubscriptionStore.Saved.Persisted).subscription
            stage("fixture")
            DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(fixture) {
                if (it == unselectedHost) unselectedLookups.incrementAndGet()
                if (it == host) listOf(ip) else throw UnknownHostException()
            }
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.activateOnce(rule, hasText("Downloads & storage") and hasClickAction())
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.discover"))
                assertNull(pendingJob())
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.enabled"))
                rule.waitUntil(10_000) { gate.enabled }
                assertNull(pendingJob())
                assertEquals(0, requests.get())
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.watch_source") and
                    hasText("Include Installed RSS fixture in background checks"))
                rule.waitUntil(10_000) { settings.settings().selectedSources == setOf(feed.id) }
                LazyComposeActions.activateOnce(rule, hasText("Filter alerts for Installed RSS fixture…") and hasClickAction())
                LazyComposeActions.activateOnce(rule, hasText("Use filter · $filterText") and hasClickAction(),
                    scrollToTarget = false)
                rule.waitUntil(10_000) {
                    settings.settings().alertFilters[feed.id] == DiscoveryWatchPolicy.filterIdentity(filterText)
                }
                assertNull(pendingJob())
                assertEquals(0, requests.get())
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.watch"))
                rule.waitUntil(10_000) { pendingJob() != null }
                stage("opt-in")

                runCheck()
                rule.waitUntil(15_000) { settings.states()[feed.id]?.known == emptyList<String>() }
                assertEquals(1, requests.get())
                assertNull(notification())
                rule.waitUntil(10_000) {
                    val state = device.executeShellCommand(
                        "cmd jobscheduler get-job-state -u current ${context.packageName} ${DiscoveryWatch.JOB_ID}")
                    Regex("\\bactive\\b").find(state) == null
                }
                stage("baseline")
                val baseline = settings.states()
                val due = baseline.getValue(feed.id).copy(nextDueMillis = 0L)
                assertTrue(settings.write(baseline + (feed.id to due), settings.lastCheckMillis))
                newItem.set(true)
                runCheck()
                rule.waitUntil(15_000) { notification() != null }
                val posted = requireNotNull(notification())
                stage("new-item")
                assertEquals(DiscoveryWatch.CHANNEL_ID, posted.channelId)
                assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
                assertEquals("New items in your feeds", posted.extras.getString(Notification.EXTRA_TITLE))
                assertEquals("1 new feed item to review in Discover. Nothing was added.",
                    posted.extras.getString(Notification.EXTRA_TEXT))
                assertEquals(2, requests.get())
                rule.waitUntil(10_000) {
                    (DiscoveryResults.states[feed.id] as? FeedRefreshState.Updated)?.entries?.map { it.infoHash }?.toSet() ==
                        setOf(hash, excludedHash)
                }
                rule.onNodeWithTag("chunks.discover").performScrollToNode(hasText(itemTitle))
                rule.onNodeWithText(itemTitle).assertExists()
                scenario.onActivity {
                    val add = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                    assertNull(add.session.attemptedTicket)
                }
                assertNull(LocalEngineHolder.current()?.status(hash))
                assertNull(LocalEngineHolder.current()?.status(excludedHash))
                assertEquals("An unselected feed must never be resolved by the watch", 0, unselectedLookups.get())
                assertNull(settings.states()[requireNotNull(unselectedSource).id])
                stage("privacy")

                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.enabled"))
                rule.waitUntil(10_000) { !gate.enabled && pendingJob() == null }
                assertEquals(2, requests.get())
                stage("revoked")
            }
        } finally {
            gate.setEnabled(false)
            DiscoveryWatch.sync(context)
            notifications.cancel(DiscoveryWatch.NOTIFICATION_ID)
            source?.let { sources.remove(it.id) }
            unselectedSource?.let { sources.remove(it.id) }
            filters.remove(filterText)
            settings.write(originalStates, originalLastCheck)
            if (originalLastCheck == null) context.getSharedPreferences(DiscoveryWatchStore.PREFS, 0)
                .edit().remove(DiscoveryWatchStore.K_LAST).commit()
            settings.setSettings(originalSettings)
            DebugTorrentLinkTransportOverride.fixture = originalTransport
            gate.setEnabled(originalGate)
            DiscoveryWatch.sync(context)
        }
    }
}
