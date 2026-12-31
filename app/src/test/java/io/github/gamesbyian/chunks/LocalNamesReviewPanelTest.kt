package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.AliasReviewPlanner
import io.github.gamesbyian.chunks.model.AliasReviewWrite
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Local Device batch list names: exact v1, v2 and hybrid identities; Chunks-only labels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalNamesReviewPanelTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = context.getSharedPreferences("chunks_display_aliases_v1", Context.MODE_PRIVATE)
    private val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    private val hybrid = TorrentIdentity("a".repeat(40), "b".repeat(64)).encode()

    @Before fun before() { prefs.edit().clear().commit() }
    @After fun after() { prefs.edit().clear().commit() }

    private fun localAliasIdentity(identity: String) =
        isAliasIdentity(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, identity)

    @Test fun retiredNameReviewCannotSaveOrUndoItsBatch() {
        val store = TransferAliasStore(ApplicationProvider.getApplicationContext())
        val scope = "retired-name-review"
        val hash = "a".repeat(40)
        val writes = listOf(AliasReviewWrite(hash, "Original", "Renamed"))
        var checks = 0
        assertFalse(store.saveReviewedBatch(scope, writes, authorize = { ++checks == 1 }))
        assertNull(store.get(scope, hash))
        assertTrue(store.saveReviewedBatch(scope, writes))

        checks = 0
        assertFalse(store.undoReviewedBatch(scope, writes) { ++checks == 1 })
        assertEquals("Renamed", store.get(scope, hash))
        assertTrue(store.undoReviewedBatch(scope, writes))
    }

    @Test fun localIdentitiesAreAcceptedExactlyAndSavedAsReviewedBatchWithUndo() {
        assertTrue(localAliasIdentity("c".repeat(40)))
        assertTrue(localAliasIdentity("d".repeat(64)))
        assertTrue(localAliasIdentity(hybrid))
        assertFalse(localAliasIdentity("C".repeat(40)))
        assertFalse(localAliasIdentity("1:" + "a".repeat(40) + ":"))
        assertFalse(localAliasIdentity("not-a-hash"))
        val store = TransferAliasStore(context)
        val writes = listOf(AliasReviewWrite(hybrid, "Show.S01E01.1080p.mkv", "Show S01E01"),
            AliasReviewWrite("d".repeat(64), "Album.FLAC", "Album"))
        assertTrue("The remote default stays v1-only",
            runCatching { store.saveReviewedBatch(scope, writes.take(1)) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(store.saveReviewedBatch(scope, writes, ::localAliasIdentity))
        assertEquals("Show S01E01", store.get(scope, hybrid))
        assertEquals("Album", store.get(scope, "d".repeat(64)))
        assertFalse("Existing names are never replaced", store.saveReviewedBatch(scope, writes, ::localAliasIdentity))
        assertTrue(store.undoReviewedBatch(scope, writes))
        assertNull(store.get(scope, hybrid))
        // A staged Add label for the exact pair already names it; the batch refuses.
        val pair = TorrentIdentity("e".repeat(40), "f".repeat(64))
        assertTrue(store.stageMagnetAlias(pair, "Staged"))
        assertFalse(store.saveReviewedBatch(scope, listOf(AliasReviewWrite(pair.encode(), "x.mkv", "X")), ::localAliasIdentity))
    }

    @Test fun panelProposesReviewsAndSavesOnlySelectedNames() {
        val store = TransferAliasStore(context)
        store.save(scope, "9".repeat(40), "Already named")
        val transfers = listOf(
            LocalTransferStatus("1".repeat(40), "Celebrity.Jeopardy.S04E02.720p.HEVC.x265-MeGusta.mkv", LocalTransferState.SEEDING,
                false, 1_000_000, 10, 10, 0, 0, 0, "/d", null),
            LocalTransferStatus("2".repeat(40), "A.Movie.2024.1080p.mkv", LocalTransferState.SEEDING, false, 1_000_000, 10, 10, 0, 0, 0, "/d", null),
            LocalTransferStatus("9".repeat(40), "Other.Show.S01E01.720p.mkv", LocalTransferState.SEEDING, false, 1_000_000, 10, 10, 0, 0, 0, "/d", null))
        var changes = 0
        rule.setContent {
            ChunksTheme { Surface { androidx.compose.foundation.layout.Column(Modifier.verticalScroll(rememberScrollState())) {
                LocalNamesReviewPanel(transfers, stale = false, aliasStore = store, aliasRevision = changes) { changes++ }
            } } }
        }
        rule.onNodeWithText("Review transfer names on this device").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("2 suggestions on this page").fetchSemanticsNodes().isNotEmpty() }
        assertTrue("A named transfer is skipped", rule.onAllNodesWithText("Other.Show.S01E01.720p.mkv").fetchSemanticsNodes().isEmpty())
        rule.onNodeWithText("Review 0 selected").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Select proposed name for Celebrity.Jeopardy.S04E02.720p.HEVC.x265-MeGusta.mkv").performClick()
        rule.onNodeWithText("Review 1 selected").assertIsEnabled().performClick()
        rule.onNodeWithText("→ Celebrity Jeopardy S04E02").assertExists()
        rule.onNodeWithText("Save names").performClick()
        rule.waitUntil(5_000) { changes == 1 }
        assertEquals("Celebrity Jeopardy S04E02", store.get(scope, "1".repeat(40)))
        assertNull("Unselected proposals are never saved", store.get(scope, "2".repeat(40)))
        rule.onNodeWithText("Undo last batch (1)").performScrollTo().performClick()
        rule.waitUntil(5_000) { store.get(scope, "1".repeat(40)) == null }
        assertEquals(AliasReviewPlanner.MAX_REVIEW_ITEMS, 100)
    }

    @Test fun typedClientReviewBindsFullIdentitiesToOneProfileAndSurvivesDisposal() {
        val store = TransferAliasStore(context)
        val environment = EnvironmentId("a".repeat(64))
        val profile = ProtocolAliasScope.of(environment.value)
        val other = ProtocolAliasScope.of("b".repeat(64))
        val pair = TorrentIdentity("a".repeat(40), "b".repeat(64))
        val key = UnifiedTransferKey.verified(environment, pair)
        val rows = listOf(TransferNameRow(key, "Celebrity.Jeopardy.S04E02.720p.HEVC.x265-MeGusta.mkv"),
            TransferNameRow(UnifiedTransferKey.of(environment, "2".repeat(40)), "A.Movie.2024.1080p.mkv"))
        val state = TransferNamesReviewState()
        val stale = mutableStateOf(true)
        val shown = mutableStateOf(true)
        rule.setContent {
            val scope = rememberCoroutineScope()
            ChunksTheme { Surface { androidx.compose.foundation.layout.Column(Modifier.verticalScroll(rememberScrollState())) {
                if (shown.value) ClientNamesReviewPanel("Box", environment, profile, { rows }, stale.value, store, state, scope, 1L) { true }
            } } }
        }
        rule.onNodeWithText("Review transfer names on Box").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("2 suggestions on this page").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Select shown").performScrollTo().performClick()
        rule.onNodeWithText("Review 2 selected").assertIsNotEnabled()
        shown.value = false
        rule.waitForIdle()
        stale.value = false
        shown.value = true
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Review 2 selected").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Review 2 selected").performScrollTo().performClick()
        rule.onNodeWithText("Save names").performScrollTo().performClick()
        rule.waitUntil(5_000) { state.undoable.size == 2 }
        assertEquals("Celebrity Jeopardy S04E02", store.get(profile, key.storedIdentity()))
        assertNull("A single digest is not the pair", store.get(profile, pair.v1!!))
        assertNull(store.get(other, key.storedIdentity()))
        // A later edit makes the whole Undo refuse.
        assertTrue(store.save(profile, "2".repeat(40), "Edited"))
        rule.onNodeWithText("Undo last batch (2)").performScrollTo().performClick()
        rule.waitUntil(5_000) { state.undoable.isEmpty() }
        assertEquals("Celebrity Jeopardy S04E02", store.get(profile, key.storedIdentity()))
        assertEquals("Edited", store.get(profile, "2".repeat(40)))
    }
}
