package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.gamesbyian.chunks.PortableSetup.Entry
import io.github.gamesbyian.chunks.PortableSetup.Parsed
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class PortableSetupTest {
    @get:Rule val rule = createComposeRule()

    @Test fun copyExportsOnlyTheReviewedSanitizedSetup() {
        val raw = Entry(RemoteBackendKind.DELUGE, "Équipe 雪",
            "https://alice:synthetic-password@box.example.net/json?token=synthetic-token")
        val expected = PortableSetup.export(PortableSetup.exportPlan(listOf(raw)).entries)
        val clipboard = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        rule.setContent {
            ChunksTheme {
                PortableSetupPanel(listOf(raw), true) { error("Copy must never import setup") }
            }
        }
        rule.onNodeWithTag("chunks.connections.portable_setup.export").performClick()
        assertNull(clipboard.primaryClip)
        rule.onNodeWithTag("chunks.connections.portable_setup.copy").performClick()
        rule.runOnIdle {
            val text = clipboard.primaryClip!!.getItemAt(0).text.toString()
            assertEquals(expected, text)
            assertFalse(text.contains("synthetic-"))
            assertTrue(clipboard.primaryClipDescription!!.extras!!
                .getBoolean("android.content.extra.IS_SENSITIVE"))
        }
    }

    @Test fun addressesKeepOnlyTheHttpsOriginAndPath() {
        assertEquals("https://seed.example.net:8443/rutorrent/plugins/httprpc/action.php",
            PortableSetup.address("https://alice:pw@Seed.Example.NET:8443/rutorrent/plugins/httprpc/action.php?token=SECRET#x"))
        assertNull("plain HTTP is never exported", PortableSetup.address("http://seed.example.net/RPC2"))
        assertNull(PortableSetup.address("not a url"))
    }

    @Test fun exportCarriesNoSecretAndRoundTrips() {
        val entries = listOf(Entry(RemoteBackendKind.RTORRENT, "Seedbox", "https://seed.example.net/RPC2"),
            Entry(RemoteBackendKind.QBITTORRENT, "Home qB", "https://nas.example.org:8080/"))
        val text = PortableSetup.export(entries)
        listOf("password", "username", "alice", "token", "SECRET").forEach { assertFalse(it, text.contains(it)) }
        assertEquals(Parsed.Ok(entries, 0), PortableSetup.parse(text))
    }

    @Test fun appearanceOnlySetupReviewsThenRestoresLayoutAndPreservesExactTargetScope() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val other = EnvironmentId("a".repeat(64))
        val original = UnifiedTransferQuery(scope = EnvironmentViewScope.Only(setOf(other)),
            filter = UnifiedTransferFilter.STOPPED, sortKey = UnifiedSortKey.PEERS)
        assertTrue(CombinedViewPreferences(context).save(original))
        val colours = EnvironmentColourStore(context)
        assertTrue(colours.choose(other, EnvironmentHue.CYAN))
        val desired = PortableSetupAppearance(false, EnvironmentHue.PURPLE, UnifiedTransferQuery(
            sortKey = UnifiedSortKey.SIZE, groupByStatus = true,
            rowPresentation = TransferRowPresentation(textOnly = true, fields = setOf(TransferRowField.SIZE_BYTES),
                density = TransferRowDensity.COMPACT)))
        val document = PortableSetup.export(emptyList(), desired)
        assertFalse(document.contains(other.value))
        assertEquals(Parsed.Ok(emptyList(), 0, desired), PortableSetup.parse(document))
        rule.setContent {
            ChunksTheme {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(
                    androidx.compose.foundation.rememberScrollState())) {
                    PortableSetupPanel(emptyList(), true) { error("Appearance cannot open a connection") }
                }
            }
        }
        rule.onNodeWithTag("chunks.connections.portable_setup.import").performClick()
        rule.onNodeWithTag("chunks.connections.portable_setup.text").performScrollTo().performTextInput(document)
        rule.onNodeWithTag("chunks.connections.portable_setup.review").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("chunks.connections.portable_setup.apply_appearance").fetchSemanticsNodes().size == 1
        }
        assertEquals(original, CombinedViewPreferences(context).load())
        assertTrue(colours.showEnvironmentColours())
        rule.onNodeWithTag("chunks.connections.portable_setup.apply_appearance").performScrollTo().performClick()
        rule.waitUntil(5_000) { PortableSetupAppearancePort(context).snapshot() == desired }
        val imported = CombinedViewPreferences(context).load()
        assertEquals(original.scope, imported.scope)
        assertEquals(original.filter, imported.filter)
        assertEquals(EnvironmentHue.CYAN, colours.load().chosen[other])
        assertEquals(EnvironmentHue.PURPLE, colours.load().chosen[EnvironmentSnapshots.LOCAL])
    }

    @Test fun typedAppearanceRejectsInventedScopeAndHoldsOnlyTheChangedFieldGroup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val port = PortableSetupAppearancePort(context)
        val original = port.snapshot()
        val desired = original.copy(deviceColour = EnvironmentHue.PURPLE,
            transferLayout = original.transferLayout.copy(sortKey = UnifiedSortKey.SIZE))
        val remote = EnvironmentId("b".repeat(64))
        val forbiddenLayout = CombinedViewPreferences.encode(desired.transferLayout.copy(scope = EnvironmentViewScope.Only(setOf(remote))))
        val forged = org.json.JSONObject(PortableSetup.export(emptyList(), desired)).apply {
            getJSONObject("appearance").put("transferLayout", forbiddenLayout)
        }.toString()
        assertTrue(PortableSetup.parse(forged) is Parsed.Refused)
        val colours = EnvironmentColourStore(context)
        assertTrue(colours.choose(EnvironmentSnapshots.LOCAL, EnvironmentHue.BLUE))
        val outcome = port.apply(original, desired)
        assertEquals(PortableSetupAppearancePort.ApplyResult(coloursConfirmed = false, layoutConfirmed = true), outcome)
        assertEquals(EnvironmentHue.BLUE, colours.load().chosen[EnvironmentSnapshots.LOCAL])
        assertEquals(desired.transferLayout, port.snapshot().transferLayout)
    }

    @Test fun selectedNotificationTemplatesRoundTripAsInactiveWithoutLabelsOrHandoffs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val existing = LocalCompletionWatches.Rule("Private label", requireWifi = true,
            offerAndroidApp = true, offerWebhook = true, offerPlexScan = true)
        val arrival = LocalCompletionWatches.Rule("Private error label", requireCharging = true,
            minimumBatteryPercent = 30, event = LocalCompletionWatches.Event.NATIVE_FAILURE)
        assertTrue(LocalCompletionNotices.saveTemplate(context, existing))
        val safeRules = listOf(PortableSetupRuleTemplate.from(existing), PortableSetupRuleTemplate.from(arrival))
        val document = PortableSetup.export(emptyList(), rules = safeRules)
        assertEquals(Parsed.Ok(emptyList(), 0, rules = safeRules), PortableSetup.parse(document))
        listOf("Private", "offerAndroidApp", "webhook", "plexScan", "profileId", "enabled").forEach {
            assertFalse(document.contains(it))
        }
        for ((field, value) in listOf("enabled" to true, "scope" to "private", "webhook" to "https://example.com")) {
            val forged = org.json.JSONObject(document).apply {
                getJSONArray("notificationTemplates").getJSONObject(0).put(field, value)
            }.toString()
            assertTrue(PortableSetup.parse(forged) is Parsed.Refused)
        }
        rule.setContent {
            ChunksTheme {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(
                    androidx.compose.foundation.rememberScrollState())) {
                    PortableSetupPanel(emptyList(), true) { error("Notification templates cannot open a connection") }
                }
            }
        }
        val prefix = "chunks.connections.portable_setup"
        rule.onNodeWithTag("$prefix.import").performScrollTo().performClick()
        rule.onNodeWithTag("$prefix.text").performScrollTo().performTextInput(document)
        rule.onNodeWithTag("$prefix.review").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("$prefix.apply_rules").fetchSemanticsNodes().size == 1 }
        assertEquals(listOf(existing), LocalCompletionHistoryStore(context).templates().map { it.rule })
        assertTrue(LocalCompletionNotices.watches.centre.value.isEmpty())
        rule.onNodeWithTag("$prefix.apply_rules").performScrollTo().performClick()
        rule.waitUntil(5_000) { LocalCompletionHistoryStore(context).templates().size == 3 }
        assertEquals(listOf(existing) + safeRules.map { it.disabledTemplate() },
            LocalCompletionHistoryStore(context).templates().map { it.rule })
        assertTrue(LocalCompletionNotices.watches.centre.value.isEmpty())
    }

    @Test fun importRefusesForeignOrNewerDocumentsAndSkipsUnsafeEntries() {
        assertTrue(PortableSetup.parse("hello") is Parsed.Refused)
        assertTrue(PortableSetup.parse("""{"format":"other","version":1,"profiles":[]}""") is Parsed.Refused)
        assertTrue(PortableSetup.parse("""{"format":"chunks-setup","version":2,"profiles":[]}""") is Parsed.Refused)
        assertTrue(PortableSetup.parse("x".repeat(PortableSetup.MAX_TEXT + 1)) is Parsed.Refused)
        val parsed = PortableSetup.parse("""{"format":"chunks-setup","version":1,"profiles":[
            {"client":"deluge","label":"Deluge","address":"https://d.example.com/json"},
            {"client":"deluge","label":"Again","address":"https://d.example.com/json"},
            {"client":"deluge","label":"Again","address":"https://d.example.com/json"},
            {"client":"rtorrent","label":"Creds","address":"https://u:p@r.example.com/RPC2"},
            {"client":"rtorrent","label":"Query","address":"https://r.example.com/RPC2?key=1"},
            {"client":"rtorrent","label":"Plain","address":"http://r.example.com/RPC2"},
            {"client":"utorrent","label":"Unknown","address":"https://u.example.com/"},
            {"client":"rtorrent","label":"","address":"https://r.example.com/RPC2"},
            {"client":"rtorrent","label":"Ok","address":"https://r.example.com/RPC2","password":"ignored"}]}""") as Parsed.Ok
        assertEquals(listOf(Entry(RemoteBackendKind.DELUGE, "Deluge", "https://d.example.com/json"),
            Entry(RemoteBackendKind.DELUGE, "Again", "https://d.example.com/json"),
            Entry(RemoteBackendKind.RTORRENT, "Ok", "https://r.example.com/RPC2")), parsed.entries)
        assertEquals(6, parsed.skipped)
    }

    @Test fun documentReadIsBoundedStrictUtf8AndClosesTheStream() {
        val entries = listOf(Entry(RemoteBackendKind.DELUGE, "Équipe", "https://d.example.com/json"))
        val bytes = PortableSetup.export(entries).toByteArray(Charsets.UTF_8)
        var closed = false
        val stream = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(3, len))
            override fun close() { closed = true; super.close() }
        }
        assertEquals(Parsed.Ok(entries, 0), PortableSetup.readStream(stream))
        assertTrue(closed)
        assertTrue(PortableSetup.readStream(byteArrayOf(0xc3.toByte(), 0x28).inputStream()) is Parsed.Refused)
        assertTrue(PortableSetup.readStream(ByteArray(PortableSetup.MAX_TEXT * 4 + 1).inputStream()) is Parsed.Refused)
        assertTrue(PortableSetup.readStream((" ".repeat(PortableSetup.MAX_TEXT + 1)).byteInputStream()) is Parsed.Refused)
        val stalled = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertTrue(PortableSetup.readStream(stalled) is Parsed.Refused)
        org.junit.Assert.assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            PortableSetup.readStream(bytes.inputStream()) { true }
        }
    }

    @Test fun sameAddressTemplatesRemainSeparateAndPreviewMatchesExport() {
        val first = Entry(RemoteBackendKind.DELUGE, "Account A", "https://d.example.com/json")
        val second = first.copy(label = "Account B")
        val anotherAddress = first.copy(address = "https://other.example.com/json")
        val secretBearing = second.copy(address = "https://user:SECRET@d.example.com/json?token=SECRET#hidden")
        val invalid = first.copy(address = "http://d.example.com/json")
        val plan = PortableSetup.exportPlan(listOf(first, second, secretBearing, invalid, anotherAddress))
        assertEquals(listOf(first, second, anotherAddress), plan.entries)
        assertEquals(2, plan.omitted)
        val exported = PortableSetup.export(listOf(first, second, secretBearing, invalid, anotherAddress))
        assertFalse(exported.contains("SECRET"))
        assertEquals(Parsed.Ok(plan.entries, 0), PortableSetup.parse(exported))
        assertEquals(PortableSetup.TemplateConflict.IDENTICAL_TEMPLATE, PortableSetup.conflict(first, listOf(first)))
        assertEquals(PortableSetup.TemplateConflict.SAME_ADDRESS, PortableSetup.conflict(second, listOf(first)))
        assertEquals(PortableSetup.TemplateConflict.SAME_NAME, PortableSetup.conflict(anotherAddress, listOf(first)))
        assertEquals(PortableSetup.TemplateConflict.NONE, PortableSetup.conflict(
            anotherAddress.copy(label = "New"), listOf(first)))
        assertFalse(first.toString().contains("d.example.com"))
    }

    @Test fun exportPreviewReportsTheActualBoundedRoster() {
        val entries = (1..30).map {
            Entry(RemoteBackendKind.QBITTORRENT, "Account $it", "https://nas.example.org/")
        }
        val plan = PortableSetup.exportPlan(entries)
        assertEquals(24, plan.entries.size)
        assertEquals(6, plan.omitted)
        assertEquals(Parsed.Ok(plan.entries, 0), PortableSetup.parse(PortableSetup.export(entries)))
    }

    @Test fun sameAddressWithDifferentLabelCanPrefillButIdenticalTemplateCannot() {
        val first = Entry(RemoteBackendKind.DELUGE, "Account A", "https://d.example.com/json")
        val second = first.copy(label = "Account B")
        var chosen: Entry? = null
        rule.setContent {
            ChunksTheme {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                    .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    PortableSetupPanel(listOf(first), true) { chosen = it }
                }
            }
        }
        rule.onNodeWithTag("chunks.connections.portable_setup.import").performClick()
        rule.onNodeWithTag("chunks.connections.portable_setup.text")
            .performTextInput(PortableSetup.export(listOf(first, second)))
        rule.onNodeWithTag("chunks.connections.portable_setup.review").performScrollTo().performClick()
        rule.onNodeWithText("Set up Account A…").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Set up Account B…").performScrollTo().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(second, chosen)
    }

    @Test fun importingOnlyPrefillsTheConnectionFormAndNeverConnects() {
        var attempts = 0
        var kind = RemoteBackendKind.RTORRENT
        var endpointSeen = ""
        var nameSeen = ""
        rule.setContent {
            var chosen by remember { mutableStateOf(RemoteBackendKind.RTORRENT) }
            var endpoint by remember { mutableStateOf("") }
            var name by remember { mutableStateOf("") }
            ChunksTheme {
                ConnectionScreen(
                    endpoint = endpoint, username = "", password = "", error = null, loading = false,
                    rememberLogin = true, savedLoginPresent = false, savedProfiles = emptyList(), credentialNotice = null,
                    onRememberLogin = {}, onForgetLogin = {}, onSelectProfile = {},
                    onRenameProfile = { _, _ -> false }, onForgetProfile = {},
                    onLocalZipReview = {}, onInspectSnapshot = {}, onLocalEngine = {},
                    onEndpoint = { endpoint = it; endpointSeen = it }, onUsername = {}, onPassword = {},
                    onConnect = { attempts++ },
                    connectionName = name, onConnectionName = { name = it; nameSeen = it },
                    onAddConnection = { chosen = RemoteBackendKind.RTORRENT; endpoint = ""; name = "" },
                    enableAdditionalProtocols = true, chosenBackend = chosen,
                    onChosenBackend = { chosen = it; kind = it },
                    onConnectReadOnlyBackend = { attempts++ })
            }
        }
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("More offline tools"))
        rule.onNodeWithText("More offline tools").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("chunks.connections.portable_setup.import"))
        rule.onNodeWithTag("chunks.connections.portable_setup.export").assertIsNotEnabled()
        rule.onNodeWithTag("chunks.connections.portable_setup.import").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("chunks.connections.portable_setup.text"))
        rule.onNodeWithTag("chunks.connections.portable_setup.text").performTextInput(PortableSetup.export(listOf(
            Entry(RemoteBackendKind.TRANSMISSION, "Box", "https://box.example.com/transmission/rpc"))))
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("chunks.connections.portable_setup.review"))
        rule.onNodeWithTag("chunks.connections.portable_setup.review").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("chunks.connections.portable_setup.use"))
        rule.onNodeWithTag("chunks.connections.portable_setup.use").performClick()
        rule.waitForIdle()
        assertEquals(RemoteBackendKind.TRANSMISSION, kind)
        assertEquals("https://box.example.com/transmission/rpc", endpointSeen)
        assertEquals("Box", nameSeen)
        rule.onNodeWithText("Transmission RPC URL").assertExists()
        assertEquals("nothing connects or signs in by itself", 0, attempts)
    }
}
