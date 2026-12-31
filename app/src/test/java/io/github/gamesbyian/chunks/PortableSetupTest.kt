package io.github.gamesbyian.chunks

import android.app.Application
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import java.io.File
import org.robolectric.Shadows.shadowOf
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
import io.github.gamesbyian.chunks.model.RemoteBackendKind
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
        val expected = PortableSetup.exportPlan(listOf(raw)).document().toString(2)
        val clipboard = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        rule.setContent {
            ChunksTheme {
                PortableSetupPanel(listOf(raw), true) { _, _ -> error("Copy must never import setup") }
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

    @Test fun choosingOneOfTwoTemplatesAtTheSameAddressOnlyCopiesThatEntry() {
        val first = Entry(RemoteBackendKind.DELUGE, "First", "https://box.example.net/json")
        val second = first.copy(label = "Second")
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        val tag = "chunks.connections.portable_setup"
        rule.setContent { ChunksTheme { PortableSetupPanel(listOf(first, second), true) { _, _ -> error("Unexpected import") } } }
        rule.onNodeWithTag("$tag.export").performClick()
        rule.onNodeWithTag("$tag.include.0").performClick()
        rule.onNodeWithTag("$tag.copy").performClick()
        rule.runOnIdle {
            assertEquals(PortableSetup.exportPlan(listOf(second)).document().toString(2), clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        rule.onNodeWithTag("$tag.include.1").performClick()
        rule.onNodeWithTag("$tag.copy").assertIsNotEnabled()
        rule.onNodeWithTag("$tag.share").assertIsNotEnabled()
        rule.onNodeWithTag("$tag.share_file").assertIsNotEnabled()
    }

    @Test fun separateLoginsCanExportJustTheChosenTemplateWithoutAccountReferences() {
        val entry = Entry(RemoteBackendKind.DELUGE, "Home", "https://box.example.net/json")
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        val tag = "chunks.connections.portable_setup"
        var ids by mutableStateOf(listOf("a".repeat(64), "b".repeat(64)))
        rule.setContent { ChunksTheme {
            PortableSetupPanel(listOf(entry, entry), true, savedIds = ids) { _, _ -> error("No import") }
        } }
        rule.onNodeWithTag("$tag.export").performClick()
        rule.onNodeWithText("Account · bbbbb bbbbb").assertExists()
        rule.onNodeWithTag("$tag.include.0").performClick()
        rule.onNodeWithTag("$tag.copy").performClick()
        rule.runOnIdle {
            assertEquals(PortableSetup.exportPlan(listOf(entry.copy(label = "Home (2)"))).document().toString(2),
                clipboard.primaryClip!!.getItemAt(0).text.toString())
            ids = ids.reversed()
        }
        rule.onNodeWithTag("$tag.copy").assertDoesNotExist()
    }

    @Test fun savedNumberingReservesRealNamesAndKeepsUnicodeIntact() {
        val entry = Entry(RemoteBackendKind.DELUGE, "a".repeat(95) + "🌊", "https://box.example.net/json")
        val reserved = entry.copy(label = "A".repeat(95) + " (1)")
        val plan = PortableSetup.savedExportPlan(listOf(entry, entry, reserved, entry),
            listOf("a", "b", "c", "a").map { it.repeat(64) })
        assertEquals(listOf("a".repeat(95) + " (2)", "a".repeat(95) + " (3)", reserved.label),
            plan.entries.map { it.label })
        assertEquals(1, plan.omitted)
        assertEquals(Parsed.Ok(plan.entries, 0), PortableSetup.parse(plan.document().toString(2)))
    }

    @Test fun shareSetupFileUsesReadOnlyGrantAndExactReviewedJsonBytes() {
        val first = Entry(RemoteBackendKind.DELUGE, "Exclude", "https://other.example.net/json")
        val second = Entry(RemoteBackendKind.ARIA2, "Keep", "https://user:secret@box.example.net/jsonrpc?token=hidden")
        val context = ApplicationProvider.getApplicationContext<Application>()
        val app = shadowOf(context)
        val tag = "chunks.connections.portable_setup"
        rule.setContent { ChunksTheme { PortableSetupPanel(listOf(first, second), true) { _, _ -> error("No import") } } }
        rule.onNodeWithTag("$tag.export").performClick()
        rule.onNodeWithTag("$tag.include.0").performClick()
        assertNull(app.peekNextStartedActivity())
        rule.onNodeWithTag("$tag.share_file").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Opened sharing for the selected setup file. Saving depends on the receiving app.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        val chooser = requireNotNull(app.nextStartedActivity)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("application/json", send.type)
        val uri = requireNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(OwnedDiagnosticExportProvider.authority(context), uri.authority)
        assertEquals(uri, send.clipData?.getItemAt(0)?.uri)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        val text = File(OwnedDiagnosticExportProvider.folder(context), requireNotNull(uri.lastPathSegment)).readText()
        val safe = second.copy(address = "https://box.example.net/jsonrpc")
        assertEquals(PortableSetup.exportPlan(listOf(safe)).document().toString(2), text)
        assertEquals(Parsed.Ok(listOf(safe), 0), PortableSetup.parse(text))
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("hidden"))
        assertFalse(text.contains("Exclude"))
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
        val text = PortableSetup.exportPlan(entries).document().toString(2)
        listOf("password", "username", "alice", "token", "SECRET").forEach { assertFalse(it, text.contains(it)) }
        assertEquals(Parsed.Ok(entries, 0), PortableSetup.parse(text))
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
            {"client":"rtorrent","label":"Ok","address":"https://r.example.com/RPC2"}]}""") as Parsed.Ok
        assertEquals(listOf(Entry(RemoteBackendKind.DELUGE, "Deluge", "https://d.example.com/json"),
            Entry(RemoteBackendKind.DELUGE, "Again", "https://d.example.com/json"),
            Entry(RemoteBackendKind.RTORRENT, "Ok", "https://r.example.com/RPC2")), parsed.entries)
        assertEquals(6, parsed.skipped)
    }

    @Test fun documentReadIsBoundedStrictUtf8AndClosesTheStream() {
        val entries = listOf(Entry(RemoteBackendKind.DELUGE, "Équipe", "https://d.example.com/json"))
        val bytes = PortableSetup.exportPlan(entries).document().toString(2).toByteArray(Charsets.UTF_8)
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
        val exported = PortableSetup.exportPlan(listOf(first, second, secretBearing, invalid, anotherAddress)).document().toString(2)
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
        assertEquals(Parsed.Ok(plan.entries, 0), PortableSetup.parse(PortableSetup.exportPlan(entries).document().toString(2)))
    }

    @Test fun sameAddressWithDifferentLabelCanPrefillButIdenticalTemplateCannot() {
        val first = Entry(RemoteBackendKind.DELUGE, "Account A", "https://d.example.com/json")
        val second = first.copy(label = "Account B")
        var chosen: Entry? = null
        rule.setContent {
            ChunksTheme {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                    .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    PortableSetupPanel(listOf(first), true) { entry, _ -> chosen = entry }
                }
            }
        }
        rule.onNodeWithTag("chunks.connections.portable_setup.import").performClick()
        rule.onNodeWithTag("chunks.connections.portable_setup.text")
            .performTextInput(PortableSetup.exportPlan(listOf(first, second)).document().toString(2))
        rule.onNodeWithTag("chunks.connections.portable_setup.review").performScrollTo().performClick()
        rule.onNodeWithText("Set up Account A…").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Set up Account B…").performScrollTo().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(second, chosen)
    }

    @Test fun anotherAccountAtTheSameAddressGetsAnExplicitUniqueNameAndRetainedTemplate() {
        val saved = Entry(RemoteBackendKind.DELUGE, "Studio", "https://box.example.com/json")
        val other = saved.copy(label = "Office", client = RemoteBackendKind.TRANSMISSION)
        val review = SetupImportReview().apply { templates = Parsed.Ok(listOf(saved, other), 0) }
        val tag = "chunks.connections.portable_setup"
        val chosen = mutableListOf<Entry>()
        rule.setContent {
            ChunksTheme {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                    .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    PortableSetupPanel(listOf(saved), true, review) { entry, _ -> chosen.add(entry) }
                }
            }
        }
        rule.onNodeWithTag("$tag.resume").performClick()
        rule.onNodeWithText("Set up Studio…").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Choose another name for Studio").performScrollTo().performClick()
        for (invalid in listOf("studio", " OFFICE ", " ")) {
            rule.onNodeWithTag("$tag.new_name").performScrollTo().performTextReplacement(invalid)
            rule.onNodeWithText("Set up with new name…").assertIsNotEnabled()
        }
        rule.onNodeWithTag("$tag.new_name").performScrollTo().performTextReplacement(" Second login ")
        rule.runOnIdle { assertTrue(chosen.isEmpty()); assertEquals(saved, review.templates!!.entries.first()) }
        rule.onNodeWithText("Set up with new name…").performScrollTo().assertIsEnabled().performClick()
        val second = saved.copy(label = "Second login")
        rule.runOnIdle {
            assertEquals(listOf(second), chosen)
            assertEquals(listOf(second, other), review.templates!!.entries)
        }
    }

    @Test fun ambiguousVersionOrLabelCannotBecomeARetainedTemplate() {
        for (version in listOf("1.9", "\"1\"", "2,\"version\":1")) {
            assertTrue(PortableSetup.parse("""{"format":"chunks-setup","version":$version,"profiles":[]}""") is Parsed.Refused)
        }
        val parsed = PortableSetup.parse("""{"format":"chunks-setup","version":1,"profiles":[
            {"client":"deluge","label":{"password":"hidden"},"address":"https://box.example.com/json"}]}""")
        assertEquals(Parsed.Ok(emptyList(), 1), parsed)
    }

    @Test fun reviewedListSurvivesLeavingThePanelAndRechecksSavedTemplates() {
        val first = Entry(RemoteBackendKind.DELUGE, "First", "https://box.example.com/json")
        val second = first.copy(label = "Second")
        val tag = "chunks.connections.portable_setup"
        val chosen = mutableListOf<Entry>()
        var open by mutableStateOf(true)
        val review = SetupImportReview()
        rule.setContent {
            ChunksTheme {
                if (open) androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                    .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    PortableSetupPanel(chosen.toList(), true, review) { entry, _ -> chosen += entry; open = false }
                }
            }
        }
        rule.onNodeWithTag("$tag.import").performClick()
        rule.onNodeWithTag("$tag.text").performTextInput(PortableSetup.exportPlan(listOf(first, second)).document().toString(2))
        rule.onNodeWithTag("$tag.review").performScrollTo().performClick()
        rule.onNodeWithTag("$tag.keep").performScrollTo().performClick()
        rule.onNodeWithText("Set up First…").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(first), chosen); open = true }
        rule.onNodeWithTag("$tag.resume").performClick()
        rule.onNodeWithText("Set up First…").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Set up Second…").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(first, second), chosen); open = true }
        rule.onNodeWithTag("$tag.discard").performClick()
        rule.onNodeWithTag("$tag.resume").assertDoesNotExist()
        rule.runOnIdle { assertNull(review.templates) }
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
                    endpoint = endpoint, username = "", secret = io.github.gamesbyian.chunks.SecretDraft(), error = null, loading = false,
                    rememberLogin = true, savedLoginPresent = false, savedProfiles = emptyList(), credentialNotice = null,
                    onRememberLogin = {}, onForgetLogin = {}, onSelectProfile = {},
                    onRenameProfile = { _, _ -> false }, onForgetProfile = {},
                    onLocalZipReview = {}, onInspectSnapshot = {}, onLocalEngine = {},
                    onEndpoint = { endpoint = it; endpointSeen = it }, onUsername = {},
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
        rule.onNodeWithTag("chunks.connections.portable_setup.text").performTextInput(PortableSetup.exportPlan(listOf(
            Entry(RemoteBackendKind.TRANSMISSION, "Box", "https://box.example.com/transmission/rpc"))).document().toString(2))
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("chunks.connections.portable_setup.review"))
        rule.onNodeWithTag("chunks.connections.portable_setup.review").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("chunks.connections.portable_setup.use"))
        rule.onNodeWithTag("chunks.connections.portable_setup.use").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(RemoteBackendKind.TRANSMISSION, kind)
        assertEquals("https://box.example.com/transmission/rpc", endpointSeen)
        assertEquals("Box", nameSeen)
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Transmission RPC URL"))
        rule.onNodeWithText("Transmission RPC URL").assertIsDisplayed()
        assertEquals("nothing connects or signs in by itself", 0, attempts)
    }
}
