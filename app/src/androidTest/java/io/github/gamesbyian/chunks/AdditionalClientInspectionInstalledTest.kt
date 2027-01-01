package io.github.gamesbyian.chunks

import android.content.ClipDescription
import android.content.ClipboardManager
import android.util.Base64
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdditionalClientInspectionInstalledTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun inspectsBitCometXmlWithoutSavingOrGrantingCommands() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksBitCometInspection") == "authorized")
        val secret = Base64.decode(requireNotNull(args.getString("chunksBitCometTokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val expected = "7aa64ee4b0c98ae3d63e8f36090c362bd746de8b"
        val profiles = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext)
        val before = profiles.list().map { it.id }
        rule.awaitFooter()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_CONNECTIONS).performClick()
        rule.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasTestTag(ConnectionTool.OTHER_CLIENTS.tag))
        rule.onNodeWithTag(ConnectionTool.OTHER_CLIENTS.tag).performClick()
        rule.onNodeWithText("Inspect an additional client").performClick()
        rule.onNodeWithText("BitComet").performScrollTo().performClick()
        LazyComposeActions.replaceText(rule, hasText("HTTPS WebUI root"), "http://127.0.0.1:19098")
        LazyComposeActions.replaceText(rule, hasText("WebUI username"), "chunks-fixture")
        LazyComposeActions.replaceText(rule, hasText("WebUI password"), secret)
        LazyComposeActions.activateOnce(rule, hasText("Read inventory") and hasClickAction())
        await("Reported v1 hash $expected")
        rule.onNodeWithText("BitComet WebUI · XML inventory · Version not reported").assertExists()
        rule.onNodeWithText("Reported running").assertExists()
        rule.onNodeWithText("16384 bytes").assertExists()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_START_STOP).assertDoesNotExist()
        copyReportedHash("Copy reported hash for chunks-proof.bin", expected)
        rule.onNodeWithText("Close inspection").performClick()
        rule.onNodeWithText("Reported v1 hash $expected").assertDoesNotExist()
        assertEquals(before, profiles.list().map { it.id })
    }

    @Test fun connectsToTheDisposableBiglyBtInventoryAndCopiesOnlyItsReportedHash() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksBiglyBtInspection") == "authorized")
        val expectedHash = requireNotNull(args.getString("chunksBiglyBtExpectedHash"))
        require(expectedHash.matches(Regex("[0-9A-F]{40}")))
        val secret = Base64.decode(requireNotNull(args.getString("chunksBiglyBtTokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val profiles = RememberedRemoteProtocolProfiles(context)
        val before = profiles.list().map { it.id }

        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS) and hasClickAction())
        LazyComposeActions.activateOnce(rule, hasTestTag(ConnectionTool.OTHER_CLIENTS.tag) and hasClickAction())
        LazyComposeActions.activateOnce(rule, hasText("Inspect an additional client") and hasClickAction())
        rule.onNodeWithText("BiglyBT").performScrollTo().performClick()
        LazyComposeActions.replaceText(rule, hasText("HTTPS RPC address"), "http://127.0.0.1:19096/transmission/rpc")
        LazyComposeActions.replaceText(rule, hasText("WebUI username"), "chunks-fixture")
        LazyComposeActions.replaceText(rule, hasText("WebUI password"), "unauthorized-fixture-password")
        LazyComposeActions.activateOnce(rule, hasText("Read inventory") and hasClickAction())
        await("Could not confirm this client. Check the HTTPS address, credentials and supported version.")
        rule.onNodeWithText("Reported WebUI hash $expectedHash").assertDoesNotExist()

        LazyComposeActions.replaceText(rule, hasText("WebUI password"), secret)
        LazyComposeActions.activateOnce(rule, hasText("Read inventory") and hasClickAction())
        await("Reported WebUI hash $expectedHash")
        rule.onNodeWithText("BiglyBT 4.2.0.0 · XMWebUI 1.3.3").assertExists()
        rule.onNodeWithText("3 BitTorrent jobs").assertExists()
        rule.onNodeWithText("Reported WebUI hash " + "E".repeat(40)).assertExists()
        copyReportedHash("Copy reported hash for Witness-0.bin", expectedHash)
        reviewSelectedJob("Witness-0.bin", "BiglyBT", totalBytes = 25_600, totalPieces = 2)
        rule.onNodeWithText("Close inspection").performClick()
        rule.onNodeWithText("Reported WebUI hash $expectedHash").assertDoesNotExist()
        assertEquals(before, profiles.list().map { it.id })
    }

    @Test fun connectsToTheDisposableAria2InventoryAndCopiesOnlyItsReportedHash() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksAria2Inspection") == "authorized")
        val expectedHash = requireNotNull(args.getString("chunksAria2ExpectedHash"))
        require(expectedHash.matches(Regex("[0-9a-f]{40}")))
        val secret = Base64.decode(requireNotNull(args.getString("chunksAria2TokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val profiles = RememberedRemoteProtocolProfiles(context)
        val before = profiles.list().map { it.id }

        rule.awaitFooter()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_CONNECTIONS).performClick()
        rule.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasTestTag(ConnectionTool.OTHER_CLIENTS.tag))
        rule.onNodeWithTag(ConnectionTool.OTHER_CLIENTS.tag).performClick()
        rule.onNodeWithText("Inspect an additional client").performClick()
        rule.onNodeWithText("aria2").performScrollTo().performClick()
        rule.onNodeWithText("HTTPS RPC address").performScrollTo().performTextInput("http://127.0.0.1:19092/jsonrpc")
        rule.onNodeWithText("RPC secret token").performScrollTo().performTextInput("unauthorized-fixture-token")
        rule.onNodeWithText("Read inventory").performClick()
        await("Could not confirm this client. Check the HTTPS address, credentials and supported version.")
        rule.onNodeWithText("Reported BitTorrent info hash $expectedHash").assertDoesNotExist()

        rule.onNodeWithText("RPC secret token").performScrollTo().performTextInput(secret)
        rule.onNodeWithText("Read inventory").performClick()
        await("Reported BitTorrent info hash $expectedHash")
        rule.onNodeWithText("aria2 1.37.0").assertExists()
        rule.onNodeWithText("1 BitTorrent jobs").assertExists()
        rule.onNodeWithText("1 other download jobs").assertExists()
        copyReportedHash("Copy reported hash for chunks-aria2-fixture.bin", expectedHash)
        reviewSelectedJob("chunks-aria2-fixture.bin", "aria2", totalBytes = 131_072, totalPieces = 8)
        rule.onNodeWithText("Close inspection").performClick()
        rule.onNodeWithText("Reported BitTorrent info hash $expectedHash").assertDoesNotExist()
        assertEquals(before, profiles.list().map { it.id })
    }

    private fun reviewSelectedJob(filename: String, client: String, totalBytes: Int, totalPieces: Int) {
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun awaitReport(text: String) = rule.waitUntil(45_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        press("Read files for $filename")
        await("Files for $filename")
        awaitReport("of $totalBytes bytes reported")
        rule.onNodeWithText("Files 1–1 of 1").assertExists()
        press("Back to inventory")
        rule.onNodeWithText("Copy displayed file facts").assertDoesNotExist()

        press("Check pieces for $filename")
        awaitReport("$client pieces for $filename")
        awaitReport("Total pieces · $totalPieces")
        awaitReport("Nominal piece size · 16384 bytes")
        press("Back to inventory")
        rule.onNodeWithText("Copy displayed piece report").assertDoesNotExist()
    }

    private fun copyReportedHash(label: String, expectedHash: String) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        rule.awaitClipboardDialogFocus(rule.activity, device)
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        assertTrue("The exact synthetic hash must come from this Copy action",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString() != expectedHash)
        LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        rule.waitUntil(10_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedHash }
        assertEquals(expectedHash, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
    }

    private fun await(text: String) {
        rule.waitUntil(45_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}
