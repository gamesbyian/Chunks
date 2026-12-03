package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientSeedingLimitEditor
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingResolution
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleStore
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MF31 acceptance 9 at the JVM tier: both Try-a-change previews at the narrowest supported phone width
 * and 200% type. The preview is a heading TalkBack can jump to, every line stays inside the screen,
 * and a risky consequence is spelled out in words ("Warning:"), never only by colour.
 * Physical TalkBack traversal is separate and not claimed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2.0f)
class TryAChangeAccessibilityTest {
    @get:Rule val rule = createComposeRule()

    private class RemovingClient : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        override suspend fun nativeSeedingLimits() = NativeSeedingLimits(NativeSeedingLimits.Ratio(true, BigDecimal("1")),
            NativeSeedingLimits.Minutes(true, 60), NativeSeedingLimits.Minutes(false, -1), SeedLimitAction.REMOVE_JOB_AND_DATA)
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

    private fun SemanticsNodeInteraction.assertInsideScreen(): SemanticsNodeInteraction {
        val node = fetchSemanticsNode()
        val left = node.layoutInfo.coordinates.positionInRoot().x
        val right = left + node.layoutInfo.coordinates.size.width
        with(rule.density) {
            assertTrue("'${node.config.getOrElseNullable(SemanticsProperties.Text) { null }}' stays inside 320dp " +
                "(right ${right.toDp()})", left >= 0f && right.toDp() <= 320.dp + 0.5.dp)
        }
        return this
    }

    @Test fun seedingLimitPreviewIsAHeadingAndSpellsOutTheUnsafeClientAction() {
        val client = RemovingClient()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                    NativeSeedingLimitSettings("Studio", "qBittorrent", ClientSeedingLimitEditor(client, 2, 0), explain = { observed ->
                        EffectiveSeedingExplanation.explain(SeedingResolution(SeedingPolicy(ratioGoal = BigDecimal("2")),
                            SeedingResolution.Source.DEFAULT, null, emptyList()), "qBittorrent", observed, null)
                    }) { client.nativeSeedingLimits() }
                }
            }
        }
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Seeding limits confirmed by this client.")).fetchSemanticsNodes().isNotEmpty()
        }
        // The client removes transfers with their files, so only Off is offered: loosening is always allowed.
        rule.onNodeWithText("Change ratio limit").performScrollTo().performClick()
        rule.onNodeWithText("Review off").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("If applied, with the Chunks default for this client")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(hasText("If applied, with the Chunks default for this client") and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).performScrollTo().assertInsideScreen()
        // Shown for the current limits and again in the preview: each copy is in words, inside the screen.
        val warnings = rule.onAllNodesWithText("Warning: At its own limit, qBittorrent removes the transfer and deletes its files.")
        val count = warnings.fetchSemanticsNodes().size
        assertTrue("the unsafe action is spelled out in the preview", count >= 1)
        for (i in 0 until count) warnings[i].performScrollTo().assertInsideScreen()
        rule.onNodeWithText("Apply change").performScrollTo().assertInsideScreen()
    }

    @Test fun ruleEditPreviewIsAHeadingAndNamesTheWinnerInWords() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val local = SeedingEnvironment.local()
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(listOf(SeedingRule("club", "Club", true,
            setOf("iptorrents.com"), policy = SeedingPolicy(ratioGoal = BigDecimal("2")),
            environments = setOf(local.id))), emptyMap())))
        rule.setContent { ChunksTheme { Surface { SeedingRulesScreen(listOf(local)) {} } } }
        rule.onNodeWithText("New rule").performScrollTo().performClick()
        rule.onNode(hasSetTextAction() and hasText("Tracker domains", substring = true)).performTextReplacement("iptorrents.com")
        rule.onNode(hasSetTextAction() and hasText("Stop at ratio", substring = true)).performScrollTo().performTextReplacement("1")
        rule.onNode(hasText("If saved") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            .performScrollTo().assertInsideScreen()
        rule.onNodeWithText("\u201cClub\u201d is earlier in your saved order", substring = true)
            .performScrollTo().assertInsideScreen()
    }

    @Test fun currentTransfersCheckIsATouchTargetAndAnnouncesItsResultInWords() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val box = SeedingEnvironment("remote:box", "Seedbox", server = true)
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(emptyList(), emptyMap())))
        val frozen = io.github.gamesbyian.chunks.seeding.SeedingController.Assignment(SeedingPolicy(ratioGoal = BigDecimal("3")),
            SeedingResolution.Source.DEFAULT, null)
        val source = object : SeedingDryRunSource {
            override fun checkable(environment: String) = environment == box.id
            override suspend fun read(environment: String) = SeedingDryRunRead.Ready(SeedingDryRunSnapshot(
                listOf(io.github.gamesbyian.chunks.seeding.SeedingController.Facts("a", 0, listOf("https://example.org/a"), false)),
                listed = 400, unreadable = 1) { frozen })
        }
        rule.setContent { ChunksTheme { Surface { SeedingRulesScreen(listOf(box), dryRun = source) {} } } }
        rule.onNodeWithText("New rule").performScrollTo().performClick()
        rule.onNode(hasSetTextAction() and hasText("Tracker domains", substring = true)).performTextReplacement("example.org")
        rule.onNode(hasSetTextAction() and hasText("Stop at ratio", substring = true)).performScrollTo().performTextReplacement("1")
        val button = rule.onNodeWithText("Check current transfers on Seedbox").performScrollTo().assertInsideScreen()
        with(rule.density) {
            assertTrue("48dp touch target", button.fetchSemanticsNode().layoutInfo.coordinates.size.height.toDp() >= 48.dp)
        }
        button.performClick()
        rule.waitForIdle()
        val lines = listOf(
            "Checked 1 transfer on Seedbox now.",
            "This rule would apply to 1 if it were added after saving: 1 currently has different limits.",
            "Only the first 2 of 400 transfers were checked.",
            "1 transfer's tracker details couldn't be read, so it wasn't checked.",
            "Nothing was changed. Existing transfers keep the limits they were given.")
        lines.forEach { rule.onNodeWithText(it).performScrollTo().assertInsideScreen() }
        // The result is announced politely when it arrives, without moving focus.
        val announced = rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .fetchSemanticsNodes()
        assertEquals(1, announced.size)
    }
}
