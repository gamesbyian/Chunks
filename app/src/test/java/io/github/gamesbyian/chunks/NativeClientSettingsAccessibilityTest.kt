package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.ClientDownloadsEditor
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.ClientScheduleEditor
import io.github.gamesbyian.chunks.rpc.ClientSeedingLimitEditor
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.NativeDownloads
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.NativeSchedule
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.math.BigDecimal
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every native client-settings section at the narrowest supported phone width and 200% type:
 * each action keeps a 48dp touch target inside the screen and has a spoken label, and each
 * section's status line is a polite live region. Experience proof at the JVM tier only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2.0f)
class NativeClientSettingsAccessibilityTest {
    @get:Rule val rule = createComposeRule()

    private class AllFamilies : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        override suspend fun nativeBandwidth() = NativeBandwidth(NativeBandwidth.Limit(true, 72_704, 0),
            NativeBandwidth.Limit(false, 0, 0), NativeBandwidth.Alternate(false, 19_456, 0, zeroIsUnlimited = true), 1024)
        override suspend fun nativeQueue() =
            NativeQueue(true, NativeQueue.Limit(true, 3), NativeQueue.Limit(true, 3), NativeQueue.Limit(true, 5))
        override suspend fun nativeSeedingLimits() = NativeSeedingLimits(NativeSeedingLimits.Ratio(false, BigDecimal("-1")),
            NativeSeedingLimits.Minutes(false, -1), NativeSeedingLimits.Minutes(false, -1), SeedLimitAction.STOP)
        override suspend fun nativeNetwork() = NativeNetwork(51413, NativeNetwork.Encryption.PREFERRED, false, true, true,
            true, NativeNetwork.Limit(true, 500), NativeNetwork.Limit(true, 100), unlimitedPeersExpressible = true)
        override suspend fun nativeSchedule() = NativeSchedule(false, 480, 1200, NativeSchedule.Days.EveryDay)
        override suspend fun nativeDownloads() = NativeDownloads("/srv/downloads/a-long-folder-name-that-must-wrap",
            NativeDownloads.Directory(false, "/srv/downloads/incomplete"), false, false, true)
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private fun render() {
        val client = AllFamilies()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    NativeBandwidthSettings("Studio", "qBittorrent", null, ClientBandwidthEditor(client)) {
                        BandwidthReading.Configured(client.nativeBandwidth())
                    }
                    NativeQueueSettings("Studio", "qBittorrent", ClientQueueEditor(client)) { client.nativeQueue() }
                    NativeSeedingLimitSettings("Studio", "qBittorrent", ClientSeedingLimitEditor(client)) { client.nativeSeedingLimits() }
                    NativeNetworkSettings("Studio", "qBittorrent", ClientNetworkEditor(client)) { client.nativeNetwork() }
                    NativeScheduleSettings("Studio", "qBittorrent", ClientScheduleEditor(client)) { client.nativeSchedule() }
                    NativeDownloadsSettings("Studio", "qBittorrent", ClientDownloadsEditor(client)) { client.nativeDownloads() }
                }
            }
        }
        rule.waitUntil(10_000) {
            listOf("Limits confirmed by this client.", "Queue limits confirmed by this client.",
                "Seeding limits confirmed by this client.", "Network settings confirmed by this client.",
                "Speed schedule confirmed by this client.", "Download settings confirmed by this client.")
                .all { rule.onAllNodes(hasText(it)).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test fun networkSettingsRequireCurrentAuthorityForDisplayAndRefresh() {
        val client = AllFamilies()
        val editor = ClientNetworkEditor(client)
        val owner = mutableStateOf(true)
        rule.setContent {
            ChunksTheme {
                NativeNetworkSettings("Studio", "qBittorrent", editor, ownerCurrent = { owner.value }) {
                    client.nativeNetwork()
                }
            }
        }
        rule.onNodeWithText("Network settings confirmed by this client.").assertExists()
        rule.runOnIdle { owner.value = false }
        rule.onNodeWithText("Could not confirm network settings for this client.").assertExists()
        rule.onNodeWithText("Network settings confirmed by this client.").assertDoesNotExist()
        rule.runOnIdle { owner.value = true }
        rule.onNodeWithText("Refresh network settings").performClick()
        rule.onNodeWithText("Network settings confirmed by this client.").assertExists()
    }

    /** Every clickable node: 48dp in both directions, inside the 320dp screen, and labelled for TalkBack. */
    private fun assertActionsAccessible(context: String) {
        val clickable = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick), useUnmergedTree = false)
            .fetchSemanticsNodes()
        assertTrue("$context: actions are present", clickable.size >= 10)
        val density = rule.density
        for (node in clickable) {
            val label = (node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty() +
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ").orEmpty()).trim()
            assertTrue("$context: every action has a spoken label", label.isNotEmpty())
            // Laid-out (unclipped) geometry: a scrolled-away action keeps its real size.
            val coordinates = node.layoutInfo.coordinates
            val left = coordinates.positionInRoot().x
            val size = coordinates.size
            with(density) {
                assertTrue("$context: '$label' is at least 48dp tall (${size.height.toDp()})", size.height.toDp() >= 48.dp)
                assertTrue("$context: '$label' is at least 48dp wide (${size.width.toDp()})", size.width.toDp() >= 48.dp)
                assertTrue("$context: '$label' stays inside the 320dp screen (right ${(left + size.width).toDp()})",
                    left >= 0f && (left + size.width).toDp() <= 320.dp + 0.5.dp)
            }
        }
    }

    @Test fun everySectionKeeps48dpLabelledActionsInsideA320dpScreenAt200PercentType() {
        render()
        assertActionsAccessible("overview")
        val statuses = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).fetchSemanticsNodes()
        assertTrue("each section's status line is announced politely", statuses.size >= 6)
    }

    @Test fun anOpenReviewKeepsItsActionsAccessibleAt200PercentType() {
        render()
        rule.onNodeWithText("Change ratio limit").performScrollTo().performClick()
        rule.onNodeWithText("Review off").performScrollTo()
        assertActionsAccessible("seeding review")
        rule.onNodeWithText("Cancel").performScrollTo().performClick()
        rule.onNodeWithText("Change download limit").performScrollTo().performClick()
        rule.onNodeWithText("Review unlimited").performScrollTo()
        assertActionsAccessible("bandwidth review")
    }
}
