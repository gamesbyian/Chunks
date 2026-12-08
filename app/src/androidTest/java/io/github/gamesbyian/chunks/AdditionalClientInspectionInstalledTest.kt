package io.github.gamesbyian.chunks

import android.content.ClipDescription
import android.content.ClipboardManager
import android.util.Base64
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdditionalClientInspectionInstalledTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun readsAndCopiesFilesForTheExactSelectedBiglyBtJob() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksBiglyBtInspection") == "authorized")
        val expectedHash = requireNotNull(args.getString("chunksBiglyBtExpectedHash"))
        require(expectedHash.matches(Regex("[0-9A-F]{40}")))
        val positions = requireNotNull(args.getString("chunksBiglyBtExpectedPositions")).split(',').associate { entry ->
            val (hash, position) = entry.split(':')
            require(hash.matches(Regex("[0-9A-F]{40}")))
            hash to position.toInt()
        }
        require(positions.values.sorted() == listOf(1, 2) && expectedHash in positions)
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
        rule.onNodeWithText("2 BitTorrent jobs").assertExists()
        rule.onNodeWithText("Positions are from the full native list, including jobs awaiting metadata.").assertExists()
        positions.forEach { (hash, position) ->
            rule.onNode(hasTestTag(ChunksSemantics.CONNECTION_INSPECTION_ROW) and
                hasAnyDescendant(hasText("Reported WebUI hash $hash")) and
                hasAnyDescendant(hasText("Native queue position $position of 2")), useUnmergedTree = true).assertExists()
        }
        rule.onNodeWithText("Copy reported hash for Witness-0.bin").performScrollTo().performClick()
        rule.runOnIdle {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            assertEquals(expectedHash, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        rule.onNodeWithText("Read files for Witness-0.bin").performScrollTo().performClick()
        await("Files for Witness-0.bin")
        val expectedFiles = "Witness-0.bin\n0 of 25600 bytes reported · Wanted"
        await(expectedFiles)
        rule.onNodeWithText("Copy displayed file facts").performScrollTo().performClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(10_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedFiles }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        assertTrue("/fixture" !in expectedFiles && expectedHash !in expectedFiles)
        rule.onNodeWithText("Back to inventory").performScrollTo().performClick()
        await("Reported WebUI hash $expectedHash")
        rule.onNodeWithText("Close inspection").performClick()
        rule.onNodeWithText("Reported WebUI hash $expectedHash").assertDoesNotExist()
        rule.onNodeWithText("Copy displayed file facts").assertDoesNotExist()
        assertEquals(before, profiles.list().map { it.id })
    }

    private fun await(text: String) {
        rule.waitUntil(45_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}
