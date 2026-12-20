package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasSetTextAction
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
                is SeedingLimitTarget.Ratio -> NativeSeedingLimits.Ratio(!target.keepOff, target.value)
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

    @Test fun importedRatioRequiresExplicitClientWideConfirmation() {
        val daemon = Daemon(limits(SeedLimitAction.STOP))
        val editor = ClientSeedingLimitEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeSeedingLimitSettings("Studio", "qBittorrent", editor) { daemon.nativeSeedingLimits() }
                }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Transfer seeding limits")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Transfer seeding limits").performScrollTo().performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(PortableNativeSettings.Client.QBITTORRENT_SEEDING,
                mapOf("ratio-hundredths" to 175L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Ratio limit: 1.75").performScrollTo().performClick()
        rule.onNodeWithText("on Studio to 1.75?", substring = true).assertExists()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        rule.waitUntil(10_000) { daemon.writes.isNotEmpty() }
        assertEquals(listOf(SeedingLimitField.RATIO to SeedingLimitTarget.Ratio(BigDecimal("1.75"))), daemon.writes)
    }

    @Test fun storedRatioNeverEnablesTheLimit() {
        val daemon = Daemon(NativeSeedingLimits(NativeSeedingLimits.Ratio(false, BigDecimal("2")),
            null, null, SeedLimitAction.STOP, storesDisabledLimits = true))
        val editor = ClientSeedingLimitEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeSeedingLimitSettings("Studio", "Deluge", editor) { daemon.nativeSeedingLimits() }
                }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Transfer seeding limits")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Transfer seeding limits").performScrollTo().performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(PortableNativeSettings.Client.DELUGE_SEEDING,
                mapOf("ratio-hundredths" to -1L, "stored-ratio-hundredths" to 175L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Stored ratio: 1.75").performScrollTo().performClick()
        rule.onNodeWithText("The limit will stay off.", substring = true).assertExists()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        rule.waitUntil(10_000) { daemon.writes.isNotEmpty() }
        assertEquals(listOf(SeedingLimitField.RATIO to SeedingLimitTarget.Ratio(BigDecimal("1.75"), true)), daemon.writes)
        assertEquals(false, daemon.value.ratio?.enabled)
    }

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

    @Test fun theCombinedExplanationWarnsWhenTheClientRemovesTransfersAtItsOwnLimit() {
        val daemon = Daemon(limits(SeedLimitAction.REMOVE_JOB_AND_DATA).copy(
            ratio = NativeSeedingLimits.Ratio(true, BigDecimal("1"))))
        rule.setContent {
            ChunksTheme {
                NativeSeedingLimitSettings("Studio", "qBittorrent", ClientSeedingLimitEditor(daemon, 2, 0), explain = { observed ->
                    io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation.explain(
                        io.github.gamesbyian.chunks.seeding.SeedingResolution(
                            io.github.gamesbyian.chunks.seeding.SeedingPolicy(ratioGoal = BigDecimal("2")),
                            io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.DEFAULT, null, emptyList()),
                        "qBittorrent", observed, null)
                }) { daemon.nativeSeedingLimits() }
            }
        }
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("With the Chunks default for this client")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("qBittorrent removes it with its files at ratio 1.00").assertExists()
        rule.onNodeWithText("Note: qBittorrent stops at ratio 1.00, before the Chunks goal of 2.00.").assertExists()
        rule.onNodeWithText("Warning: At its own limit, qBittorrent removes the transfer and deletes its files.").assertExists()
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun tryAChangeShowsTheCombinedResultBeforeApplyWithoutSendingAnything() {
        val daemon = Daemon(limits(SeedLimitAction.STOP))
        rule.setContent {
            ChunksTheme {
                NativeSeedingLimitSettings("Studio", "qBittorrent", ClientSeedingLimitEditor(daemon, 2, 0), explain = { observed ->
                    io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation.explain(
                        io.github.gamesbyian.chunks.seeding.SeedingResolution(
                            io.github.gamesbyian.chunks.seeding.SeedingPolicy(ratioGoal = BigDecimal("2")),
                            io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.DEFAULT, null, emptyList()),
                        "qBittorrent", observed, null)
                }) { daemon.nativeSeedingLimits() }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Ratio limit off")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Change ratio limit").performClick()
        rule.onNodeWithText("New ratio limit (for example 1.5)").performTextInput("1.5")
        rule.onNodeWithText("Review limit").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("If applied, with the Chunks default for this client")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Note: qBittorrent stops at ratio 1.50, before the Chunks goal of 2.00.").assertExists()
        assertTrue(daemon.writes.isEmpty())
    }
}
