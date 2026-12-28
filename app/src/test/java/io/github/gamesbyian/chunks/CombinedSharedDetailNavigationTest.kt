package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Combined navigation must open read-only details for exact environment+hash.
 * Saved listings have no owning signed-in UI, no command executor and no
 * capability probe; they still deserve an honest useful detail view.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi")
class CombinedSharedDetailNavigationTest {
    @get:Rule val rule = createComposeRule()

    // Server rows stay hidden until the screen's privacy evidence is read on
    // Dispatchers.IO, which is not a Compose idling resource: under load the
    // first scroll can run before any row exists (local full-suite run,
    // 2026-11-15: 6-item list, no rows). Wait for the row; assertions unchanged.
    private fun awaitFirstRow(text: String) {
        rule.waitUntil(15_000) {
            runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text)) }.isSuccess
        }
    }
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hash = "a".repeat(40)
    private val connectedScope = "https://source.example/rutorrent2/RPC2\u0000ian"
    private val savedScope = "https://source.example/rutorrent3/RPC2\u0000ian"
    private val savedId = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverId(
        savedScope.substringBefore('\u0000'), "ian").value
    private val savedLabel = "Instance three"
    private val connected = RemoteTransfer(hash, "Instance two download", 2048, 1024,
        true, "/two", 0, null)
    private val saved = RemoteTransfer(hash, "Instance three download", 4096, 2048,
        false, "/three", null, 55)

    @Test fun sameHashOnTwoProfilesShowsTheCorrectOwningDetailsWithoutCommands() {
        CombinedViewPreferences(context).save(UnifiedTransferQuery())
        val requests = AtomicInteger(0)
        val commands = mutableListOf<String>()
        val lifecycle = CombinedServerLifecycle(
            begin = { commands += "leased"; false },
            settled = { commands += "settled" },
            setStarted = { _, _ -> commands += "mutated"; LifecycleOutcome.Verified(true) },
            probe = { commands += "probed"; error("No implicit server probing") }
        )
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2f)) {
                ChunksTheme {
                    Surface {
                        CombinedTransfersScreen(
                            server = CombinedServerSource(connectedScope, listOf(connected),
                                false, true, System.currentTimeMillis(), lifecycle),
                            savedProfiles = listOf(CombinedSavedProfile(savedId,
                                savedLabel, savedScope, listOnly = {
                                    requests.incrementAndGet()
                                    listOf(saved)
                                })),
                            onOpenLocal = {}, onOpenServer = {}, onBack = {})
                    }
                }
            }
        }

        val connectedName = serverEnvironmentLabel(connectedScope)
        awaitFirstRow("Instance two download")
        // Exercise the real touch-coordinate path at 200% text with
        // the compact floating Back-to-top control from merged #681.
        val savedDetails = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.$savedId.$hash")
        rule.onNode(savedDetails and hasContentDescription("Details for Instance two download", substring = true),
            useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithContentDescription("Details for Instance two download on $connectedName")
            .performScrollTo().performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
        // Details names its client by the short compact origin (identity-first Details design).
        rule.onNodeWithText(compactServerLabel(connectedScope).removePrefix("Remote · ")).assertExists()
        rule.onNodeWithText("Instance two download").assertExists()
        rule.onNodeWithText("Instance three download").assertDoesNotExist()
        rule.onNodeWithText("Exact infohash: $hash").assertDoesNotExist()
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
        rule.onNodeWithText("Exact infohash: $hash").performScrollTo().assertExists()
        rule.onNodeWithText("Download rate: 0 B/s").assertExists()
        rule.onNodeWithText("Upload rate: not reported").assertExists()
        rule.onNodeWithText("Start and stop: Capability has not been checked recently for this exact client.")
            .performScrollTo().assertExists()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        // Open detail never changed filter, login, selection or underlying engine.
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasTestTag(ChunksSemantics.TRANSFERS_FILTER_SORT))
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_FILTER_SORT).performScrollTo().performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Filter transfers"))
        rule.onNodeWithText("Filter transfers").assertExists()

        // The other saved profile is restored read-only without a tap.
        rule.waitUntil(10_000) { requests.get() == 1 }
        rule.waitForIdle()
        rule.onNode(hasScrollToIndexAction())
            .performScrollToNode(hasText("Instance three download"))
        rule.onNode(savedDetails and hasContentDescription("Details for Instance three download", substring = true),
            useUnmergedTree = true).assertExists()
        rule.onNodeWithContentDescription(
            "Details for Instance three download on Remote · $savedLabel")
            .performScrollTo().performClick()
        rule.onNodeWithText(savedLabel).assertExists()
        rule.onNodeWithText("Instance three download").assertExists()
        rule.onNodeWithText("Instance two download").assertDoesNotExist()
        rule.onNodeWithText("Exact infohash: $hash").assertDoesNotExist()
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
        rule.onNodeWithText("Exact infohash: $hash").performScrollTo().assertExists()
        rule.onNodeWithText("Download rate: not reported").assertExists()
        rule.onNodeWithText("Upload rate: 55 B/s").assertExists()
        // A saved profile is read-only here: no switch to signed-in server list.
        // Any owning-list action, whatever the (now short) client label: none for saved-only.
        rule.onNode(androidx.compose.ui.test.SemanticsMatcher("Open <client> transfers") { node ->
            node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }
                .orEmpty().any { it.text.startsWith("Open ") && it.text.endsWith(" transfers") }
        }).assertDoesNotExist()
        rule.onNodeWithText("Capabilities in this client").performScrollTo().assertExists()
        assertEquals("One automatic read-only saved-list fetch, no replay", 1, requests.get())
        assertTrue("Details never mutate, probe or start the local device engine", commands.isEmpty())
        assertNull(LocalEngineHolder.current())
    }

    @Test fun staleSourceCanOpenLastKnownDetailsButCannotImplyCurrentState() {
        CombinedViewPreferences(context).save(UnifiedTransferQuery())
        rule.setContent {
            ChunksTheme { Surface {
                CombinedTransfersScreen(
                    server = CombinedServerSource(connectedScope, listOf(connected),
                        stale = true, fullView = true, observedAtEpochMillis = System.currentTimeMillis()),
                    savedProfiles = emptyList(), onOpenLocal = {}, onOpenServer = {}, onBack = {})
            } }
        }
        val origin = serverEnvironmentLabel(connectedScope)
        awaitFirstRow("Instance two download")
        rule.onNodeWithContentDescription("Details for Instance two download on $origin")
            .performScrollTo().performClick()
        rule.onNodeWithText("The last transfer observation is out of date.", substring = true)
            .assertExists()
        rule.onNodeWithText("Instance two download").assertExists()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasText("Client status", substring = true))
        rule.onNodeWithText("Client status", substring = true).performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasText(origin + ": Out of date, showing last list · 1 transfers"))
        rule.onNodeWithText(origin + ": Out of date, showing last list · 1 transfers").assertExists()
    }
}
