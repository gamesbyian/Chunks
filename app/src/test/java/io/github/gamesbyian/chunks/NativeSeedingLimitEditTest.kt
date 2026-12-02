package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientSeedingLimitEditor
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import io.github.gamesbyian.chunks.rpc.SeedingLimitField
import io.github.gamesbyian.chunks.rpc.SeedingLimitTarget
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Seeding limits: a reviewed client-wide change; never a tighter limit when the client removes at limits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NativeSeedingLimitEditTest {
    @get:Rule val rule = createComposeRule()

    private class Daemon(var value: NativeSeedingLimits) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val writes = mutableListOf<Pair<SeedingLimitField, SeedingLimitTarget>>()
        override suspend fun nativeSeedingLimits() = value
        override suspend fun setNativeSeedingLimit(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) {
            writes += field to target
            value = value.copy(ratio = when (target) {
                SeedingLimitTarget.Off -> NativeSeedingLimits.Ratio(false, BigDecimal("-1"))
                is SeedingLimitTarget.Ratio -> NativeSeedingLimits.Ratio(true, target.value)
                else -> error("unused")
            })
        }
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

    private fun render(daemon: Daemon) {
        rule.setContent {
            ChunksTheme {
                NativeSeedingLimitSettings("Studio", "qBittorrent", ClientSeedingLimitEditor(daemon, 2, 0)) {
                    daemon.nativeSeedingLimits()
                }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Ratio limit off")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun limits(action: SeedLimitAction) = NativeSeedingLimits(NativeSeedingLimits.Ratio(false, BigDecimal("-1")),
        NativeSeedingLimits.Minutes(false, -1), NativeSeedingLimits.Minutes(false, -1), action)

    @Test fun aReviewedRatioIsSentOnceWhenTheClientStopsAtLimits() {
        val daemon = Daemon(limits(SeedLimitAction.STOP))
        render(daemon)
        rule.onNodeWithText("At a limit the client stops the transfer").assertExists()
        rule.onNodeWithText("Change ratio limit").performClick()
        rule.onNodeWithText("New ratio limit (for example 1.5)").performTextInput("1.5")
        rule.onNodeWithText("Review limit").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Ratio limit · 1.5")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(SeedingLimitField.RATIO to SeedingLimitTarget.Ratio(BigDecimal("1.5"))), daemon.writes)
    }

    @Test fun aClientThatRemovesTransfersWithFilesIsOfferedOnlyOff() {
        val daemon = Daemon(limits(SeedLimitAction.REMOVE_JOB_AND_DATA))
        render(daemon)
        rule.onNodeWithText("At a limit the client removes the transfer and its files").assertExists()
        rule.onNodeWithText("Change ratio limit").performClick()
        assertEquals(0, rule.onAllNodes(hasText("Review limit")).fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodes(hasText("New ratio limit (for example 1.5)")).fetchSemanticsNodes().size)
        rule.onNodeWithText("Review off").assertExists()
        assertTrue(daemon.writes.isEmpty())
    }
}
