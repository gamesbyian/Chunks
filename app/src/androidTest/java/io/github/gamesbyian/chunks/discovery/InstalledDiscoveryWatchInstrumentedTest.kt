package io.github.gamesbyian.chunks.discovery

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Intent
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.DebugTorrentLinkTransportOverride
import io.github.gamesbyian.chunks.ForegroundFocusWitness
import io.github.gamesbyian.chunks.LazyComposeActions
import io.github.gamesbyian.chunks.LocalAddAttemptOwner
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.assertEquals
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
        val device = UiDevice.getInstance(instrumentation)
        fun at(stage: ForegroundFocusWitness.Stage, action: () -> Unit) =
            ForegroundFocusWitness.atBoundary(stage, device, context.packageName, { null }, action)
        fun tap(tag: String, stage: ForegroundFocusWitness.Stage) = at(stage) {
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
                tap(ChunksSemantics.FOOTER_ADD, ForegroundFocusWitness.Stage.DISCOVERY_ADD_FOOTER)
                tap("chunks.add.discover", ForegroundFocusWitness.Stage.DISCOVERY_OPEN)
                rule.onNodeWithTag("chunks.discover.enabled").assertIsOff()
                assertTrue(requests.isEmpty())
                at(ForegroundFocusWitness.Stage.DISCOVERY_BACK) {
                    // UiDevice.pressBack waits for a window-content accessibility
                    // event, not an independent acknowledgement that Add returned.
                    // A missed event can report false after dispatch. Never send a
                    // second Back: require the actual destination either way.
                    var dismissedKnownAnr = false
                    var nextProbeAt = 0L
                    rule.waitUntil(10_000) {
                        var focused = false
                        scenario.onActivity { focused = it.hasWindowFocus() }
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (!focused && !dismissedKnownAnr && now >= nextProbeAt) {
                            nextProbeAt = now + 500L
                            dismissedKnownAnr =
                                io.github.gamesbyian.chunks.dismissExactUnrelatedSystemAnr(device)
                        }
                        focused
                    }
                    val reported = device.pressBack()
                    try {
                        rule.waitUntil(10_000) {
                            rule.onAllNodes(hasTestTag("chunks.discover")).fetchSemanticsNodes().isEmpty() &&
                                rule.onAllNodes(hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD))
                                    .fetchSemanticsNodes().size == 1
                        }
                    } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                        throw AssertionError("Single Back did not return to Add; window-event-reported=$reported", timeout)
                    }
                    assertTrue("Back must not fetch a feed", requests.isEmpty())
                }
                tap("chunks.add.discover", ForegroundFocusWitness.Stage.DISCOVERY_REOPEN)
                tap("chunks.discover.enabled", ForegroundFocusWitness.Stage.DISCOVERY_ENABLE)
                rule.waitUntil(10_000) { gate.enabled && !DiscoveryResults.changingEnabled.value }
                at(ForegroundFocusWitness.Stage.DISCOVERY_QUERY) {
                    rule.onNodeWithTag("chunks.discover").performScrollToNode(hasTestTag("chunks.discover.query"))
                    rule.onNodeWithTag("chunks.discover.query").performTextInput("sample")
                }
                tap("chunks.discover.search", ForegroundFocusWitness.Stage.DISCOVERY_SEARCH)
                rule.waitUntil(15_000) { requests.size == 2 && DiscoveryResults.searchStates.values.all { it is FeedRefreshState.Updated } }
                assertEquals(setOf(firstHost, secondHost), requests.toSet())
                tap("chunks.discover.compare", ForegroundFocusWitness.Stage.DISCOVERY_COMPARE)
                at(ForegroundFocusWitness.Stage.DISCOVERY_NEXT) {
                    LazyComposeActions.activateOnce(rule, hasText("Next listing") and hasClickAction())
                }
                rule.onNodeWithText("Sample second 1080p").assertExists()
                rule.onNodeWithText("19 seeders (reported by indexer)", substring = true).assertExists()
                tap("chunks.discover.review_add", ForegroundFocusWitness.Stage.DISCOVERY_REVIEW)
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
        val itemTitle = "Private fixture release"
        val host = "rss-installed.example"
        val feedUrl = "https://$host/rss?token=fixture-key"
        val requests = AtomicInteger()
        val newItem = AtomicBoolean()
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val fixture = TorrentLinkTransport { uri, addresses, _ ->
            check(uri.toString() == feedUrl && addresses == listOf(ip)) { "Unexpected discovery fixture route" }
            requests.incrementAndGet()
            val item = if (newItem.get())
                "<item><title>$itemTitle</title><link>magnet:?xt=urn:btih:$hash</link></item>" else ""
            val body = "<rss><channel><title>Private fixture feed</title>$item</channel></rss>".toByteArray()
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
        try {
            stage("entry")
            assertTrue(gate.setEnabled(false))
            assertTrue(settings.setSettings(DiscoveryWatchStore.Settings()))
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
            stage("fixture")
            DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(fixture) {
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
                    (DiscoveryResults.states[feed.id] as? FeedRefreshState.Updated)?.entries?.singleOrNull()?.infoHash == hash
                }
                rule.onNodeWithTag("chunks.discover").performScrollToNode(hasText(itemTitle))
                rule.onNodeWithText(itemTitle).assertExists()
                scenario.onActivity {
                    val add = ViewModelProvider(it)[LocalAddAttemptOwner::class.java]
                    assertNull(add.session.attemptedTicket)
                }
                assertNull(LocalEngineHolder.current()?.status(hash))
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
