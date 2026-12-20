package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingResolution
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Details: one remote transfer's governing seeding limits, read only when asked and never changed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class ProtocolSeedingExplanationTest {
    @get:Rule val rule = createComposeRule()

    private val removesWithFiles = NativeSeedingLimits(NativeSeedingLimits.Ratio(true, BigDecimal("1")),
        NativeSeedingLimits.Minutes(false, -1), NativeSeedingLimits.Minutes(false, -1), SeedLimitAction.REMOVE_JOB_AND_DATA)
    private val managed = SeedingController.Assignment(SeedingPolicy(ratioGoal = BigDecimal("2")),
        SeedingResolution.Source.RULE, "r1", listOf("Tracker host tracker.example matches Club"))

    @Test fun aManagedTransferShowsTheWinningClientLimitItsRuleAndTheUnsafeAction() {
        val lines = protocolSeedingLines("qBittorrent", ProtocolSeedingFacts(managed, true, removesWithFiles, null))
        assertTrue(lines.contains(false to "qBittorrent removes it with its files at ratio 1.00"))
        assertTrue(lines.contains(false to "Note: qBittorrent stops at ratio 1.00, before the Chunks goal of 2.00."))
        assertTrue(lines.contains(true to "Warning: At its own limit, qBittorrent removes the transfer and deletes its files."))
        assertTrue(lines.contains(false to "Why: Tracker host tracker.example matches Club"))
    }

    @Test fun unmanagedAndDisabledCasesSayWhatChunksDoesNotDo() {
        val off = protocolSeedingLines("Deluge", ProtocolSeedingFacts(null, false, null, null))
        assertEquals(false to "Smart Seeding is off for Deluge, so Chunks does not stop this transfer.", off.first())
        assertTrue(off.contains(false to "Smart Seeding has not chosen a policy for this transfer yet."))
        val legacy = protocolSeedingLines("qBittorrent",
            ProtocolSeedingFacts(SeedingController.Assignment(null, null, null), true, removesWithFiles, null))
        assertTrue(legacy.contains(false to "This transfer was here before Smart Seeding started, so no Chunks rule manages it."))
        // The client's own limits and its unsafe action still apply to an unmanaged transfer.
        assertTrue(legacy.contains(false to "qBittorrent removes it with its files at ratio 1.00"))
        assertTrue(legacy.any { it.first && it.second.contains("deletes its files") })
    }

    @Test fun unreadableClientLimitsShowOnlyChunksSide() {
        val lines = protocolSeedingLines("Transmission", ProtocolSeedingFacts(managed, true, null, null))
        assertTrue(lines.contains(false to "Stops at ratio 2.00 (Chunks)"))
        assertTrue(lines.last().second.contains("could not be read"))
    }

    @Test fun rTorrentHasNoOwnSeedingLimitsButItsGlobalCapStillShows() {
        val cappedPolicy = managed.copy(policy = SeedingPolicy(ratioGoal = BigDecimal("2"),
            uploadLimit = io.github.gamesbyian.chunks.seeding.RateLimit(102_400, io.github.gamesbyian.chunks.seeding.RateLimit.Unit.KIB)))
        val bandwidth = io.github.gamesbyian.chunks.rpc.NativeBandwidth(io.github.gamesbyian.chunks.rpc.NativeBandwidth.Limit(false, 0),
            io.github.gamesbyian.chunks.rpc.NativeBandwidth.Limit(true, 51_200), null, 1024)
        val lines = protocolSeedingLines("rTorrent", ProtocolSeedingFacts(cappedPolicy, true, null, bandwidth, limitsSupported = false))
        assertTrue(lines.contains(false to "Stops at ratio 2.00 (Chunks)"))
        assertTrue(lines.any { !it.first && it.second.contains("rTorrent caps uploads at 50.0 KiB/s for all transfers together") })
        assertTrue(lines.any { it.first && it.second.contains("cannot apply") })
        assertEquals(false to "rTorrent does not report native seeding limits through this connection.", lines.last())
        assertTrue(lines.none { it.second.contains("could not be read") })
    }

    @Test fun nothingIsReadUntilAskedAndTheExplanationAppearsAfterOneRead() {
        val account = androidx.compose.runtime.mutableStateOf("one")
        val reads = AtomicInteger()
        rule.setContent {
            ChunksTheme {
                ProtocolSeedingExplanation("a".repeat(40), "qBittorrent", account.value) {
                    reads.incrementAndGet()
                    ProtocolSeedingFacts(managed, true, removesWithFiles, null)
                }
            }
        }
        rule.waitForIdle()
        assertEquals(0, reads.get())
        rule.onNodeWithText("Why these seeding limits?").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Warning: At its own limit, qBittorrent removes the transfer and deletes its files."))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, reads.get())
        rule.onNodeWithText("Refresh seeding limits").performClick()
        rule.waitUntil(10_000) { reads.get() == 2 }
        rule.runOnIdle { account.value = "two" }
        rule.onNodeWithText("Why these seeding limits?").assertExists()
        rule.onNodeWithText("Refresh seeding limits").assertDoesNotExist()
        assertEquals(2, reads.get())
    }

    @Test fun savedTargetsAreSeparateFromReportedCapsEvenWhenDisabledOrUnconfirmed() {
        val target = io.github.gamesbyian.chunks.seeding.RateLimit(1024, io.github.gamesbyian.chunks.seeding.RateLimit.Unit.KIB)
        val saved = managed.copy(policy = managed.policy!!.copy(uploadLimit = target), capPending = true,
            stopAttemptedReason = "ratio")
        val facts = ProtocolSeedingFacts(saved, true, null, null, observedCap = 0L)
        val lines = protocolSeedingLines("Deluge", facts)
        assertTrue(lines.any { it.second.contains("no per-transfer upload cap") })
        assertTrue(lines.any { it.first && it.second.contains("differs") })
        assertTrue(lines.any { it.first && it.second.contains("previous stop") })
        assertTrue(lines.none { it.second.startsWith("At most") })
        val off = protocolSeedingLines("Deluge", facts.copy(enforced = false, observedCap = 2048L))
        assertTrue(off.any { it.second.contains("2048 B/s") })
        assertTrue(off.none { it.second.contains("Stops at ratio") })
    }
}
