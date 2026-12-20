package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollToNode
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CombinedCompactLabelTest {
    @get:Rule val rule = createComposeRule()

    private val a = EnvironmentId("server-a")
    private val b = EnvironmentId("server-b")
    private val c = EnvironmentId("server-c")

    @Test fun localChipUsesTheRequestedShortNameWithoutChangingSpokenIdentity() {
        assertEquals("Local", environmentToggleName(EnvironmentSnapshots.LOCAL, LOCAL_ENVIRONMENT_LABEL))
        assertEquals("Wood", environmentToggleName(a, "Remote · Wood"))
    }

    @Test fun uniqueFriendlyNamesAreCompactAndCollisionsKeepExactLabels() {
        val exact = mapOf(
            EnvironmentSnapshots.LOCAL to LOCAL_ENVIRONMENT_LABEL,
            a to "Remote · Wood · host.example/rutorrent/",
            b to "Remote · ian @ host.example · host.example/rutorrent/",
            c to "Remote · ian @ host.example · host.example/rutorrent2/")
        val compact = mapOf(
            EnvironmentSnapshots.LOCAL to LOCAL_ENVIRONMENT_LABEL,
            a to "Remote · Wood",
            b to "Remote · ian @ host.example",
            c to "Remote · ian @ host.example")
        val shown = compactEnvironmentLabels(exact, compact)
        assertEquals(LOCAL_ENVIRONMENT_LABEL, shown[EnvironmentSnapshots.LOCAL])
        assertEquals("Remote · Wood", shown[a])
        // Two instances on one host must never look identical.
        assertEquals(exact[b], shown[b])
        assertEquals(exact[c], shown[c])
    }

    @Test fun identicalAccountsAndCollidingReferencesStayDistinctInBothPresentations() {
        val one = EnvironmentId("a".repeat(64))
        val two = EnvironmentId("a".repeat(10) + "b".repeat(54))
        val third = EnvironmentId("c".repeat(64))
        val local = EnvironmentSnapshots.LOCAL
        val raw = linkedMapOf(one to "Transmission · Studio", two to "Transmission · studio",
            third to "Account aaaaa aaaaa · Transmission · Studio", local to LOCAL_ENVIRONMENT_LABEL)
        val exact = distinctAccountLabels(raw)
        assertEquals(raw.keys.toList(), exact.keys.toList())
        assertEquals(exact, distinctAccountLabels(raw.entries.reversed().associate { it.toPair() }))
        assertEquals(raw[third], exact[third])
        assertTrue(exact.getValue(one).contains("aaaaa aaaaa"))
        val compact = compactEnvironmentLabels(exact, mapOf(one to "Studio", two to " studio ",
            third to "Local", local to LOCAL_ENVIRONMENT_LABEL))
        assertEquals(exact, compact)
        assertEquals(4, compact.map { (id, label) -> environmentToggleName(id, label).lowercase() }.distinct().size)
    }

    @Test fun serverPrefixAndLocalChipDoNotHideDifferentClients() {
        val local = EnvironmentSnapshots.LOCAL
        val raw = linkedMapOf(local to LOCAL_ENVIRONMENT_LABEL, a to "Remote · Local", b to "Remote · Studio",
            c to "Transmission · Studio")
        val exact = distinctAccountLabels(raw)
        val compact = compactEnvironmentLabels(exact, mapOf(local to LOCAL_ENVIRONMENT_LABEL,
            a to "Remote · Local", b to "Remote · Studio", c to "studio"))
        assertEquals(4, compact.map { (id, label) -> environmentToggleName(id, label).lowercase() }.distinct().size)
        assertEquals("Local", environmentToggleName(local, compact.getValue(local)))
        assertTrue(compact.getValue(a).contains("Account"))
    }

    @Test fun missingOrBlankCompactNameFallsBackToExact() {
        val exact = mapOf(a to "Remote · x · h/RPC2", b to "Remote · y · h/RPC2")
        val shown = compactEnvironmentLabels(exact, mapOf(a to "  "))
        assertEquals(exact, shown)
    }

    @Test fun compactServerLabelDropsOnlyThePath() {
        assertEquals("Remote · ian @ box.example",
            compactServerLabel("https://box.example/rutorrent2/plugins/httprpc/action.php\u0000ian"))
        assertEquals("Remote · box.example", compactServerLabel("https://box.example/RPC2\u0000"))
    }

    @Test fun rowsShowCompactOriginWhileSpokenActionsKeepExactIdentity() {
        val scope = "https://box.example/rutorrent2/plugins/httprpc/action.php\u0000ian"
        val rows = listOf(RemoteTransfer("1".repeat(40), "Big Archive", 900, 900, true, "/d", 0, 10))
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) {
            CombinedTransfersScreen(
                server = CombinedServerSource(scope, rows, stale = false, fullView = true,
                    observedAtEpochMillis = System.currentTimeMillis()),
                savedProfiles = emptyList(), onOpenLocal = {}, onOpenServer = {}, onBack = {})
        } } }
        val exact = serverEnvironmentLabel(scope)
        val details = "Details for Big Archive on $exact"
        // The summary is a first-fold status line ABOVE the transfer cards,
        // preserving its live-only caveats rather than duplicating it below.
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("1 transfer · Live ↓", substring = true).fetchSemanticsNodes().size == 1
        }
        val summaryTop = rule.onNodeWithText("1 transfer · Live ↓", substring = true)
            .getUnclippedBoundsInRoot().top
        val rowTop = rule.onNodeWithContentDescription(details).getUnclippedBoundsInRoot().top
        assertTrue("Transfer totals are above the first card", summaryTop < rowTop)
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription(details))
        rule.onNodeWithContentDescription(details).assertExists()
        assertTrue("row shows the short profile origin beside its colour",
            rule.onAllNodesWithText("ian @ box.example", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue("the RPC path is not repeated in the row",
            rule.onAllNodesWithText(exact, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }
}
