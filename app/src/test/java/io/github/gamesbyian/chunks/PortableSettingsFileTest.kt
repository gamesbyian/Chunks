package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.routing.RoutingCondition
import io.github.gamesbyian.chunks.rpc.ClientRoute
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O087/O098: one file for preferences, clients and rules; reading it changes nothing, and client choices are the person's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h5000dp")
class PortableSettingsFileTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val local = EnvironmentSnapshots.LOCAL.value
    private val studio = "a".repeat(64)
    private val attic = "b".repeat(64)
    private val gone = "c".repeat(64)
    private val clients = listOf(SavedClientName(studio, RemoteBackendKind.DELUGE, "Studio", "https://studio.example/deluge"),
        SavedClientName(attic, RemoteBackendKind.TRANSMISSION, "Attic", null))
    private val targets = listOf(SmartRoutingTargetChoice(local, "This device"), SmartRoutingTargetChoice(studio, "Studio"),
        SmartRoutingTargetChoice(attic, "Attic"))

    private fun route(id: String, priority: Int, target: String, kind: SmartRoutingPreview.Kind? = SmartRoutingPreview.Kind.MUSIC) =
        SmartRoutingPreview.Rule(id, priority, kind, 80, target, listOf(RoutingCondition.TrackerHost("tracker.example")))

    private val seeding = SeedingRule("rule", "Private ones", true, setOf("tracker.example"),
        policy = SeedingPolicy(ratioGoal = java.math.BigDecimal("2")), environments = setOf(studio))

    private fun file(routing: List<SmartRoutingPreview.Rule>) = requireNotNull(PortableSettingsFile.export(
        mapOf(DevicePreferences.all.first().let { it.id to it.default }), clients, listOf(seeding), routing, clients))

    @Test fun everyPartSurvivesInOrderAndNamesNoAccount() {
        val export = file(listOf(route("low", 1, local), route("high", 9, studio), route("other", 5, attic), route("lost", 7, gone)))
        assertFalse(listOf(studio, attic, gone).any { it in export.text })
        assertEquals(listOf("${DevicePreferences.all.size - 1} preferences that could not be read were left out.",
            "1 clients without a portable HTTPS address were left out.",
            "1 routing rules for a client that is no longer saved were left out."), export.notes)
        val read = requireNotNull(PortableSettingsFile.parse(export.text))
        assertEquals(0, read.unknownParts)
        assertEquals("https://studio.example/deluge", read.setup?.entries?.single()?.address)
        assertTrue(read.seeding.single().matches(seeding))
        assertEquals(listOf("Studio", "Attic", null), read.routes.map { it.target.name })
        assertEquals(route("high", 9, studio).conditions, read.routes.first().conditions)
        assertTrue(PortableDevicePreferences.parse(requireNotNull(read.preferences)) is PortableDevicePreferences.Parsed.Ok)
    }

    @Test fun aDamagedPartRefusesTheWholeFileAndANewerPartIsOnlyCounted() {
        val text = file(listOf(route("a", 1, local))).text
        val damaged = listOf(text.replace("\"version\": 1", "\"version\": 2"), text.replace("MUSIC", "OPERA"),
            text.replace("\"minimumConfidence\": 80", "\"minimumConfidence\": 101"), text.replace("chunks-seeding-rules-v1", "other"),
            text.dropLast(3), "", "[]")
        damaged.forEach { assertTrue(it != text); assertNull(PortableSettingsFile.parse(it)) }
        assertEquals(1, PortableSettingsFile.parse(text.replace("\"parts\": {", "\"parts\": {\"later\": 1,"))?.unknownParts)
        assertNull(PortableSettingsFile.readText(byteArrayOf(0x7b, 0xC3.toByte(), 0x28).inputStream()))
        assertNull(PortableSettingsFile.readText(ByteArray(PortableSettingsFile.MAX_CHARS * 4 + 1) { 32 }.inputStream()))
    }

    @Test fun aSettingsDocumentThatStopsMakingProgressIsClosedAndRefused() {
        var closed = false
        var reads = 0
        val stalled = object : java.io.InputStream() {
            override fun read(): Int = error("Use bounded chunks")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                reads++
                check(reads <= 17)
                return 0
            }
            override fun close() { closed = true }
        }
        assertNull(PortableSettingsFile.readText(stalled))
        assertEquals(17, reads)
        assertTrue(closed)
        assertNull(PortableSettingsFile.readText("a".repeat(PortableSettingsFile.MAX_CHARS + 1).byteInputStream()))
    }

    @Test fun importedRoutesRankLastAreNotRepeatedAndNeedAClient() {
        val routes = requireNotNull(PortableSettingsFile.parse(file(listOf(route("x", 9, studio), route("y", 5, attic), route("z", 1, local))).text)).routes
        val saved = listOf(route("mine", 3, local, SmartRoutingPreview.Kind.TV), route("same", 7, studio))
        val chosen = mapOf(routes[0].target to studio, routes[2].target to local)
        val merged = PortableSettingsFile.merged(saved, routes, chosen)
        assertEquals(listOf("same", "mine"), merged.take(2).map { it.id })
        assertEquals(listOf(local), merged.drop(2).map { it.targetEnvironmentId })
        assertEquals(listOf(3, 2, 1), merged.map { it.priority })
        assertEquals(merged.map { it.id }, PortableSettingsFile.merged(merged, routes, chosen).map { it.id })
    }

    @Test fun twoClientsWithOneNameAreNotChosenForThePerson() {
        val target = PortableSettingsFile.Target(RemoteBackendKind.DELUGE, "studio")
        assertEquals(studio, PortableSettingsFile.suggested(target, PortableClients(clients, targets, null)))
        assertNull(PortableSettingsFile.suggested(target, PortableClients(clients + clients[0].copy(id = gone), targets, null)))
        assertNull(PortableSettingsFile.suggested(target.copy(client = RemoteBackendKind.QBITTORRENT), PortableClients(clients, targets, null)))
    }

    @Test fun theFileIsReviewedPartByPart() {
        val text = file(listOf(route("a", 9, studio), route("b", 5, attic))).text
        val setup = SetupImportReview()
        rule.setContent { ChunksTheme { CompositionLocalProvider(LocalPortableClients provides
            PortableClients(listOf(clients[0]), targets, setup)) {
            Column(Modifier.verticalScroll(rememberScrollState())) { PortableSettingsFilePanel() }
        } } }
        fun press(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        fun wait(label: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        press("Import a settings file")
        rule.onNodeWithText("Or paste a settings file").performTextReplacement(text)
        press("Read settings")
        wait("Compare with this device")
        assertTrue(SeedingRuleStore(context).load().rules.isEmpty())
        assertNull("reading the file starts no setup", setup.templates)
        press("Set these up in Connections")
        assertEquals("Studio", setup.templates?.entries?.single()?.label)
        press("Add seeding rules, applying to no client")
        wait("Added 1 rules that apply to no client yet. Edit each one in Smart Seeding to choose clients.")
        assertTrue(SeedingRuleStore(context).load().rules.single().environments.isEmpty())
        // Studio matches a saved client; Attic does not exist here, so its rule waits for a choice.
        press("Add 1 of 2 routing rules")
        wait("Added 1 routing rules.")
        val policy = (SmartRoutingPolicyStore(context).read() as SmartRoutingPolicyStore.Read.Ready).policy
        assertEquals(listOf(studio), policy.rules.map { it.targetEnvironmentId })
        assertFalse("importing never turns routing on", policy.enabled)
        press("Compare with this device")
        wait("No differences. 1 settings are the same.")
    }

    @Test fun downloadTemplatesMoveWithoutSelectionsAndAreAddedOnce() {
        val plain = LocalCompletionWatches.Rule(LocalCompletionWatches.Rule.SUGGESTED_NAME, requireCharging = true)
        val bound = LocalCompletionWatches.Rule(LocalCompletionWatches.Rule.SUGGESTED_NAME, requireWifi = true)
        val export = requireNotNull(PortableSettingsFile.export(null, null, null, null, emptyList(), templates = listOf(
            LocalCompletionTemplates.Template(java.util.UUID.randomUUID(), plain),
            LocalCompletionTemplates.Template(java.util.UUID.randomUUID(), bound, "d".repeat(64)))))
        assertEquals(listOf("1 download templates limited to one file selection were left out."), export.notes)
        assertEquals(listOf(plain), PortableSettingsFile.parse(export.text)?.templates)
        assertFalse("d".repeat(64) in export.text)
        rule.setContent { ChunksTheme { CompositionLocalProvider(LocalPortableClients provides PortableClients(emptyList(), targets, null)) {
            Column(Modifier.verticalScroll(rememberScrollState())) { PortableSettingsFilePanel() }
        } } }
        fun press(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        fun wait(label: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        press("Import a settings file")
        rule.onNodeWithText("Or paste a settings file").performTextReplacement(export.text)
        press("Read settings")
        wait("Add download templates")
        assertEquals(emptyList<LocalCompletionTemplates.Template>(), LocalCompletionTemplates.read(context))
        press("Add download templates")
        wait("Added 1 download templates.")
        assertEquals(listOf(plain), LocalCompletionTemplates.read(context)?.map { it.rule })
    }

    @Test fun exportShowsOnlyTheChosenParts() {
        rule.setContent { ChunksTheme { CompositionLocalProvider(LocalPortableClients provides PortableClients(clients, targets, null)) {
            Column(Modifier.verticalScroll(rememberScrollState())) { PortableSettingsFilePanel() }
        } } }
        rule.onNodeWithText("Export a settings file").performClick()
        for (part in listOf("PREFERENCES", "SEEDING", "ROUTING")) rule.onNodeWithTag("$SETTINGS_FILE_TAG.$part").performClick()
        rule.onNodeWithText("Review settings file").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Share settings file").fetchSemanticsNodes().isNotEmpty() }
        val shown = rule.onNodeWithTag("$SETTINGS_FILE_TAG.text").fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
        assertEquals(1, PortableSettingsFile.parse(shown)?.setup?.entries?.size)
        assertNull(PortableSettingsFile.parse(shown)?.preferences)
    }

    @Test fun proxiesMoveAsAddressesAndOnlyTheChosenOnesAreSaved() {
        WebTraffic.initialize(context)
        val store = ClientProxyStore.shared(context)
        val server = "https://studio.example:443"
        val feeds = "socks5://127.0.0.1:1080\nfeeds.example.org=93.184.216.34"
        assertTrue(WebTraffic.DISCOVERY.save("", feeds))
        assertTrue(store.save(server, requireNotNull(ClientRoute.parse("http://proxy.example:8080"))))
        val saved = PortableProxies.read(context)
        assertEquals(2, saved.entries.size)
        val text = requireNotNull(PortableSettingsFile.export(null, null, null, null, emptyList(), saved)).text
        val read = requireNotNull(PortableSettingsFile.parse(text))
        assertEquals(saved.entries, read.proxies)
        for (bad in listOf("proxy.example:8080" to "user:pass@proxy.example:8080", "DISCOVERY" to "OTHER",
            "example:443" to "example", "93.184.216.34" to "nowhere"))
            text.replace(bad.first, bad.second).let { assertTrue(it != text); assertNull(PortableSettingsFile.parse(it)) }

        // The other device uses its own proxy for feeds and none for the server.
        assertTrue(WebTraffic.DISCOVERY.save(feeds, "127.0.0.1:8080\nfeeds.example.org=93.184.216.34"))
        assertTrue(store.remove(server))
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { ProxyPart(read.proxies) } } }
        fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        rule.waitUntil(10_000) { shown("Here: no proxy") }
        assertEquals("reading changes nothing", io.github.gamesbyian.chunks.rpc.ClientRouteLookup.None, store.lookup(server))
        rule.onNodeWithText("studio.example:443", substring = true).performScrollTo().performClick()
        rule.onNodeWithText("Use 1 chosen proxies").performScrollTo().performClick()
        rule.waitUntil(10_000) { shown("1 of 1 proxies saved.") }
        assertEquals("http://proxy.example:8080", PortableProxies.current(context, read.proxies.single { it.server == server }))
        assertTrue("an unchosen proxy stays as it was", WebTraffic.DISCOVERY.raw().startsWith("127.0.0.1:8080"))
        // A setting that changed since it was compared is not overwritten.
        assertFalse(PortableProxies.apply(context, read.proxies.single { it.traffic == WebTraffic.DISCOVERY }, "").saved)
        assertTrue(WebTraffic.DISCOVERY.save(WebTraffic.DISCOVERY.raw(), ""))
        assertTrue(store.remove(server))
    }

    @Test fun thePeerProxyMovesWithoutItsSignInAndKeepsItsOwnChecks() {
        val journal = LocalPeerProxyStore(context)
        val proxy = io.github.gamesbyian.chunks.engine.LocalPeerProxy("2001:db8::7", 1080,
            carries = io.github.gamesbyian.chunks.engine.LocalPeerProxy.Carries.PEERS)
        val entry = PortableProxies.Entry(null, null, "socks5://[2001:db8::7]:1080#peers")
        assertEquals(entry.text, PortableProxies.peerText(io.github.gamesbyian.chunks.engine.LocalPeerProxy(proxy.host, proxy.port,
            "someone", "secret", proxy.kind, proxy.carries)))
        assertTrue(journal.write(proxy))
        val saved = PortableProxies.read(context)
        assertEquals(listOf(entry), saved.entries)
        val text = requireNotNull(PortableSettingsFile.export(null, null, null, null, emptyList(), saved)).text
        val parsed = requireNotNull(PortableSettingsFile.parse(text))
        assertEquals(listOf(entry), parsed.proxies)
        assertEquals(0, parsed.unknownParts)
        for (bad in listOf("socks5" to "socks4", ":1080" to ":70000", "#peers" to "#all", "[2001" to "me:pw@[2001"))
            text.replace(bad.first, bad.second).let { assertTrue(it != text); assertNull(PortableSettingsFile.parse(it)) }
        assertEquals("already here", entry.text, PortableProxies.current(context, entry))
        assertTrue(journal.write(null))
        assertFalse("compared with another value", PortableProxies.apply(context, entry, entry.text).saved)
        assertNull(journal.read())
        // DHT cannot go through a proxy: the setting's own rule decides, and says why.
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { ProxyPart(parsed.proxies) } } }
        fun shown(words: String) = rule.onAllNodesWithText(words, substring = true).fetchSemanticsNodes().isNotEmpty()
        rule.waitUntil(10_000) { shown("Here: no proxy") }
        assertTrue(LocalEngineHolder.setDhtPreferred(context, true))
        assertTrue(PortableProxies.apply(context, entry, "").detail.contains("Turn off DHT first"))
        assertTrue(LocalEngineHolder.setDhtPreferred(context, false))
        rule.onNodeWithText("SOCKS5 proxy [2001:db8::7]:1080 · Peers only; trackers directly", substring = true).performScrollTo().performClick()
        rule.onNodeWithText("Use 1 chosen proxies").performScrollTo().performClick()
        rule.waitUntil(10_000) { shown("1 of 1 proxies saved.") }
        assertEquals(SavedPeerProxy.Usable(proxy), journal.read())
        assertTrue(shown("Trackers are reached directly"))
        assertTrue(journal.write(null))
    }
}
