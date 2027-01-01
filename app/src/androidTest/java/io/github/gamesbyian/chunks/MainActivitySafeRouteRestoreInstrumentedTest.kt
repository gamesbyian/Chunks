package io.github.gamesbyian.chunks

import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real installed Activity recreation: no Add source, credentials, login or
 * pending command is persisted by navigation restoration. Activity recreation
 * is NOT process kill, and real saved-profile/peer flows require other gates.
 */
@RunWith(AndroidJUnit4::class)
class MainActivitySafeRouteRestoreInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    // Combined can have a spoken "Transfers" section heading while the
    // footer also has a Transfers button. The footer has its own tag, so a
    // heading or a row can never stand in for it.
    private fun footerTransfers() = rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS)

    @Test fun disconnectedCanonicalTransfersAndConnectionsSurviveActivityRecreationWithoutCommands() {
        val before = LocalEngineHolder.current()?.completeIdentityInventory().orEmpty()
        // No remote profile is required: root Transfers now uses one canonical
        // browser, whose genuine fresh welcome appears after durable probing.
        // The footer arrives after a short startup read; a slow emulator has not drawn it yet.
        rule.waitUntil(20_000) { rule.onAllNodesWithTag(ChunksSemantics.FOOTER_TRANSFERS).fetchSemanticsNodes().size == 1 }
        footerTransfers().assertIsSelected()
        // Purple Add remains visually prominent but must not claim selected
        // semantics unless the actual Add screen is active.
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).assertIsNotSelected()
        rule.onNodeWithContentDescription("Connections").assertIsNotSelected()
        rule.activityRule.scenario.recreate()
        footerTransfers().assertExists()
        rule.onNodeWithContentDescription("Connections").performClick()
        rule.onNodeWithContentDescription("Connections").assertIsSelected()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).assertIsNotSelected()
        rule.onNodeWithText("Connect to a remote client").assertExists()
        rule.activityRule.scenario.recreate()
        // Connections is a restorable non-mutating root, never a legacy local
        // list or an implicitly authenticated new server.
        rule.onNodeWithText("Connect to a remote client").assertExists()
        rule.onNodeWithText("Seedbox hostname, ruTorrent URL or RPC address").assertDoesNotExist()
        footerTransfers().performClick()
        footerTransfers().assertIsSelected()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).assertIsNotSelected()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).assertIsSelected()
        footerTransfers().assertIsNotSelected()
        rule.onNodeWithText("Add a transfer").assertExists()
        rule.activityRule.scenario.recreate()
        // The existing Add destination remains source-empty after restoration.
        // Only the Add implementer may replace this destination with its single
        // source-first form; rotation itself never grants an approval.
        rule.onNodeWithText("Add a transfer").assertExists()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).assertIsSelected()
        rule.onNodeWithText("Start selected").assertDoesNotExist()
        org.junit.Assert.assertEquals("Restoring navigation cannot create torrent jobs",
            before, LocalEngineHolder.current()?.completeIdentityInventory().orEmpty())
    }

    @Test fun createCommandRouteRestoresOnlyCanonicalTransfersAndKeepsOfflineToolsReachable() {
        rule.onNodeWithContentDescription("Connections").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("More offline tools"))
        rule.onNodeWithText("More offline tools").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Create a torrent from the local device files"))
        rule.onNodeWithText("Create a torrent from the local device files").performClick()
        rule.onNodeWithText("Make it shareable.").assertExists()
        // Recreating never retries file picker or submission.
        rule.activityRule.scenario.recreate()
        // The footer appears once the new activity has read its saved connections.
        rule.waitUntil(20_000) { rule.onAllNodesWithTag(ChunksSemantics.FOOTER_TRANSFERS).fetchSemanticsNodes().size == 1 }
        footerTransfers().assertExists()
        rule.onNodeWithText("Make it shareable.").assertDoesNotExist()
        rule.onNodeWithContentDescription("Connections").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("More offline tools"))
        rule.onNodeWithText("More offline tools").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Create a torrent from the local device files"))
        rule.onNodeWithText("Create a torrent from the local device files").assertExists()
    }
}
