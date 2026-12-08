package io.github.gamesbyian.chunks.discovery

import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.DebugTorrentLinkTransportOverride
import io.github.gamesbyian.chunks.LazyComposeActions
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledDiscoverySourceStatusTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun reviewedSourceErrorCopiesSafeFactsAndRevokesOnDisable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val requests = AtomicInteger()
        val gate = DiscoveryRuntime.gate(context)
        val originalGate = gate.enabled
        val sources = DiscoveryRuntime.sources(context)
        val originalSources = sources.list()
        val savedTransport = DebugTorrentLinkTransportOverride.fixture
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val name = "Installed Cafe\u0301"
        val origin = "rss-review.example"
        val endpoint = "https://$origin/opaque-path/rss?token=private-fixture-key"
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val fixture = TorrentLinkTransport { uri, addresses, _ ->
            check(uri.toString() == endpoint && addresses == listOf(ip))
            requests.incrementAndGet()
            object : TorrentLinkHop {
                override val status = 403
                override val contentLength = 0L
                override fun header(name: String): String? = null
                override fun body() = error("A refused response has no public body")
                override fun close() = Unit
            }
        }
        val expected = "$name\nRSS/Atom feed · contacts $origin\n${DiscoveryFeedFetcher.REFUSED}"
        var owned: FeedSubscription? = null
        try {
            assertTrue(gate.setEnabled(false))
            DiscoveryResults.clear()
            val saved = sources.add(name, endpoint) as FeedSubscriptionStore.Saved.Persisted
            owned = saved.subscription
            DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(fixture) {
                if (it == origin) listOf(ip) else throw UnknownHostException()
            }
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(intent).use {
                fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
                val toggle = hasTestTag("chunks.discover.enabled")
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                action("Downloads & storage")
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.discover"))
                LazyComposeActions.activateOnce(rule, toggle)
                rule.waitUntil(12_000) { gate.enabled && !DiscoveryResults.changingEnabled.value }
                assertEquals(0, requests.get())
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.refresh"))
                rule.waitUntil(20_000) {
                    (DiscoveryResults.states[saved.subscription.id] as? FeedRefreshState.Failed)?.message ==
                        DiscoveryFeedFetcher.REFUSED
                }
                assertEquals(1, requests.get())
                action("Review source status for $name")
                rule.onNode(hasTestTag("chunks.discover.refresh")).assertDoesNotExist()
                action("Copy source status")
                rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                assertEquals(1, requests.get())
                LazyComposeActions.activateOnce(rule, toggle)
                rule.waitUntil(12_000) { !gate.enabled && !DiscoveryResults.changingEnabled.value }
                rule.onNode(hasText("Copy source status")).assertDoesNotExist()
                LazyComposeActions.activateOnce(rule, toggle)
                rule.waitUntil(12_000) { gate.enabled && !DiscoveryResults.changingEnabled.value }
                rule.onNode(hasText("Copy source status")).assertDoesNotExist()
                assertEquals(1, requests.get())
                assertEquals(originalSources + saved.subscription, sources.list())
            }
        } finally {
            owned?.let { assertTrue(sources.remove(it.id)) }
            DebugTorrentLinkTransportOverride.fixture = savedTransport
            DiscoveryResults.clear()
            assertTrue(gate.setEnabled(originalGate))
        }
    }
}
