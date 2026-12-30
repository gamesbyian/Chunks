package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.ServiceHttp
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.LazyComposeActions
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Installed Discovery UI and device Keystore with deterministic service responses. */
@RunWith(AndroidJUnit4::class)
class InstalledProwlarrConnectionInstrumentedTest {
    @get:Rule val rule = createComposeRule()

    @Test fun connectsOnceReopensTheSavedSignInAndDisconnectsWhileDiscoveryIsOff() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("chunks_installed_prowlarr_witness", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().commit())
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String?, mode: Int) = prefs
        }
        val sources = FeedSubscriptionStore(isolated)
        val gate = DiscoveryRuntime.gate(context)
        val oldDiscovery = gate.enabled
        val root = "https://prowlarr-installed.example/config"
        val key = "disposable-installed-prowlarr-key"
        val direct = (sources.add("Existing direct indexer", "$root/7/api",
            kind = FeedSubscription.Kind.TORZNAB, apiKey = key) as FeedSubscriptionStore.Saved.Persisted).subscription
        val unrelated = (sources.add("Separate direct indexer", "https://other-installed-indexer.example/api",
            kind = FeedSubscription.Kind.TORZNAB, apiKey = "separate-fixture-key") as FeedSubscriptionStore.Saved.Persisted).subscription
        val independent = listOf(direct, unrelated)
        val requests = ConcurrentLinkedQueue<String>()
        val service = ServiceHttp { address, headers ->
            assertEquals(URI(root).host, address.host)
            assertEquals("https", address.scheme)
            assertEquals(key, headers["X-Api-Key"])
            val response = when (address.path) {
                "/config/api/v1/system/status" -> """{"appName":"Prowlarr","version":"3.1.0.5799"}"""
                "/config/api/v1/indexer" -> """[
                    {"id":1,"name":"Installed Public","protocol":"torrent","enable":true,"privacy":"public"},
                    {"id":4,"name":"Installed Private","protocol":"torrent","enable":true,"privacy":"private"},
                    {"id":7,"name":"Existing direct","protocol":"torrent","enable":true,"privacy":"public"}
                ]"""
                else -> error("Unexpected fixture request")
            }
            requests += address.path
            200 to response.toByteArray()
        }
        fun button(tag: String) = LazyComposeActions.activateOnce(rule, hasTestTag(tag))
        fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun enter(tag: String, text: String) {
            rule.onNodeWithTag("chunks.discover").performScrollToNode(hasTestTag(tag))
            rule.onNodeWithTag(tag).performTextInput(text)
        }
        try {
            assertTrue(gate.setEnabled(true))
            rule.setContent {
                ChunksTheme {
                    DiscoverScreen(onBack = {}, onReviewAdd = { error("A Prowlarr connection must not open Add") },
                        storeFactory = { sources }, syncWatch = {}, prowlarrFactory = { ProwlarrClient(it, service) })
                }
            }
            // The asynchronous roster load replaces the lazy list's available sections.
            // Do not scroll the initial Loading list before the verified enabled roster is rendered.
            rule.waitUntil(25_000) {
                rule.onAllNodesWithTag("chunks.discover.enabled").fetchSemanticsNodes()
                    .singleOrNull()?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ToggleableState) ==
                    androidx.compose.ui.state.ToggleableState.On
            }
            rule.onNodeWithTag("chunks.discover.enabled").assertIsOn().assertIsEnabled()
            enter("$PROWLARR_TAG.base", root)
            enter("$PROWLARR_TAG.key", key)
            assertTrue(requests.isEmpty())
            button("$PROWLARR_TAG.check")
            button("$PROWLARR_TAG.indexer.1")
            button("$PROWLARR_TAG.indexer.4")
            button("$PROWLARR_TAG.indexer.7")
            assertEquals(independent, sources.list())
            button("$PROWLARR_TAG.add")
            rule.waitUntil(25_000) { FeedSubscriptionStore(isolated).list().size == 4 }
            val roster = FeedSubscriptionStore(isolated).list()
            assertEquals(independent, roster.filter { it.prowlarrBase == null })
            val saved = roster.filter { it.prowlarrBase == root }
            assertEquals(2, saved.size)
            assertTrue(saved.all { it.prowlarrBase == root && it.apiKey == key })
            assertNull(ProwlarrDisconnectReview.from(direct, roster))
            val beforeWithdrawal = requireNotNull(prefs.getString(FeedSubscriptionStore.K_RECORD, null))
            assertEquals(2, requests.size)
            action("Use a saved Prowlarr sign-in")
            assertEquals(2, requests.size)
            button("$PROWLARR_TAG.saved.${saved.first().id}")
            rule.waitUntil(25_000) { requests.size == 4 }
            assertEquals(roster.map { it.id }, sources.list().map { it.id })

            button("chunks.discover.enabled")
            rule.waitUntil(25_000) { !gate.enabled && !DiscoveryResults.changingEnabled.value }
            val manage = hasText("Manage saved Prowlarr sign-ins") and hasClickAction()
            val heading = manage or (hasText("Hide saved Prowlarr sign-ins") and hasClickAction())
            rule.onNodeWithTag("chunks.discover").performScrollToNode(heading)
            if (rule.onAllNodes(manage).fetchSemanticsNodes().isNotEmpty()) action("Manage saved Prowlarr sign-ins")
            action("Review disconnect for Installed Public · Prowlarr")
            assertEquals(roster, FeedSubscriptionStore(isolated).list())
            action("Disconnect sign-in")
            rule.waitUntil(25_000) {
                FeedSubscriptionStore(isolated).list().filter { it.prowlarrBase == root }.let { group ->
                    group.size == 2 && group.all { it.apiKey == null }
                }
            }
            val expected = independent + saved.map { it.copy(apiKey = null) }
            val retained = FeedSubscriptionStore(isolated).list()
            assertEquals(expected, retained)
            assertTrue(prefs.edit().putString(FeedSubscriptionStore.K_RECORD, beforeWithdrawal).commit())
            val restored = FeedSubscriptionStore(isolated).list()
            assertEquals(expected, restored)
            assertTrue(restored.filter { it.prowlarrBase == root }.all { it.searchUrl("distro") == null })
            assertEquals(unrelated.searchUrl("distro"), restored.single { it.id == unrelated.id }.searchUrl("distro"))
            assertEquals(listOf("/config/api/v1/system/status", "/config/api/v1/indexer").let { it + it }, requests.toList())
        } finally {
            sources.list().forEach { sources.remove(it.id) }
            prefs.edit().clear().commit()
            DiscoveryResults.clear()
            gate.setEnabled(oldDiscovery)
        }
    }
}
