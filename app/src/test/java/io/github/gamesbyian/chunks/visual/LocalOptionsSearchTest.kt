package io.github.gamesbyian.chunks.visual

import androidx.compose.ui.test.onNodeWithTag
import io.github.gamesbyian.chunks.ChunksSemantics
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.LocalOptionsShortcut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Local options search finds settings and tools that already exist on the local device screen. A result
 * opens or scrolls to that existing place; searching never changes a value.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class LocalOptionsSearchTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun indexAnswersOnlyTypedQuestionsWithLiteralAndApproximateMatching() {
        assertTrue(LocalOptionsShortcut.search("").isEmpty())
        assertEquals(listOf(LocalOptionsShortcut.SPEED_LIMITS), LocalOptionsShortcut.search("throttle"))
        assertTrue(LocalOptionsShortcut.SPEED_LIMITS in LocalOptionsShortcut.search("throtle"))
        assertTrue(LocalOptionsShortcut.SPEED_LIMITS in LocalOptionsShortcut.search("bandwdith"))
        assertEquals(LocalOptionsShortcut.SPEED_LIMITS, LocalOptionsShortcut.search("speed limits").first())
        assertTrue(LocalOptionsShortcut.DHT in LocalOptionsShortcut.search("dht"))
        assertTrue(LocalOptionsShortcut.MEDIA in LocalOptionsShortcut.search("poster"))
        assertTrue(LocalOptionsShortcut.ZIP_REVIEW in LocalOptionsShortcut.search("unz"))
        assertTrue(LocalOptionsShortcut.search("zzqx").isEmpty())
    }

    private fun search(text: String) {
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
        rule.onNode(hasSetTextAction() and hasText("Search options")).performScrollTo().performTextInput(text)
        rule.waitForIdle()
    }

    @Test fun speedResultScrollsToTheExistingSpeedLimitsPanel() {
        search("speed")
        rule.onNodeWithText("Download and upload limits for this device · in Options").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Normal limits: unlimited download and upload (default).").assertIsDisplayed()
        assertEquals("Choosing a result clears the search", 0,
            rule.onAllNodesWithText("Download and upload limits for this device · in Options").fetchSemanticsNodes().size)
    }

    @Test fun earlyExtractionSearchOpensTheExistingLocalArchiveSettings() {
        search("early extraction")
        rule.onNodeWithText("Automatic archive extraction").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Archive extraction on this device").assertIsDisplayed()
        rule.onNodeWithText("Automatic archive extraction").assertDoesNotExist()
    }

    @Test fun collectionNamesResultScrollsFarDownToTheExistingPanel() {
        search("collection")
        val text = "Create empty collection"
        rule.onNodeWithText("Rename or remove collection names · in Options").performScrollTo().performClick()
        rule.waitForIdle()
        try {
            rule.onNodeWithText(text).assertIsDisplayed()
        } catch (failure: AssertionError) {
            val targets = rule.onAllNodesWithText(text).fetchSemanticsNodes()
            println("CHUNKS_OPTIONS_DIAGNOSTIC targetCount=${targets.size} " +
                "targetBounds=${targets.map { it.boundsInRoot }} rootBounds=${rule.onRoot().fetchSemanticsNode().boundsInRoot}")
            throw failure
        }
    }

    @Test fun dhtSearchOpensTheSingleDeviceSettingInOptions() {
        search("dht")
        rule.onNodeWithText("Find peers without trackers · in Options").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Find peers without trackers (DHT)").assertIsDisplayed()
        rule.onNodeWithText("Find peers without trackers · in Options").assertDoesNotExist()
    }

    @Test fun clipboardPrefillLivesInCentralOptionsAndIsAbsentFromAdd() {
        assertTrue(LocalOptionsShortcut.CLIPBOARD_PREFILL in LocalOptionsShortcut.search("clipboard"))
        assertTrue(LocalOptionsShortcut.PEER_BLOCKLIST in LocalOptionsShortcut.search("blocklist"))
        assertTrue(LocalOptionsShortcut.PEER_BLOCKLIST in LocalOptionsShortcut.search("ip filter"))
        assertTrue(LocalOptionsShortcut.PEER_PROXY in LocalOptionsShortcut.search("socks5"))
        assertTrue(LocalOptionsShortcut.PEER_PROXY in LocalOptionsShortcut.search("proxy"))
        assertTrue(LocalOptionsShortcut.PEER_LISTEN_PORT in LocalOptionsShortcut.search("listening port"))
        assertTrue(LocalOptionsShortcut.DOWNLOAD_SIGNINS in LocalOptionsShortcut.search("cookie"))
        assertTrue(LocalOptionsShortcut.CONNECTION_PRESET in LocalOptionsShortcut.search("connections"))
        assertTrue(LocalOptionsShortcut.CONNECTION_PRESET in LocalOptionsShortcut.search("unchoke"))
        search("clipboard")
        rule.onNodeWithText("Fill an empty Add source from the clipboard · in Options")
            .performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Fill in a copied magnet or torrent link when Add opens")
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Fill in a copied magnet or torrent link when Add opens")
            .assertIsDisplayed()
        // Moving to Add must not repeat the durable opt-out beside its source.
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithText("Fill in a copied magnet or torrent link when Add opens")
            .assertDoesNotExist()
    }

    @Test fun mediaResultOpensArtworkAndInfo() {
        search("artwork")
        rule.onNodeWithText("Artwork & media info").performScrollTo().performClick()
        // Artwork & info reads its saved settings off the main thread before drawing its switches.
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Show artwork", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun noMatchExplainsHowToSeeEverything() {
        search("zzqx")
        rule.onNodeWithText("No matching option", substring = true).assertExists()
        // Filtering must not leave the entire settings tree behind the results.
        rule.onNodeWithText("Create a torrent…").assertDoesNotExist()
        rule.onNodeWithText("Normal limits: unlimited download and upload (default).").assertDoesNotExist()
    }
}
