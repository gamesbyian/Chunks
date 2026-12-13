package io.github.gamesbyian.chunks

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Combined uses the same persistent Transfers / Add / Options footer as the
 * local and rTorrent lists. Footer actions only move within the view or
 * reveal view options; they never choose an Add destination or issue a
 * lifecycle command.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CombinedFooterNavigationTest {
    @get:Rule val rule = createComposeRule()
    private val scope = "https://box.example/rutorrent2/plugins/httprpc/action.php\u0000ian"
    private val commands = ArrayList<Pair<String, Boolean>>()
    private var connections = 0
    private val gate = CombinedServerLifecycle(begin = { true }, settled = {},
        setStarted = { hash, on -> commands += hash to on
            io.github.gamesbyian.chunks.rpc.LifecycleOutcome.Verified(on) })
    private val rows = (1..30).map { i ->
        RemoteTransfer(i.toString(16).padStart(40, '0'), "Episode %02d".format(i),
            900, if (i % 2 == 0) 900 else 100, i % 3 == 0, "/d", 0, 10)
    }

    private fun show(
        pendingSharedMagnet: androidx.compose.runtime.State<Boolean> =
            androidx.compose.runtime.mutableStateOf(false),
        pendingSharedTorrent: androidx.compose.runtime.State<Boolean> =
            androidx.compose.runtime.mutableStateOf(false)
    ) = rule.setContent {
        ChunksTheme { Surface(color = ChunksColors.Background) {
            CombinedTransfersScreen(
                server = CombinedServerSource(scope, rows, stale = false, fullView = true,
                    observedAtEpochMillis = System.currentTimeMillis(), lifecycle = gate),
                savedProfiles = emptyList(), onOpenLocal = {}, onOpenServer = {}, onBack = {},
                pendingSharedMagnet = pendingSharedMagnet.value,
                pendingSharedTorrent = pendingSharedTorrent.value,
                onConnections = { connections++ })
        } }
    }

    private fun reachLastTransfer() {
        val row = rows.last()
        val owner = requireNotNull(EnvironmentSnapshots.serverIdOfAliasScope(scope))
        val key = UnifiedTransferKey.of(owner, row.hash)
        rule.waitUntil(15_000) { rule.combinedInventoryContains(key) }
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_SCREEN).performScrollToNode(hasText(row.name))
        rule.onNodeWithText(row.name).assertIsDisplayed()
    }

    @Test fun sharedTorrentDocumentRevealsDestinationAfterPriorDeepScrollWithoutAddMutation() {
        val sharedTorrent = androidx.compose.runtime.mutableStateOf(false)
        show(pendingSharedTorrent = sharedTorrent)
        reachLastTransfer()
        rule.runOnIdle { sharedTorrent.value = true }
        rule.waitForIdle()
        rule.onNodeWithText("Choose a destination for the shared .torrent").assertIsDisplayed()
        assertTrue("scrolling to document target must not run a transfer command", commands.isEmpty())
    }

    @Test fun sharedMagnetRevealsDestinationAfterPriorDeepScrollWithoutAddMutation() {
        val shared = androidx.compose.runtime.mutableStateOf(false)
        show(shared)
        reachLastTransfer()
        rule.runOnIdle { shared.value = true }
        rule.waitForIdle()
        rule.onNodeWithText("Choose a destination for the shared magnet").assertIsDisplayed()
        assertTrue("scrolling to the Add choice must not run a transfer command", commands.isEmpty())
    }

    @Test fun footerAddReturnsToExplicitDestinationsFromDeepInTheList() {
        show()
        reachLastTransfer()
        rule.onNodeWithContentDescription("Add download on this device").assertDoesNotExist()
        rule.onNodeWithContentDescription("Choose where to add a torrent")
            .assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Add download on this device").assertIsDisplayed()
        assertTrue("footer navigation must not issue lifecycle commands", commands.isEmpty())
    }

    @Test fun footerOptionsRevealsEnvironmentAndFilterChoices() {
        show()
        reachLastTransfer()
        rule.onNodeWithContentDescription("Options").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_FILTER_SORT).assertIsDisplayed()
        // Environment choice no longer lives in Filters: it is the always-visible toggle row.
        rule.onNodeWithText("Filter transfers").assertExists()
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES).assertExists()
        rule.onNodeWithContentDescription("Options").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_FILTER_SORT).assertIsDisplayed()
        assertTrue(commands.isEmpty())
    }

    @Test fun footerTransfersReturnsToTheTopOfTheInventory() {
        show()
        reachLastTransfer()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("All clients").assertIsDisplayed()
    }
    @Test fun sharedConnectionsIsReachableFromCombinedWithoutTransferCommands() {
        show()
        org.junit.Assert.assertEquals(0, connections)
        rule.onNodeWithContentDescription("Connections").assertIsDisplayed().performClick()
        org.junit.Assert.assertEquals(1, connections)
        assertTrue(commands.isEmpty())
    }

}
