package io.github.gamesbyian.chunks.discovery

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Intent
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class InstalledWatchedIndexerSearchInstrumentedTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun exactSavedIndexerRunsOnAndroidAndRequiresManualReviewOfTheResult() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val gate = DiscoveryRuntime.gate(context)
        val sources = DiscoveryRuntime.sources(context)
        val watches = DiscoveryWatchStore(context)
        val searches = DiscoverySavedFilterStore.searches(context)
        val oldGate = gate.enabled
        val oldSettings = watches.settings()
        val oldStates = watches.states()
        val oldLastCheck = watches.lastCheckMillis
        val oldTransport = DebugTorrentLinkTransportOverride.fixture
        val host = "watched-search-installed.example"
        val excluded = "excluded-search-installed.example"
        val label = "Watched search fixture"
        val query = "installed watch fixture"
        val queryId = DiscoveryWatchPolicy.filterIdentity(query)
        val title = "Installed watched indexer release"
        val hash = "87ab5e1611632353de8e6b76b3505ecd03ed11aa"
        val address = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val sourcesMade = mutableListOf<String>()
        val wantedLookups = AtomicInteger()
        val excludedLookups = AtomicInteger()
        val requests = AtomicInteger()
        val newItem = AtomicBoolean()
        val transport = TorrentLinkTransport { uri, addresses, _ ->
            check(uri.host == host && uri.path == "/api" && addresses == listOf(address)) { "Unexpected indexer route" }
            check(uri.rawQuery == "t=search&q=installed%20watch%20fixture&apikey=watch-fixture-key") { "Unexpected reviewed query" }
            requests.incrementAndGet()
            val entry = if (newItem.get()) {
                "<item><title>$title</title><link>magnet:?xt=urn:btih:$hash</link></item>"
            } else ""
            val bytes = "<rss><channel><title>Fixture</title>$entry</channel></rss>".toByteArray()
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = bytes.size.toLong()
                override fun header(name: String): String? = null
                override fun body() = bytes.inputStream()
                override fun close() = Unit
            }
        }
        fun pending() = scheduler.getPendingJob(DiscoveryWatch.JOB_ID)
        fun activeNotice() = notifications.activeNotifications
            .singleOrNull { it.id == DiscoveryWatch.NOTIFICATION_ID }?.notification
        fun runJob() {
            val answer = device.executeShellCommand(
                "cmd jobscheduler run -f -u current ${context.packageName} ${DiscoveryWatch.JOB_ID}")
            assertTrue("Android did not start the existing Discovery job", answer.contains("Running job"))
        }
        fun tap(tag: String) = LazyComposeActions.activateOnce(rule, hasTestTag(tag))
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())

        try {
            assertTrue(gate.setEnabled(false))
            DiscoveryResults.clear()
            assertTrue(watches.setSettings(DiscoveryWatchStore.Settings(selectedSources = emptySet())))
            DiscoveryWatch.sync(context)
            notifications.cancel(DiscoveryWatch.NOTIFICATION_ID)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            val selected = (sources.add(label, "https://$host/api", kind = FeedSubscription.Kind.TORZNAB,
                apiKey = "watch-fixture-key") as FeedSubscriptionStore.Saved.Persisted).subscription
            sourcesMade += selected.id
            sourcesMade += (sources.add("Unselected search fixture", "https://$excluded/api", kind = FeedSubscription.Kind.TORZNAB,
                apiKey = "other-fixture-key") as FeedSubscriptionStore.Saved.Persisted).subscription.id
            DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(transport) {
                if (it == excluded) excludedLookups.incrementAndGet()
                if (it != host) throw UnknownHostException()
                wantedLookups.incrementAndGet()
                listOf(address)
            }
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                tap(ChunksSemantics.FOOTER_ADD)
                tap("chunks.add.discover")
                tap("chunks.discover.enabled")
                rule.waitUntil(10_000) { gate.enabled }
                rule.onNodeWithTag("chunks.discover").performScrollToNode(hasTestTag("chunks.discover.query"))
                if (sources.searchSelection()?.contains(selected.id) == false) press("$label · $host")
                rule.onNodeWithTag("chunks.discover").performScrollToNode(hasTestTag("chunks.discover.query"))
                rule.onNodeWithTag("chunks.discover.query").performTextInput(query)
                tap("chunks.discover.save_search")
                rule.waitUntil(10_000) { query in searches.confirmed() }
                press("Review scheduling on $label")
                press("Schedule this saved search")
                rule.waitUntil(10_000) { watches.settings().searches == mapOf(selected.id to queryId) }
                assertNull(pending())
                assertEquals(0, wantedLookups.get())
                tap("chunks.discover.watch")
                rule.waitUntil(10_000) { pending() != null }

                runJob()
                rule.waitUntil(15_000) { watches.states()[selected.id]?.known == emptyList<String>() }
                assertEquals(1, requests.get())
                assertNull(activeNotice())
                rule.waitUntil(10_000) {
                    val state = device.executeShellCommand(
                        "cmd jobscheduler get-job-state -u current ${context.packageName} ${DiscoveryWatch.JOB_ID}")
                    Regex("\\bactive\\b").find(state) == null
                }
                val baseline = watches.states().getValue(selected.id)
                assertTrue(watches.write(mapOf(selected.id to baseline.copy(nextDueMillis = 0L)), watches.lastCheckMillis))
                newItem.set(true)
                runJob()
                rule.waitUntil(15_000) { activeNotice() != null && DiscoveryResults.watchedSearches[selected.id]?.update?.entries?.size == 1 }
                val posted = requireNotNull(activeNotice())
                assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
                assertEquals("1 new item to review in Discover. Nothing was added.", posted.extras.getString(Notification.EXTRA_TEXT))
                assertNull(DiscoveryResults.searchQuery.value)
                press("View checked results from $label")
                rule.onNodeWithTag("chunks.discover").performScrollToNode(hasText(title))
                rule.onNodeWithText(title).assertExists()
                assertEquals(2, requests.get())
                assertEquals(0, excludedLookups.get())
                scenario.onActivity { assertNull(ViewModelProvider(it)[LocalAddAttemptOwner::class.java].session.attemptedTicket) }
                assertNull(LocalEngineHolder.current()?.status(hash))
                press("Stop scheduled search on $label")
                rule.waitUntil(10_000) { watches.settings().searches.isEmpty() && pending() == null }
                assertEquals(2, wantedLookups.get())
            }
        } finally {
            gate.setEnabled(false)
            DiscoveryWatch.sync(context)
            DiscoveryResults.clear()
            notifications.cancel(DiscoveryWatch.NOTIFICATION_ID)
            sourcesMade.forEach { sources.remove(it) }
            searches.remove(query)
            watches.write(oldStates, oldLastCheck)
            if (oldLastCheck == null) context.getSharedPreferences(DiscoveryWatchStore.PREFS, 0)
                .edit().remove(DiscoveryWatchStore.K_LAST).commit()
            watches.setSettings(oldSettings)
            DebugTorrentLinkTransportOverride.fixture = oldTransport
            gate.setEnabled(oldGate)
            DiscoveryWatch.sync(context)
        }
    }
}
