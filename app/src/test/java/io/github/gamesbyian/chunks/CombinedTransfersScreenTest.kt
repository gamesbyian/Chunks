package io.github.gamesbyian.chunks

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CombinedTransfersScreenTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val aliasScope = "https://box.example/rutorrent2/plugins/httprpc/action.php\u0000ian"
    private val otherScope = "https://other.example/RPC2\u0000seed"
    private val other = CombinedSavedProfile(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverId(
        "https://other.example/RPC2", "seed").value, "seed @ other.example/RPC2", otherScope)
    private val rows = listOf(
        RemoteTransfer("1".repeat(40), "Big Archive", 900, 900, true, "/d", 0, 10),
        RemoteTransfer("2".repeat(40), "Small Episode", 10, 5, false, "/d", null, null))

    // Wrapped scope/filter/sort groups can push rows below the first lazy viewport.
    // Reveal actual list items before tapping; never depend on initial composition.
    // The saved view preference loads off the main thread (not an idling
    // resource) and can recompose the list mid-scroll (CI foundation
    // 41888303641 attempt 1). Retry the scroll until the list settles; the
    // assertions that follow are unchanged.
    private fun reveal(matcher: androidx.compose.ui.test.SemanticsMatcher) {
        rule.waitUntil(10_000) {
            runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(matcher) }.isSuccess
        }
    }
    private fun revealText(text: String) = reveal(hasText(text, substring = true))
    // A touch click can miss when the list re-lays out between lookup and injection
    // (full-suite v2 run, 2026-11-15: the panel stayed "Client status · 3 sources").
    // Toggle by its semantic action, then wait until it reports itself expanded.
    private fun openEnvironmentStatus() {
        rule.onNodeWithText("Client status", substring = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Hide client status").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun revealDescription(description: String) = reveal(hasContentDescription(description))
    private fun openFilters() {
        reveal(hasText("Search names or hashes"))
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_FILTER_SORT)
            .performScrollTo().assertIsDisplayed().performClick()
    }
    private fun openBatch() {
        reveal(hasText("Search names or hashes"))
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS)
            .performScrollTo().assertIsDisplayed().performClick()
    }

    private val commands = ArrayList<Pair<String, Boolean>>()
    private var settles = 0
    // A synthetic Any() token is no longer enough to offer authenticated
    // lifecycle controls. Use a genuinely transport-scoped adapter for the
    // positive presentation-only Details case. No network is contacted.
    private val verifiedRemote = RTorrentRemote(RemoteCredentials(
        aliasScope.substringBefore('\u0000'), "ian", "dummy"))
    private val gate = CombinedServerLifecycle(begin = { true }, settled = { settles++ },
        setStarted = { hash, on -> commands += hash to on;
            io.github.gamesbyian.chunks.rpc.LifecycleOutcome.Verified(on) },
        ownerSession = verifiedRemote)

    private fun show(stale: Boolean = false, observedAtEpochMillis: Long = System.currentTimeMillis(),
        authenticatedSession: Any? = null) = rule.setContent {
        ChunksTheme { Surface(color = ChunksColors.Background) {
            CombinedTransfersScreen(
                server = CombinedServerSource(aliasScope, rows, stale = stale, fullView = true,
                    observedAtEpochMillis = observedAtEpochMillis, lifecycle = gate,
                    authenticatedSession = authenticatedSession),
                savedProfiles = listOf(other), onOpenLocal = {}, onOpenServer = {}, onBack = {})
        } }
    }

    @Test fun interruptedDocumentNoticeAloneShowsSourcePanelWithoutAnyAdd() {
        var addReviews = 0
        rule.setContent {
            ChunksTheme {
                Surface(color = ChunksColors.Background) {
                    CombinedTransfersScreen(
                        server = null,
                        savedProfiles = emptyList(),
                        onOpenLocal = { addReviews++ },
                        onOpenServer = null,
                        onBack = {},
                        enableFirstRunWelcome = true,
                        showNavigationFooter = false,
                        sharedTorrentError = INTERRUPTED_DOCUMENT_REVIEW
                    )
                }
            }
        }
        revealText(INTERRUPTED_DOCUMENT_REVIEW)
        rule.onNodeWithText(INTERRUPTED_DOCUMENT_REVIEW).assertIsDisplayed()
        assertEquals("A restored source notice must not dispatch Add", 0, addReviews)
    }

    @Test fun cardTitleSitsBesideArtworkAndProgressSpansBeneathIt() {
        show()
        revealText("Big Archive")
        val artwork = rule.onAllNodesWithTag("combined-card-artwork", useUnmergedTree = true)
            .fetchSemanticsNodes().minBy { it.boundsInRoot.top }.boundsInRoot
        val progress = rule.onAllNodesWithTag("combined-card-progress", useUnmergedTree = true)
            .fetchSemanticsNodes().minBy { it.boundsInRoot.top }.boundsInRoot
        assertTrue("Progress starts below the artwork and uses the full card width",
            progress.top >= artwork.bottom && progress.left <= artwork.left)
        assertTrue("Both artwork and progress must have measured width",
            progress.width > 0f && artwork.width > 0f)
        assertTrue("Artwork should be taller than the old 40dp thumbnail (against a 20dp bar)",
            artwork.height > progress.height * 3f)
    }

    @Test fun defaultCombinedTransfersDefersSearchAndSortUntilRequested() {
        show()
        rule.onNodeWithText("Search names or hashes").assertExists()
        rule.onNodeWithText("Change sort & grouping", substring = true).assertDoesNotExist()
        openFilters()
        revealText("Search names or hashes")
        rule.onNodeWithText("Change sort & grouping", substring = true).assertExists()
        assertTrue(commands.isEmpty())
    }

    @Test fun freshCanonicalWelcomeRoutesAddAndConnectionsWithoutInventoryChrome() {
        var add = 0
        var connections = 0
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(
                    server = null, savedProfiles = emptyList(),
                    onOpenLocal = {}, onOpenServer = null, onBack = {},
                    onConnections = { connections++ },
                    enableFirstRunWelcome = true,
                    onWelcomeAdd = { add++ },
                    showNavigationFooter = false
                )
            } }
        }
        rule.waitUntil(15_000) {
            rule.onAllNodesWithTag(ChunksSemantics.WELCOME_HEADING).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag(ChunksSemantics.WELCOME_HEADING).assertExists()
        rule.onNodeWithText("Search names or hashes").assertDoesNotExist()
        rule.onNodeWithText("All clients").assertDoesNotExist()
        rule.onNodeWithText("Batch & tools").assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.WELCOME_ADD).performClick()
        rule.onNodeWithText("Connections").performClick()
        assertEquals(1, add)
        assertEquals(1, connections)
        assertTrue("first-run welcome never writes torrents", commands.isEmpty())
    }

    @Test fun vaultOnlyRememberedRemoteDoesNotMasqueradeAsFreshInstall() {
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(
                    server = null, savedProfiles = emptyList(),
                    onOpenLocal = {}, onOpenServer = null, onBack = {},
                    enableFirstRunWelcome = true,
                    hasRememberedRemoteLogin = true,
                    showNavigationFooter = false
                )
            } }
        }
        // A verified old account may still be in the encrypted vault before
        // its roster becomes readable. Preserve the truthful catalog/offline
        // presentation, even when local engine inventory is genuinely empty.
        rule.onNodeWithTag(ChunksSemantics.WELCOME_HEADING).assertDoesNotExist()
        rule.onNodeWithText("Search names or hashes").assertExists()
        // The redundant visible "Transfers" heading is removed (root-header design); the
        // canonical Transfers browser is identified by its stable tag and pane title.
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_SCREEN).assertExists()
        assertTrue("vault-only browse must not issue rTorrent writes", commands.isEmpty())
    }

    @Test fun explicitAllEnvironmentsClearsPriorSavedProfileViewWithoutRpcCommand() {
        val currentId = requireNotNull(io.github.gamesbyian.chunks.model.EnvironmentSnapshots
            .serverIdOfAliasScope(aliasScope)).value
        var pendingFocus by mutableStateOf<String?>(currentId)
        var showAllRevision by androidx.compose.runtime.mutableLongStateOf(0L)
        var consumedRevision by androidx.compose.runtime.mutableLongStateOf(0L)
        var mounted by mutableStateOf(true)
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                if (mounted) CombinedTransfersScreen(
                    server = CombinedServerSource(aliasScope, rows, stale = false,
                        fullView = true, observedAtEpochMillis = System.currentTimeMillis(),
                        lifecycle = gate),
                    savedProfiles = listOf(other),
                    onOpenLocal = {}, onOpenServer = {}, onBack = {},
                    scopeFocusRequest = pendingFocus,
                    onScopeFocusConsumed = { pendingFocus = null },
                    showAllEnvironmentsRevision =
                        showAllRevision.takeIf { it > consumedRevision } ?: 0L,
                    onShowAllEnvironmentsConsumed = { delivered ->
                        consumedRevision = maxOf(consumedRevision, delivered)
                    }
                )
            } }
        }
        openFilters()
        revealText("Show all transfers")
        rule.onNodeWithText("Show all transfers").assertExists()
        rule.runOnIdle { showAllRevision++ }
        rule.waitUntil(15_000) {
            rule.onAllNodesWithText("Show all transfers").fetchSemanticsNodes().isEmpty()
        }
        revealText("Big Archive")
        revealText("Small Episode")
        rule.waitUntil(15_000) { consumedRevision == showAllRevision }
        // Reenter via an exact saved profile after an earlier explicit All tap.
        // The old counter must not replay and defeat this new view-only request.
        rule.runOnIdle { mounted = false }
        rule.waitForIdle()
        rule.runOnIdle {
            pendingFocus = currentId
            mounted = true
        }
        openFilters()
        revealText("Show all transfers")
        assertTrue("old All request must stay consumed on remount", consumedRevision == showAllRevision)
        assertTrue("view scope reset can never dispatch an rTorrent mutation", commands.isEmpty())
    }

    @Test fun rootTransfersTapClosesFullDetailsWithoutIssuingLifecycleCommand() {
        var catalogRevision by mutableStateOf(0L)
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(
                    server = CombinedServerSource(aliasScope, rows, stale = false,
                        fullView = true, observedAtEpochMillis = System.currentTimeMillis(),
                        lifecycle = gate),
                    savedProfiles = listOf(other),
                    onOpenLocal = {}, onOpenServer = {}, onBack = {},
                    returnToCatalogRevision = catalogRevision
                )
            } }
        }
        val details = "Details for Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(details)
        rule.onNodeWithContentDescription(details).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
        rule.runOnIdle { catalogRevision++ }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertDoesNotExist()
        assertTrue("returning to Transfers is read-only", commands.isEmpty())
    }

    @Test fun detailFocusResolvesExactServerAndHashWithoutLifecycleCommands() {
        show()
        val origin = serverEnvironmentLabel(aliasScope)
        val details = "Details for Big Archive on " + origin
        revealDescription(details)
        rule.onNodeWithContentDescription(details).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
        rule.onNodeWithText(compactServerLabel(aliasScope).removePrefix("Remote · ")).assertExists()
        rule.onNodeWithText("Exact infohash:", substring = true).assertDoesNotExist()
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
        rule.onNodeWithText("Exact infohash: " + "1".repeat(40)).performScrollTo().assertExists()
        assertTrue("read-only details must not issue lifecycle commands", commands.isEmpty())
    }

    @Test fun compactRowOpensFullDetailsWithoutInlineExpansionOrMutation() {
        show()
        val label = serverEnvironmentLabel(aliasScope)
        val action = "Details for Big Archive on " + label
        revealDescription(action)
        rule.onNodeWithContentDescription(action).assertExists()
        rule.onNodeWithText("All details").assertDoesNotExist()
        rule.onNodeWithText("Open in its list").assertDoesNotExist()
        // The first tap opens the dedicated, exact-account Details destination.
        rule.onNodeWithContentDescription(action).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
        rule.onNodeWithText("900 B", substring = true).assertExists()
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
        rule.onNodeWithText("Open " + compactServerLabel(aliasScope).removePrefix("Remote · ") +
            " transfers").assertExists()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS).performClick()
        revealDescription(action)
        rule.onNodeWithContentDescription(action).assertExists()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertDoesNotExist()
        assertTrue("Details navigation cannot issue lifecycle commands", commands.isEmpty())
    }

    @Test fun signedInDetailsOffersItsOneStartStopAndSendsNothingUntilItIsTapped() {
        show(authenticatedSession = verifiedRemote)
        val action = "Details for Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(action)
        rule.onNodeWithContentDescription(action).performClick()
        rule.onNode(SemanticsMatcher.expectValue(
            SemanticsProperties.PaneTitle, "Transfer details")).assertExists()
        assertTrue("Opening Details sends nothing", commands.isEmpty())
        startStop().performScrollTo().assertIsEnabled().performClick()
        // This client cannot be reached. The outcome is said here, naming the client and not its RPC address.
        val client = compactServerLabel(aliasScope).removePrefix("Remote · ") + ":"
        rule.waitUntil(20_000) { rule.onAllNodes(hasText(client, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("httprpc", substring = true).assertDoesNotExist()
        assertTrue("an unreachable client is never sent the command", commands.isEmpty())
    }

    private fun startStop() = rule.onNode(SemanticsMatcher("Details Start or Stop") { node ->
        node.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }.orEmpty()
            .any { it.startsWith("Start Big Archive") || it.startsWith("Stop Big Archive") }
    })

    @Test fun unsignedInDetailsNeverOffersAnAuthenticatedLifecycleReview() {
        show()
        val action = "Details for Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(action)
        rule.onNodeWithContentDescription(action).performClick()
        startStop().assertIsNotEnabled()
        assertTrue("A read-only saved or disconnected profile must never issue a command",
            commands.isEmpty())
    }

    @Test fun staleOrUnauthenticatedDetailsCannotOfferLifecycleReview() {
        show(stale = true, authenticatedSession = Any())
        val action = "Details for Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(action)
        rule.onNodeWithContentDescription(action).performClick()
        startStop().assertIsNotEnabled()
        assertTrue(commands.isEmpty())
    }

    @Test fun lifecycleReviewScrollIndexTracksEachOptionalDisclosure() {
        assertEquals(3, combinedBatchItemIndex(false, false, false))
        assertEquals(2, combinedBatchItemIndex(false, false, false, headerVisible = false))
        assertEquals(4, combinedBatchItemIndex(true, false, false))
        assertEquals(6, combinedBatchItemIndex(false, true, false))
        assertEquals(7, combinedBatchItemIndex(false, true, true))
        assertEquals(8, combinedBatchItemIndex(true, true, true))
    }

    @Test fun compactClientChipsHideAndRestoreOneEnvironmentWithoutChangingCommandAuthority() {
        show()
        val serverName = serverEnvironmentLabel(aliasScope)
        val showing = hasContentDescription("Showing " + serverName, substring = true)
        reveal(showing)
        rule.onNode(showing).performClick()
        rule.onNodeWithText("Big Archive").assertDoesNotExist()
        val hidden = hasContentDescription("Hidden: " + serverName, substring = true)
        reveal(hidden)
        rule.onNode(hidden).performClick()
        val action = "Details for Big Archive on " + serverName
        revealDescription(action)
        rule.onNodeWithContentDescription(action).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
        assertTrue("Scope selection never executes a lifecycle command", commands.isEmpty())
    }

    @Test fun localOnlyCatalogKeepsExplicitRecoveryWhenNativeEngineIsAbsent() {
        // A user-selected local-only filter must stay manageable even with
        // zero native jobs: it is not a pristine first-install state.
        CombinedViewPreferences(context).save(
            io.github.gamesbyian.chunks.model.UnifiedTransferQuery(
                scope = EnvironmentViewScope.Only(
                    setOf(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL))))
        // A view filter must never start the local device engine. If there are no
        // rows, provide an explicit entry to the existing device controls.
        var openedDevice = 0
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(
                    server = null, savedProfiles = emptyList(),
                    onOpenLocal = { openedDevice++ }, onOpenServer = null,
                    onBack = {})
            } }
        }
        if (LocalEngineHolder.current() == null) {
            openFilters()
            revealText("Device transfer controls")
            rule.onNodeWithText("Device transfer controls").performClick()
            assertEquals(1, openedDevice)
        }
        assertTrue("Scope selection or recovery navigation sent no remote commands", commands.isEmpty())
    }

    @Test fun localEmptyCopyRequiresAuthoritativeCurrentInventory() {
        assertEquals("No transfers on this device yet. Review a torrent to add one.",
            localOnlyEmptyInventoryMessage(true))
        assertEquals("No verified transfer list is available yet. Saved transfers restore stopped " +
            "when Local Device access is available.",
            localOnlyEmptyInventoryMessage(false))
    }

    @Test fun localOnlyEmptyCatalogOffersReviewWithoutStartingOrGuessingInventory() {
        // Explicitly narrowed scope preserves recovery and pending-restore
        // warnings rather than showing the unrelated fresh-install Welcome.
        CombinedViewPreferences(context).save(io.github.gamesbyian.chunks.model.UnifiedTransferQuery(
            scope = EnvironmentViewScope.Only(
                setOf(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL))))
        assertNull("Fixture must not silently start the local device engine", LocalEngineHolder.current())
        var addReviews = 0
        var localControls = 0
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(
                    server = null, savedProfiles = emptyList(),
                    onOpenLocal = { localControls++ }, onOpenServer = null,
                    onAddToLocal = { addReviews++ }, onBack = {},
                    enableFirstRunWelcome = true, onWelcomeAdd = { addReviews++ })
            } }
        }
        // A deliberately narrowed empty view is neither fresh-install proof
        // nor permission to infer a current native inventory. Recover scope
        // explicitly, then use the same Welcome/Add callback as all entries.
        revealText("No transfers to show in this view.")
        rule.onNodeWithText("No transfers to show in this view.",
            substring = true).assertExists()
        revealText("Show all transfers")
        rule.onNodeWithText("Show all transfers").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag(ChunksSemantics.WELCOME_HEADING).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag(ChunksSemantics.WELCOME_ADD).performClick()
        assertEquals(1, addReviews)
        assertEquals(0, localControls)
        assertNull("Review navigation does not start the native engine", LocalEngineHolder.current())
        assertTrue("Review navigation does not issue lifecycle commands", commands.isEmpty())
    }

    @Test fun corruptSavedDetailIdentityCannotResolveOrGuessAnEnvironment() {
        assertNull(restoreCombinedDetailTarget(null))
        assertNull(restoreCombinedDetailTarget(emptyList()))
        assertNull(restoreCombinedDetailTarget(listOf("server-one")))
        assertNull(restoreCombinedDetailTarget(listOf("server-one", "1".repeat(40), "extra")))
        assertNull(restoreCombinedDetailTarget(listOf("server-one", "garbage")))
        val exact = restoreCombinedDetailTarget(listOf("server-one", "A".repeat(40)))
        assertEquals("server-one", exact?.environment?.value)
        assertEquals("a".repeat(40), exact?.infoHash)
    }

    @Test fun showsEveryEnvironmentHonestlyWithoutStartingTheLocalEngine() {
        show()
        rule.onNodeWithText("All clients").assertExists()
        // Ordinary list presentation is compact; source-by-source proof is available on request.
        rule.onNodeWithText("On this device: Engine not running", substring = true).assertDoesNotExist()
        rule.onRoot().captureRoboImage("build/chunks-visual/combined-compact-first-viewport.png")
        revealText("Client status")
        openEnvironmentStatus()
        // Lazy rows below the fold are composed only after scrolling to them.
        fun seen(text: String) {
            rule.onNode(androidx.compose.ui.test.hasScrollToIndexAction())
                .performScrollToNode(androidx.compose.ui.test.hasText(text))
            rule.onAllNodesWithText(text)[0].assertExists()
        }
        seen("On this device: Engine not running; open transfers on this device · 0 transfers")
        seen("Remote · seed @ other.example/RPC2: Not connected · 0 transfers")
        seen(serverEnvironmentLabel(aliasScope) + ": Live · 2 transfers")
        // The one-line header gives counts and truthful live rates; precise
        // excluded-source counts depend on which environments are connected.
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasText("2 transfers · Live ↓", substring = true))
        rule.onNodeWithText("2 transfers · Live ↓", substring = true).assertExists()
        seen("Big Archive")
        seen("Sharing")
        seen("100%")
        seen("10 B/s")
        seen("Small Episode")
        seen("Stopped")
        seen("50%")
        seen("Ratio not reported")
        rule.onRoot().captureRoboImage("build/chunks-visual/combined-all.png")
        // A read-only view must not bring up the local device engine for a remote-only user.
        assertNull(LocalEngineHolder.current())
    }

    @Test fun sortDirectionScopeAndGroupingPersistAcrossReopen() {
        show()
        openFilters()
        revealText("Change sort & grouping")
        rule.onNodeWithText("Change sort & grouping", substring = true).performClick()
        revealText("Size")
        rule.onNodeWithText("Size").performClick()
        // Isolate selection persistence from the subsequent reverse click:
        // failing here means Size itself was not committed, while failure
        // below isolates the reverse action or its saved readback.
        rule.waitUntil(10_000) {
            val saved = CombinedViewPreferences(context).load()
            saved.sortKey == UnifiedSortKey.SIZE &&
                saved.direction == UnifiedSortDirection.DESCENDING
        }
        // Expanded Add controls move Reverse below the viewport. Deliver a real visible
        // pointer click rather than silently tapping an off-screen lazy node.
        revealDescription("Sorted by Size, Largest first. Reverse order")
        rule.onNodeWithContentDescription("Sorted by Size, Largest first. Reverse order")
            .assertIsDisplayed().performClick()
        // Click delivery and recomposition may finish in separate Robolectric
        // frames. Observe the *actual committed preference* with a bounded
        // deadline, rather than equating scheduler idleness with persistence.
        rule.waitUntil(10_000) {
            CombinedViewPreferences(context).load().direction == UnifiedSortDirection.ASCENDING
        }
        // The persisted sort choice is the source of truth, including after
        // lazy row recycling. The compact summary must disclose the new order.
        assertEquals(UnifiedSortDirection.ASCENDING, CombinedViewPreferences(context).load().direction)
        // Both the direction control and the compact summary include "Smallest first".
        // Require the exact visible summary to avoid an ambiguous multiple-node selector,
        // while preserving independent persisted ASCENDING readback above.
        val directionSummary = "Hide sort & grouping · Size · Smallest first · Together"
        revealText(directionSummary)
        rule.onNodeWithText(directionSummary).assertExists()
        // Refinement is already disclosed; use the existing exact-source scope controls.
        // The view chip shows the compact unique origin; the group heading below
        // retains the exact address-bearing label.
        // Toggle row: hide the device and the other saved server, leaving only this server.
        val exactServerId = requireNotNull(
            io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverIdOfAliasScope(aliasScope))
        val otherId = io.github.gamesbyian.chunks.model.EnvironmentId(other.id)
        val persisted = CombinedViewPreferences(context)
        reveal(hasContentDescription("Showing " + LOCAL_ENVIRONMENT_LABEL, substring = true))
        rule.onNodeWithContentDescription("Showing " + LOCAL_ENVIRONMENT_LABEL, substring = true).performClick()
        rule.waitUntil(10_000) {
            (persisted.load().scope as? EnvironmentViewScope.Only)?.ids ==
                setOf(exactServerId, otherId)
        }
        // Client chips live in a horizontally scrolling row. After hiding
        // Local, the saved server may be clipped beyond the 411dp viewport.
        // Reveal the actual chip before tapping; a clipped center tap must
        // never be mistaken for a committed scope preference.
        rule.onNodeWithContentDescription("Showing Remote · " + other.label, substring = true)
            .performScrollTo().assertIsDisplayed().performClick()
        rule.waitUntil(10_000) {
            persisted.load().scope == EnvironmentViewScope.Only(setOf(exactServerId))
        }
        rule.onNodeWithText("On this device: Engine not running; open transfers on this device · 0 transfers").assertDoesNotExist()
        // The exact row remains visible after the scope/filter change; the
        // header totals may be refreshed asynchronously by inventory polling.
        val exact = "Details for Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(exact)
        rule.onNodeWithContentDescription(exact).assertExists()
        revealText("Group by client")
        rule.onNodeWithContentDescription("Group by client").assertExists().performClick()
        revealText(serverEnvironmentLabel(aliasScope) + " · 2 shown")
        rule.onNodeWithText(serverEnvironmentLabel(aliasScope) + " · 2 shown").assertExists()
        val saved = CombinedViewPreferences(context).load()
        assertEquals(UnifiedSortKey.SIZE, saved.sortKey)
        assertEquals(UnifiedSortDirection.ASCENDING, saved.direction)
        assertTrue(saved.scope is EnvironmentViewScope.Only)
        assertEquals(1, (saved.scope as EnvironmentViewScope.Only).ids.size)
        assertTrue(saved.groupByEnvironment)
        revealText("Group by transfer status")
        rule.onNodeWithContentDescription("Group by transfer status").performClick()
        rule.waitUntil(10_000) { persisted.load().groupByStatus }
        assertFalse(persisted.load().groupByEnvironment)
        assertEquals(saved.scope, persisted.load().scope)
        assertEquals(saved.sortKey, persisted.load().sortKey)
        revealDescription(exact)
        rule.onNodeWithContentDescription(exact).assertExists()
    }

    @Test fun clearSearchRestoresAllMatchesWithoutChangingSelectedEnvironments() {
        show()
        val originalScope = CombinedViewPreferences(context).load().scope
        rule.onNodeWithText("Search names or hashes").assertExists()
        openFilters()
        revealText("Search names or hashes")
        rule.onNodeWithText("Search names or hashes").performTextInput("Small Episode")
        revealText("1 of 2 transfers")
        rule.onNodeWithText("1 of 2 transfers", substring = true).assertExists()
        revealText("A new download may be hidden by this search.")
        rule.onNodeWithText("A new download may be hidden by this search.", substring = true)
            .assertExists()
        // This 411dp Robolectric viewport has 16dp list padding on each side:
        // the field itself is 379dp and deliberately chooses the compact
        // TEXT-labelled Clear search action above the input (not a trailing
        // icon contentDescription). On a wider layout the icon is used. Both
        // variants must expose an accessible, 48dp-class real click target.
        val clearAction = hasText("Clear search") or hasContentDescription("Clear search")
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(clearAction)
        rule.onNode(clearAction).assertIsDisplayed()
        LazyComposeActions.activateOnce(rule, clearAction)
        val fullCount = SemanticsMatcher("unfiltered count for both transfers") { node ->
            node.config.getOrElseNullable(SemanticsProperties.Text) { null }
                ?.any { it.text.startsWith("2 transfers") } == true
        }
        reveal(fullCount)
        rule.onNode(fullCount).assertExists()
        rule.onNodeWithText("A new download may be hidden by this search.", substring = true)
            .assertDoesNotExist()
        assertEquals(originalScope, CombinedViewPreferences(context).load().scope)
        assertTrue("Viewing and clearing a search must issue no server lifecycle commands",
            commands.isEmpty())
    }

    @Test fun emptySearchHasOneTapRecoveryWithoutMutatingOrResettingSort() {
        CombinedViewPreferences(context).save(io.github.gamesbyian.chunks.model.UnifiedTransferQuery(
            sortKey = UnifiedSortKey.SIZE, direction = UnifiedSortDirection.ASCENDING))
        show()
        openFilters()
        revealText("Search names or hashes")
        rule.onNodeWithText("Search names or hashes").performTextInput("not-in-any-transfer")
        revealText("0 of 2 transfers")
        rule.onNodeWithText("0 of 2 transfers", substring = true).assertExists()
        revealText("A new download may be hidden by this search.")
        rule.onNodeWithText("A new download may be hidden by this search.", substring = true)
            .assertExists()
        revealText("Show all transfers")
        rule.onNodeWithText("Show all transfers").performClick()
        revealText("2 transfers")
        rule.onNodeWithText("2 transfers", substring = true).assertExists()
        // Rows below the recovery button are lazy and may not be composed yet.
        val viewport = rule.onNode(androidx.compose.ui.test.hasScrollToIndexAction())
        viewport.performScrollToNode(androidx.compose.ui.test.hasText("Big Archive"))
        revealText("Big Archive")
        rule.onNodeWithText("Big Archive").assertExists()
        viewport.performScrollToNode(androidx.compose.ui.test.hasText("Small Episode"))
        revealText("Small Episode")
        rule.onNodeWithText("Small Episode").assertExists()
        val recovered = CombinedViewPreferences(context).load()
        assertEquals(io.github.gamesbyian.chunks.model.UnifiedTransferFilter.ALL, recovered.filter)
        assertTrue(recovered.scope is EnvironmentViewScope.All)
        assertEquals(UnifiedSortKey.SIZE, recovered.sortKey)
        assertEquals(UnifiedSortDirection.ASCENDING, recovered.direction)
        assertTrue("View-only recovery must not issue Start/Stop", commands.isEmpty())
    }

    @Test fun entirelyHiddenFilteredSearchExplainsWhyAddMayNotAppear() {
        show()
        openFilters()
        revealText("Stopped")
        rule.onNodeWithText("Stopped").performClick()
        revealText("Search names or hashes")
        rule.onNodeWithText("Search names or hashes").performTextInput("Big Archive")
        revealText("0 of 2 transfers")
        rule.onNodeWithText("0 of 2 transfers", substring = true).assertExists()
        // Once both filter and search hide every row, the empty-view recovery
        // replaces the non-empty filter explanation. Assert the visible contract.
        revealText("No transfers to show in this view.")
        rule.onNodeWithText("No transfers to show in this view.", substring = true)
            .assertExists()
        revealText("Show all transfers")
        rule.onNodeWithText("Show all transfers").performClick()
        revealText("2 transfers")
        rule.onNodeWithText("2 transfers", substring = true).assertExists()
        assertTrue("Recovering an empty view never starts or stops anything", commands.isEmpty())
    }

    @Test fun combinedFilterIsAppliedToUnionAndPersistsForNextOpening() {
        show()
        openFilters()
        rule.onNodeWithText("Filter transfers").assertExists()
        rule.onNodeWithText("Stopped").performClick()
        revealText("Small Episode")
        rule.onNodeWithText("Small Episode").assertExists()
        rule.onNodeWithText("Big Archive").assertDoesNotExist()
        revealText("1 of 2 transfers")
        rule.onNodeWithText("1 of 2 transfers", substring = true).assertExists()
        revealText("A new download may be hidden by your filters.")
        rule.onNodeWithText("A new download may be hidden by your filters.", substring = true)
            .assertExists()
        assertEquals(io.github.gamesbyian.chunks.model.UnifiedTransferFilter.STOPPED,
            CombinedViewPreferences(context).load().filter)
        revealText("All transfers")
        rule.onNodeWithText("All transfers").performClick()
        revealText("Big Archive")
        rule.onNodeWithText("Big Archive").assertExists()
        rule.onNodeWithText("A new download may be hidden by your filters.", substring = true)
            .assertDoesNotExist()
        assertEquals(io.github.gamesbyian.chunks.model.UnifiedTransferFilter.ALL,
            CombinedViewPreferences(context).load().filter)
    }

    @Test fun staleServerListIsLabelledAsLastKnown() {
        show(stale = true)
        revealText("Client status")
        openEnvironmentStatus()
        // Expanded environment rows live in a LazyColumn and may be outside
        // the composed viewport. Reveal the exact row before asserting it.
        val staleLabel = serverEnvironmentLabel(aliasScope) +
            ": Out of date, showing last list · 2 transfers"
        revealText(staleLabel)
        rule.onNodeWithText(staleLabel).assertExists()
        // The first-fold count is recycled after scrolling. The expanded
        // source diagnostics must themselves explain what is out of date.
        revealText("Some clients are offline or out of date.")
        rule.onNodeWithText("Some clients are offline or out of date.",
            substring = true).assertExists()
    }

    @Test fun oldSignedInServerRowsRemainVisibleButAreNotLiveOrActionable() {
        show(observedAtEpochMillis = System.currentTimeMillis() -
            io.github.gamesbyian.chunks.model.EnvironmentSnapshots.SERVER_INVENTORY_FRESH_MS - 1)
        revealText("Client status")
        openEnvironmentStatus()
        // Expanded environment rows live in a LazyColumn and may be outside
        // the composed viewport. Reveal the exact row before asserting it.
        val staleLabel = serverEnvironmentLabel(aliasScope) +
            ": Out of date, showing last list · 2 transfers"
        revealText(staleLabel)
        rule.onNodeWithText(staleLabel).assertExists()
        openBatch()
        revealText("Select…")
        rule.onNodeWithText("Select…").performClick()
        val selectRow = "Select Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(selectRow)
        rule.onNodeWithContentDescription(selectRow).performClick()
        revealText("1 selected")
        rule.onNodeWithText("1 selected").performScrollTo()
        revealText("Stop…")
        rule.onNodeWithText("Stop…").performClick()
        revealText("Stop selected")
        rule.onNodeWithText("Stop selected").performClick()
        rule.onNodeWithText(serverEnvironmentLabel(aliasScope) +
            ": 1 not attempted (Transfer list is out of date; refresh first).").assertExists()
        assertTrue(commands.isEmpty())
        assertEquals("An expired inventory must never take the server lease", 0, settles)
    }

    @Test fun unsignedInSyntheticBatchCannotDispatchUnderARealServerIdentity() {
        show()
        openBatch()
        revealText("Select…")
        rule.onNodeWithText("Select…").performClick()
        val selectRow = "Select Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(selectRow)
        rule.onNodeWithContentDescription(selectRow).performClick()
        revealText("1 selected")
        rule.onNodeWithText("1 selected").performScrollTo().assertExists()
        revealText("Stop…")
        rule.onNodeWithText("Stop…").performClick()
        revealText("Stop 1 selected")
        rule.onNodeWithText("Stop 1 selected", substring = true).assertExists()
        rule.onNodeWithText(serverEnvironmentLabel(aliasScope) + ": 1", substring = true).assertExists()
        assertTrue("nothing runs before confirmation", commands.isEmpty())
        revealText("Stop selected")
        rule.onNodeWithText("Stop selected").performClick()
        revealText("Authenticated rTorrent account does not match this transfer")
        rule.onNodeWithText("Authenticated rTorrent account does not match this transfer",
            substring = true).assertExists()
        assertTrue("Unbound synthetic session never sends a remote Stop", commands.isEmpty())
        assertEquals("Unbound synthetic session never acquires a lease", 0, settles)
        rule.onRoot().captureRoboImage("build/chunks-visual/combined-batch-result.png")
    }

    @Test fun oldAccountBatchConfirmationCannotBeReusedForSameHashOnAnotherAccount() {
        CombinedViewPreferences(context).save(io.github.gamesbyian.chunks.model.UnifiedTransferQuery())
        val sessionA = Any()
        val sessionB = Any()
        val sourceA = CombinedServerSource(aliasScope, rows, stale = false, fullView = true,
            observedAtEpochMillis = System.currentTimeMillis(), lifecycle = gate,
            authenticatedSession = sessionA)
        val bCommands = mutableListOf<Pair<String, Boolean>>()
        var bSettles = 0
        val gateB = CombinedServerLifecycle(begin = { true }, settled = { bSettles++ },
            setStarted = { hash, on ->
                bCommands += hash to on
                io.github.gamesbyian.chunks.rpc.LifecycleOutcome.Verified(on)
            })
        var active by mutableStateOf(sourceA)
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(server = active, savedProfiles = emptyList(),
                    onOpenLocal = {}, onOpenServer = {}, onBack = {})
            } }
        }
        openBatch()
        revealText("Select…")
        rule.onNodeWithText("Select…").performClick()
        val selectRow = "Select Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(selectRow)
        rule.onNodeWithContentDescription(selectRow).performClick()
        revealText("Stop…")
        rule.onNodeWithText("Stop…").performClick()
        rule.onNodeWithText("Stop selected").assertExists()
        assertTrue(commands.isEmpty())
        rule.runOnIdle {
            active = CombinedServerSource(otherScope, rows, stale = false, fullView = true,
                observedAtEpochMillis = System.currentTimeMillis(), lifecycle = gateB,
                authenticatedSession = sessionB)
        }
        rule.onNodeWithText("Stop selected").assertDoesNotExist()
        rule.onNodeWithText("1 selected").assertDoesNotExist()
        rule.onNodeWithText("Select…").assertExists()
        assertTrue("No command may follow an account switch without a new review", commands.isEmpty())
        assertTrue(bCommands.isEmpty())

        // Reconnect to the same account also retires the new session's
        // selection even though both its hash and authenticated scope match.
        val otherLabel = serverEnvironmentLabel(otherScope)
        // The replacement account's privacy read can re-key the batch state.
        // Observe its exact row before starting a fresh selection.
        revealDescription("Big Archive on $otherLabel")
        LazyComposeActions.activateOnce(rule, hasText("Select…"))
        revealText("Done selecting")
        rule.onNodeWithText("Done selecting").assertExists()
        val otherRow = "Select Big Archive on $otherLabel"
        try {
            revealDescription(otherRow)
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            val selecting = rule.onAllNodesWithText("Done selecting").fetchSemanticsNodes().size
            val archiveRows = rule.onAllNodesWithText("Big Archive").fetchSemanticsNodes().size
            throw AssertionError("CHUNKS_SAFE_DIAG phase=replacement-selection-row selecting=$selecting displayed-rows=$archiveRows", timeout)
        }
        rule.onNodeWithContentDescription(otherRow).performClick()
        revealText("Stop…")
        rule.onNodeWithText("Stop…").performClick()
        rule.onNodeWithText("Stop selected").assertExists()
        rule.runOnIdle { active = active.copy(authenticatedSession = Any()) }
        rule.onNodeWithText("Stop selected").assertDoesNotExist()
        rule.onNodeWithText("Select…").assertExists()
        assertEquals(0, bSettles)
        assertTrue(bCommands.isEmpty())
    }

    @Test fun changedSavedAccountScopeRetiresPendingServerSelection() {
        CombinedViewPreferences(context).save(io.github.gamesbyian.chunks.model.UnifiedTransferQuery())
        var profile by mutableStateOf(other)
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(
                    server = CombinedServerSource(aliasScope, rows, stale = false, fullView = true,
                        observedAtEpochMillis = System.currentTimeMillis(), lifecycle = gate,
                        authenticatedSession = "live-session"),
                    savedProfiles = listOf(profile),
                    onOpenLocal = {}, onOpenServer = {}, onBack = {})
            } }
        }
        openBatch()
        revealText("Select…")
        rule.onNodeWithText("Select…").performClick()
        val selectRow = "Select Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(selectRow)
        rule.onNodeWithContentDescription(selectRow).performClick()
        revealText("Stop…")
        rule.onNodeWithText("Stop…").performClick()
        rule.onNodeWithText("Stop selected").assertExists()
        rule.runOnIdle {
            // Same saved roster slot, different authenticated endpoint/account.
            profile = profile.copy(aliasScope = "https://rotated.example/RPC2\u0000replacement")
        }
        rule.onNodeWithText("Stop selected").assertDoesNotExist()
        rule.onNodeWithText("1 selected").assertDoesNotExist()
        assertTrue(commands.isEmpty())
    }

    @Test fun connectionColourChoicePersistsAndRestoresWithoutChangingCommandScope() {
        val serverId = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverId(
            aliasScope.substringBefore('\u0000'), "ian")
        val stored = EnvironmentColourStore(context)
        val automatic = stored.ensure(listOf(
            io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, serverId)).hueOf(serverId)
        assertNotNull(automatic)
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                EnvironmentColourPreference(serverId, "Wood")
            } }
        }
        rule.onNodeWithContentDescription("Choose colour for Wood").performClick()
        rule.onNodeWithContentDescription("Wood colour Pink").performClick()
        rule.waitUntil(5_000) {
            stored.load().hueOf(serverId) == io.github.gamesbyian.chunks.model.EnvironmentHue.PINK
        }
        rule.onRoot().captureRoboImage("build/chunks-visual/connections-colours.png")
        rule.onNodeWithText("Restore automatic colour").performClick()
        rule.waitUntil(5_000) { stored.load().hueOf(serverId) == automatic }
        assertEquals(automatic, stored.load().hueOf(serverId))
        assertTrue(commands.isEmpty())
    }

    @Test fun allScopeChipOnlyAppearsWithFourOrMoreClients() {
        assertFalse(shouldShowAllEnvironmentChip(1))
        assertFalse(shouldShowAllEnvironmentChip(2))
        assertFalse(shouldShowAllEnvironmentChip(3))
        assertTrue(shouldShowAllEnvironmentChip(4))
        assertTrue(shouldShowAllEnvironmentChip(5))
    }

    @Test fun environmentCountLabelsDoNotClaimUnverifiedOrLockedZero() {
        val id = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
        assertEquals("?", environmentScopeCount(null))
        assertEquals("?", environmentScopeCount(
            io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot(
                id, io.github.gamesbyian.chunks.model.EnvironmentAvailability.LOCKED,
                false, null, emptyList())))
        assertEquals("?", environmentScopeCount(
            io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot(
                id, io.github.gamesbyian.chunks.model.EnvironmentAvailability.LIVE,
                false, null, emptyList())))
        assertEquals("0", environmentScopeCount(
            io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot(
                id, io.github.gamesbyian.chunks.model.EnvironmentAvailability.LIVE,
                true, 1720000000000L, emptyList())))
        val partial = listOf("a", "b").map { hash ->
            io.github.gamesbyian.chunks.model.UnifiedTransferObservation(
                io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
                    id, hash.repeat(40)),
                "A", "A", 120L, 0, false, 0L, 0L, 0)
        }
        assertEquals("2+", environmentScopeCount(
            io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot(
                id, io.github.gamesbyian.chunks.model.EnvironmentAvailability.STALE,
                false, 1720000000000L, partial)))
    }

    @Test fun rootTransfersReturnClosesDetailsWithoutLosingExactScopeOrViewPreferences() {
        val id = requireNotNull(
            io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverIdOfAliasScope(aliasScope))
        val selected = EnvironmentViewScope.Only(setOf(id))
        CombinedViewPreferences(context).save(
            io.github.gamesbyian.chunks.model.UnifiedTransferQuery(scope = selected))
        var returnRevision by androidx.compose.runtime.mutableLongStateOf(0L)
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                CombinedTransfersScreen(
                    server = CombinedServerSource(aliasScope, rows, stale = false,
                        fullView = true, observedAtEpochMillis = System.currentTimeMillis(),
                        lifecycle = gate),
                    savedProfiles = listOf(other),
                    showNavigationFooter = false,
                    returnToCatalogRevision = returnRevision,
                    onOpenLocal = {}, onOpenServer = null, onBack = {})
            } }
        }
        val details = "Details for Big Archive on " + serverEnvironmentLabel(aliasScope)
        revealDescription(details)
        rule.onNodeWithContentDescription(details).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
        // The parent root footer sends only a navigation revision. No Add,
        // Start/Stop, remote read or scope reset belongs to this action.
        rule.runOnIdle { returnRevision++ }
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag(ChunksSemantics.DETAILS_SCREEN).fetchSemanticsNodes().isEmpty()
        }
        // Ordinary scoped catalog stays compact. The read-only scope summary
        // remains available inside Filters, not as a top-of-list banner.
        openFilters()
        revealText("Viewing:")
        rule.onNodeWithText("Viewing:", substring = true).assertExists()
        assertEquals(selected, CombinedViewPreferences(context).load().scope)
        assertTrue("Root navigation issued no mutation", commands.isEmpty())
    }

}
