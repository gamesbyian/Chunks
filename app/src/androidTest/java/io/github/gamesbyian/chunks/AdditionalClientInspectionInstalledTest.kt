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

        rule.onNodeWithTag(ChunksSemantics.FOOTER_CONNECTIONS).performClick()
        rule.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("Inspect an additional client"))
        rule.onNodeWithText("Inspect an additional client").performClick()
        rule.onNodeWithText("BiglyBT").performScrollTo().performClick()
        rule.onNodeWithText("HTTPS RPC address").performScrollTo().performTextInput("http://127.0.0.1:19096/transmission/rpc")
        rule.onNodeWithText("WebUI username").performScrollTo().performTextInput("chunks-fixture")
        rule.onNodeWithText("WebUI password").performScrollTo().performTextInput("unauthorized-fixture-password")
        rule.onNodeWithText("Read inventory").performClick()
        await("Could not confirm this client. Check the HTTPS address, credentials and supported version.")
        rule.onNodeWithText("Reported WebUI hash $expectedHash").assertDoesNotExist()

        rule.onNodeWithText("WebUI password").performScrollTo().performTextInput(secret)
        rule.onNodeWithText("Read inventory").performClick()
        await("Reported WebUI hash $expectedHash")
        rule.onNodeWithText("BiglyBT 4.2.0.0 · XMWebUI 1.3.3").assertExists()
        rule.onNodeWithText("3 BitTorrent jobs").assertExists()
        rule.onNodeWithText("Reported WebUI hash " + "E".repeat(40)).assertExists()
        copyReportedHash("Copy reported hash for Witness-0.bin", expectedHash)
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

        rule.onNodeWithTag(ChunksSemantics.FOOTER_CONNECTIONS).performClick()
        rule.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("Inspect an additional client"))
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
        rule.onNodeWithText("Close inspection").performClick()
        rule.onNodeWithText("Reported BitTorrent info hash $expectedHash").assertDoesNotExist()
        assertEquals(before, profiles.list().map { it.id })
    }

    private fun copyReportedHash(label: String, expectedHash: String) {
        val scenario = rule.activityRule.scenario
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        var recovered = false
        rule.waitUntil(15_000) {
            var focused = false
            scenario.onActivity { focused = it.hasWindowFocus() }
            if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
            focused
        }
        scenario.onActivity { activity ->
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            assertTrue("The exact synthetic hash must come from this Copy action",
                clipboard.primaryClip?.getItemAt(0)?.text?.toString() != expectedHash)
        }
        LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        rule.waitUntil(10_000) {
            var copied = false
            scenario.onActivity { activity ->
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                copied = activity.hasWindowFocus() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedHash
            }
            copied
        }
        scenario.onActivity { activity ->
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            assertEquals(expectedHash, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
    }

    private fun await(text: String) {
        rule.waitUntil(45_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}
