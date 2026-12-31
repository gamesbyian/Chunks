package io.github.gamesbyian.chunks

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CombinedSavedServersTest {
    // The queued v2 dispatcher resumes IO results on the test scheduler. The
    // legacy unconfined rule can resume on an IO worker while the tap handler
    // is still adding another profile's loading state, losing a map update.
    @get:Rule val rule = createComposeRule()
    private val scopeA = "https://a.example/RPC2\u0000ann"
    private val scopeB = "https://b.example/RPC2\u0000bob"
    private fun id(scope: String) = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverId(
        scope.substringBefore('\u0000'), scope.substringAfter('\u0000')).value
    private val calls = AtomicInteger(0)

    private fun revealText(text: String) {
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
    }
    private fun discloseSourceStatus() {
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasText("Client status", substring = true))
        rule.onNodeWithText("Client status", substring = true).performClick()
    }
    private fun refreshOtherSavedServers() {
        // The privacy-policy read also runs outside the Compose test clock.
        // Require its actual entry point before sending one explicit refresh.
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Refresh other saved remote clients")
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Refresh other saved remote clients").performScrollTo().performClick()
    }

    /**
     * Identity changes may be shown as disconnected, privacy-locked or
     * reconnect-required. This test protects the invariant, not one wording:
     * exactly this saved slot has zero rows and may never claim Live.
     */
    private fun hiddenSavedSlot(name: String): Boolean =
        rule.onAllNodes(
            hasText(name + ":", substring = true) and
                hasText("· 0 transfers", substring = true)
        ).fetchSemanticsNodes().isNotEmpty() &&
            rule.onAllNodesWithText(name + ": Live", substring = true)
                .fetchSemanticsNodes().isEmpty()

    private fun show(profiles: List<CombinedSavedProfile>) = rule.setContent {
        ChunksTheme { Surface(color = ChunksColors.Background) {
            CombinedTransfersScreen(server = null, savedProfiles = profiles, onOpenLocal = {},
                onOpenServer = null, onBack = {})
        } }
    }

    /**
     * UX "Restore connections": every other saved profile's inventory is read
     * automatically (read-only, once per exact identity) so its chip count and
     * rows appear without a bottom-of-list tap. Failures stay isolated per source.
     */
    @Test fun restoresOtherSavedServersAutomaticallyReadOnlyAndReportsFailures() {
        // Dispatcher.IO work does not participate in the Compose test clock.
        // Count loader completion separately from its main-thread UI apply:
        // a heavily loaded runner must never pass because one read finished
        // while the second was still queued, or fail with an opaque combined
        // timeout that obscures which asynchronous boundary was delayed.
        val completedReads = AtomicInteger(0)
        show(listOf(
            CombinedSavedProfile(id(scopeA), "ann @ a.example/RPC2", scopeA) {
                try {
                    calls.incrementAndGet()
                    listOf(RemoteTransfer("a".repeat(40), "Linux ISO", 100, 100, true, "/d", 0, 5))
                } finally {
                    completedReads.incrementAndGet()
                }
            },
            CombinedSavedProfile(id(scopeB), "bob @ b.example/RPC2", scopeB) {
                try {
                    calls.incrementAndGet()
                    throw java.net.ConnectException("refused")
                } finally {
                    completedReads.incrementAndGet()
                }
            }))
        // No tap: the privacy gate opens, then each profile is read once.
        // First qualify both real background callbacks. This wait is not a
        // UI assertion and does not use blocking CountDownLatch.await(), which
        // could starve Robolectric's main looper during Compose resumption.
        rule.waitUntil(15_000) { completedReads.get() == 2 }
        assertEquals("both saved servers fetched exactly once", 2, calls.get())
        discloseSourceStatus()
        // Then independently qualify both UI outcomes after their suspended
        // Dispatchers.IO continuations return to the composition.
        try {
            rule.waitUntil(15_000) {
                rule.onAllNodesWithText("Remote · ann @ a.example/RPC2: Live · 1 transfers")
                    .fetchSemanticsNodes().isNotEmpty() &&
                rule.onAllNodesWithText("Remote · bob @ b.example/RPC2: Could not load (connection refused) · 0 transfers")
                    .fetchSemanticsNodes().isNotEmpty()
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            // These are synthetic profiles. Preserve the actual rendered state
            // so a future failure distinguishes stale/locked/loading outcomes
            // from an offscreen lazy item or a delayed UI continuation.
            val ui = runCatching { rule.onRoot().printToString().take(12_000) }
                .getOrDefault("Semantics tree unavailable")
            throw AssertionError("Saved-server UI did not apply both completed reads. " +
                "calls=${calls.get()}, completedReads=${completedReads.get()}; " + ui, failure)
        }
        revealText("Linux ISO")
        rule.onNodeWithText("Linux ISO").assertExists()
        rule.onNodeWithText("Remote · ann @ a.example/RPC2: Live · 1 transfers").assertExists()
        rule.onNodeWithText("Remote · bob @ b.example/RPC2: Could not load (connection refused) · 0 transfers")
            .assertExists()
        rule.onNodeWithText("Refresh other saved remote clients").assertExists()
        // The failed source is not hammered and the healthy one is not
        // re-read early: still exactly one read each after settling.
        rule.waitForIdle()
        assertEquals("no automatic replay inside the refresh/backoff window", 2, calls.get())
        // A saved-only row opens read-only full Details without a command
        // or a misleading handoff to an unauthenticated owning list.
        rule.onNodeWithText("Open in its list").assertDoesNotExist()
        val action = "Details for Linux ISO on Remote · ann @ a.example/RPC2"
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            androidx.compose.ui.test.hasContentDescription(action))
        rule.onNodeWithContentDescription(action).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
        rule.onNodeWithText("This transfer is listed here for reference.", substring = true)
            .assertExists()
        // Any owning-list action, whatever the (now short) client label: none for saved-only.
        rule.onNode(androidx.compose.ui.test.SemanticsMatcher("Open <client> transfers") { node ->
            node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }
                .orEmpty().any { it.text.startsWith("Open ") && it.text.endsWith(" transfers") }
        }).assertDoesNotExist()
    }

    @Test fun lateReadFromPreviousAccountCannotPublishIntoReconfiguredServerSlot() {
        CombinedViewPreferences(androidx.test.core.app.ApplicationProvider
            .getApplicationContext<android.content.Context>()).save(io.github.gamesbyian.chunks.model.UnifiedTransferQuery())
        val sameSlot = id(scopeA)
        val pending = kotlinx.coroutines.CompletableDeferred<List<RemoteTransfer>>()
        val entered = java.util.concurrent.atomic.AtomicInteger(0)
        val oldCompleted = java.util.concurrent.atomic.AtomicInteger(0)
        var current by androidx.compose.runtime.mutableStateOf(
            CombinedSavedProfile(sameSlot, "Account slot", scopeA) {
                entered.incrementAndGet()
                try {
                    pending.await()
                } finally {
                    oldCompleted.incrementAndGet()
                }
            }
        )
        val newReads = java.util.concurrent.atomic.AtomicInteger(0)
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(server = null, savedProfiles = listOf(current),
                    onOpenLocal = {}, onOpenServer = null, onBack = {})
            } }
        }
        discloseSourceStatus()

        val name = "Remote · Account slot"
        // Automatic restore starts the first account's read without a tap.
        rule.waitUntil(5_000) { entered.get() == 1 }
        rule.runOnIdle {
            // Simulate a restored/edited profile retaining the same list slot
            // but switching the exact authenticated account behind it.
            current = CombinedSavedProfile(sameSlot, "Account slot", scopeB) {
                newReads.incrementAndGet()
                listOf(RemoteTransfer("b".repeat(40), "New account ISO",
                    2048, 1024, true, "/new"))
            }
        }
        rule.waitForIdle()
        pending.complete(listOf(RemoteTransfer("a".repeat(40),
            "Old account private payload", 100, 100, true, "/old")))
        rule.waitUntil(5_000) { oldCompleted.get() == 1 }
        // A stale completion may finish on another dispatcher. Even after it
        // has had time to return, the view stays unconnected to account A.
        rule.waitUntil(5_000) {
            hiddenSavedSlot(name)
        }
        rule.onNodeWithText("Old account private payload").assertDoesNotExist()
        // An edited account cannot inherit the saved environment ID of A.
        // Refuse both disclosure and fetching until account B has its own
        // independently verifiable ID; a hidden refresh button is intentional.
        rule.onNodeWithText("Refresh other saved remote clients").assertDoesNotExist()
        assertEquals("A mismatched saved identity cannot fetch B", 0, newReads.get())

        rule.runOnIdle {
            // Authorized replacement: the environment ID now matches B.
            current = CombinedSavedProfile(id(scopeB), "Account slot", scopeB) {
                newReads.incrementAndGet()
                listOf(RemoteTransfer("b".repeat(40), "New account ISO",
                    2048, 1024, true, "/new"))
            }
        }
        // The verified replacement is restored automatically, exactly once.
        rule.waitUntil(5_000) {
            newReads.get() == 1 &&
                rule.onAllNodesWithText(name + ": Live · 1 transfers")
                    .fetchSemanticsNodes().isNotEmpty()
        }
        revealText("New account ISO")
        rule.onNodeWithText("New account ISO").assertExists()
        rule.onNodeWithText("Old account private payload").assertDoesNotExist()
        // Returning to the first identity must not resurrect an earlier reply.
        // It is restored by one FRESH read of that identity (empty here), never
        // by replaying the abandoned request or reusing B's rows.
        rule.runOnIdle {
            current = CombinedSavedProfile(sameSlot, "Account slot", scopeA) {
                entered.incrementAndGet()
                emptyList()
            }
        }
        rule.waitUntil(5_000) {
            entered.get() == 2 &&
                rule.onAllNodesWithText(name + ": Live · 0 transfers").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("New account ISO").assertDoesNotExist()
        rule.onNodeWithText("Old account private payload").assertDoesNotExist()
        assertEquals("No silent read of the new account", 1, newReads.get())
        assertEquals("Exactly one fresh read of the restored identity, no replay", 2, entered.get())
    }

    @Test fun failedRefreshImmediatelyInvalidatesOldLiveSnapshotWithoutDeletingRows() {
        val row = RemoteTransfer("a".repeat(40), "Cached Linux", 100, 80, true, "/d")
        val good = SavedServerListing(listOf(row), observedAtEpochMillis = 10_000)
        assertFalse(savedListingIsStale(good, now = 10_010))
        assertTrue("A backwards device clock must not leave a listing live indefinitely",
            savedListingIsStale(good, now = 9_999))
        assertTrue(savedListingIsStale(good.copy(loading = true), now = 10_010))
        val failed = good.copy(error = "connection refused")
        assertTrue("A failed fresh retry cannot leave a cached server marked Live",
            savedListingIsStale(failed, now = 10_010))
        val source = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.server(
            io.github.gamesbyian.chunks.model.EnvironmentId(id(scopeA)),
            failed.transfers, connected = true,
            stale = savedListingIsStale(failed, now = 10_010),
            locked = false, fullView = true, observedAtEpochMillis = failed.observedAtEpochMillis)
        assertEquals(io.github.gamesbyian.chunks.model.EnvironmentAvailability.STALE,
            source.availability)
        assertEquals("Cached Linux", source.transfers.single().displayName)
        assertFalse(source.canClaimCompleteLiveInventory)
    }

    @Test fun failedRefreshShowsLastKnownRowsAsStaleInsteadOfLive() {
        var attempts = 0
        val label = "Remote · ann @ a.example/RPC2"
        show(listOf(CombinedSavedProfile(id(scopeA), "ann @ a.example/RPC2", scopeA) {
            attempts++
            if (attempts == 1)
                listOf(RemoteTransfer("a".repeat(40), "Cached Linux", 100, 80, true, "/d"))
            else throw java.net.ConnectException("refused")
        }))
        discloseSourceStatus()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText(label + ": Live · 1 transfers").fetchSemanticsNodes().isNotEmpty()
        }
        refreshOtherSavedServers()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText(label + ": Refresh failed (connection refused), showing last list · 1 transfers")
                .fetchSemanticsNodes().isNotEmpty()
        }
        revealText("Cached Linux")
        rule.onNodeWithText("Cached Linux").assertExists()
        assertEquals(2, attempts)
    }

    @Test fun profileWithoutVerifiableScopeStaysLockedAndIsNeverFetched() {
        show(listOf(CombinedSavedProfile(id(scopeA), "ann @ a.example/RPC2", aliasScope = null) {
            calls.incrementAndGet(); emptyList()
        }))
        discloseSourceStatus()
        // Disclosure updates Compose state asynchronously. Wait for the same
        // required locked status to appear, without opening or fetching an
        // unverifiable profile. This remains a negative authorization test.
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Remote · ann @ a.example/RPC2: Locked, open it to unlock · 0 transfers")
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Remote · ann @ a.example/RPC2: Locked, open it to unlock · 0 transfers").assertExists()
        rule.onNodeWithText("Refresh other saved remote clients").assertDoesNotExist()
        rule.waitForIdle()
        assertEquals("an unverifiable profile is never read, even automatically", 0, calls.get())
    }
    @Test fun tappingOneSavedProfileLoadsOnlyItsExactReadOnlyScopeAfterPrivacy() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        CombinedViewPreferences(context).save(io.github.gamesbyian.chunks.model.UnifiedTransferQuery())
        val refresh = RemoteInventoryRefreshStore(context)
        val previous = refresh.read()
        assertTrue(refresh.saveReviewed(previous, RemoteInventoryRefresh.MANUAL))
        try {
            val readsA = AtomicInteger(0)
            val readsB = AtomicInteger(0)
            val profileA = CombinedSavedProfile(id(scopeA), "Shared label", scopeA) {
                readsA.incrementAndGet()
                listOf(RemoteTransfer("a".repeat(40), "A only", 100, 50, false, "/a", 0, 0))
            }
            val profileB = CombinedSavedProfile(id(scopeB), "Shared label", scopeB) {
                readsB.incrementAndGet()
                listOf(RemoteTransfer("b".repeat(40), "B only", 100, 70, false, "/b", 0, 0))
            }
            var requested by mutableStateOf<String?>(null)
            rule.setContent {
                ChunksTheme { Surface(color = ChunksColors.Background) {
                    CombinedTransfersScreen(server = null,
                        savedProfiles = listOf(profileA, profileB),
                        onOpenLocal = {}, onOpenServer = null, onBack = {},
                        scopeFocusRequest = requested,
                        onScopeFocusConsumed = { requested = null })
                } }
            }
            assertEquals("Saved scopes are never queried merely by mounting Transfers", 0, readsA.get())
            assertEquals(0, readsB.get())
            rule.runOnIdle { requested = profileB.id }
            rule.waitUntil(15_000) { readsB.get() == 1 }
            assertEquals("Same-label unrelated principal must remain unread", 0, readsA.get())
            assertEquals(1, readsB.get())
            // The compact list no longer renders the old "Viewing: Server" banner.
            // Wait for the exact selected profile's inventory row instead.
            rule.waitUntil(15_000) {
                rule.onAllNodesWithText("B only").fetchSemanticsNodes().isNotEmpty()
            }
            revealText("B only")
            rule.onNodeWithText("B only").assertExists()
            assertEquals(0, readsA.get())
            // Forged/forgotten IDs never read either alternate saved principal.
            rule.runOnIdle { requested = "not-a-saved-profile" }
            rule.waitForIdle()
            assertEquals(0, readsA.get())
            assertEquals(1, readsB.get())
        } finally {
            assertTrue(refresh.saveReviewed(RemoteInventoryRefresh.MANUAL, previous))
        }
    }

}
