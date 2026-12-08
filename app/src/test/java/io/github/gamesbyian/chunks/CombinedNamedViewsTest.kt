package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferCatalog
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CombinedNamedViewsTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val exact = UnifiedTransferQuery(
        scope = EnvironmentViewScope.Only(setOf(EnvironmentId("a".repeat(64)))),
        search = "private search",
        filter = UnifiedTransferFilter.STOPPED,
        sortKey = UnifiedSortKey.PROGRESS,
        groupByEnvironment = true,
        rowPresentation = TransferRowPresentation(textOnly = true, fields = setOf(TransferRowField.SIZE_BYTES))
    )

    @Test fun twoViewsRoundTripWithoutSearchAndRemoveByReviewedIdentity() {
        val store = CombinedViewPreferences(context)
        assertTrue(store.saveNamed("Review account", exact))
        assertTrue(store.saveNamed("All live", UnifiedTransferQuery()))
        assertFalse(store.saveNamed(" review ACCOUNT ", UnifiedTransferQuery()))
        val reopened = CombinedViewPreferences(context)
        val views = reopened.namedViews()!!
        assertEquals(exact.copy(search = ""), views[0].query)
        assertEquals(UnifiedTransferQuery(), views[1].query)
        assertFalse(reopened.removeNamed(views[0].copy(query = UnifiedTransferQuery())))
        assertTrue(reopened.removeNamed(views[0]))
        assertEquals(listOf(views[1]), store.namedViews())
    }

    @Test fun savedViewReportUsesExactVisibleSettingsAndOmitsInternalScopeIdentifiers() {
        val store = CombinedViewPreferences(context)
        val name = "Cafe\u0301 stopped"
        assertTrue(store.saveNamed(name, exact))
        val saved = requireNotNull(store.namedViews()).single()
        assertTrue(store.setNamedPinned(saved, true))
        val pinned = requireNotNull(store.namedViews()).single()
        assertEquals(
            "$name\n1 selected client\nStopped\n" +
                "Progress · Least complete first · By client · Standard rows · Text-only rows · Exact size\nPinned",
            describeSavedTransferView(pinned)
        )
        assertEquals(exact.copy(search = ""), pinned.query)
        assertEquals(emptyList<CombinedViewPreferences.Named>(), store.namedCatalog()?.recent)
    }

    @Test fun statusGroupingPersistsAndKeepsStaleAndLockedRowsSeparate() {
        val store = CombinedViewPreferences(context)
        val query = exact.copy(groupByEnvironment = false, groupByStatus = true, search = "", filter = UnifiedTransferFilter.ALL)
        assertTrue(store.saveNamed("By status", query))
        assertEquals(query, CombinedViewPreferences(context).namedViews()?.single()?.query)
        val live = EnvironmentId("a".repeat(64))
        val stale = EnvironmentId("b".repeat(64))
        val locked = EnvironmentId("c".repeat(64))
        fun row(env: EnvironmentId, hash: String, title: String, started: Boolean?) = UnifiedTransferObservation(
            UnifiedTransferKey.of(env, hash.repeat(40)), title, title, 32, 1_000, started, 0, 0, 0
        )
        val stopped = row(live, "a", "Stopped", false)
        val unknown = row(live, "b", "Unknown", null)
        val earlier = row(stale, "a", "Earlier", false)
        val hidden = row(locked, "a", "Hidden", false)
        val snapshots = listOf(
            EnvironmentTransferSnapshot(live, EnvironmentAvailability.LIVE, true, 1, listOf(stopped, unknown)),
            EnvironmentTransferSnapshot(stale, EnvironmentAvailability.STALE, true, 1, listOf(earlier)),
            EnvironmentTransferSnapshot(locked, EnvironmentAvailability.LOCKED, true, 1, listOf(hidden))
        )
        assertEquals(mapOf("State unknown" to listOf(unknown), "Stopped" to listOf(stopped)),
            combinedStatusGroups(UnifiedTransferCatalog.query(snapshots, query)))
        val all = query.copy(scope = EnvironmentViewScope.All)
        val groups = combinedStatusGroups(UnifiedTransferCatalog.query(snapshots, all))
        assertEquals(listOf(earlier), groups["Status needs refresh"])
        assertFalse(groups.values.flatten().contains(hidden))
    }

    @Test fun choosingDensityAndUsingSavedViewKeepsTheExactClientAndFields() {
        val initial = exact.copy(search = "")
        var observed = initial
        rule.setContent {
            ChunksTheme {
                var query by remember { mutableStateOf(initial) }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CombinedRowPresentationControls(query.rowPresentation) {
                        query = query.copy(rowPresentation = it)
                        observed = query
                    }
                    CombinedNamedViewControls(query, scopeAvailable = { true }) {
                        query = it
                        observed = it
                    }
                }
            }
        }
        rule.onNodeWithText("Standard rows").performScrollTo().assertIsSelected()
        rule.onNodeWithText("Compact rows").performScrollTo().performClick().assertIsSelected()
        val dense = initial.copy(rowPresentation = initial.rowPresentation.copy(density = TransferRowDensity.COMPACT))
        rule.runOnIdle { assertEquals(dense, observed) }
        rule.onNodeWithText("Saved views").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("View name").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("View name").performScrollTo().performTextInput("Compact scope")
        rule.onNodeWithText("Save current view").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Use Compact scope").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Hide saved views").performScrollTo().performClick()
        rule.onNodeWithText("Roomy rows").performScrollTo().performClick().assertIsSelected()
        rule.onNodeWithText("Saved views").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Use Compact scope").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Use Compact scope").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Reopen Compact scope").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Compact rows").performScrollTo().assertIsSelected()
        rule.runOnIdle {
            assertEquals(dense, observed)
            val store = CombinedViewPreferences(context)
            assertEquals(dense, store.namedViews()?.single()?.query)
            val legacy = CombinedViewPreferences.encode(initial)
            assertEquals(initial, CombinedViewPreferences.decode(legacy))
            assertEquals(initial, CombinedViewPreferences.decode(legacy + ";FUTURE_DENSITY"))
        }
    }

    @Test fun invalidStoredScopeCannotBecomeAnAllClientsPreset() {
        val prefs = context.getSharedPreferences("chunks-combined-view-v1", Context.MODE_PRIVATE)
        val invalid = """[{"name":"Review","view":"invalid;NAME;ASCENDING;0;ALL"}]"""
        assertTrue(prefs.edit().putString("named-views-v1", invalid).commit())
        val store = CombinedViewPreferences(context)
        assertNull(store.namedViews())
        assertFalse(store.saveNamed("New", UnifiedTransferQuery()))
        assertEquals(invalid, prefs.getString("named-views-v1", null))
    }

    @Test fun savingDoesNotApplyAndUsingRestoresOnlyTheExplicitPreset() {
        var applied: UnifiedTransferQuery? = null
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CombinedNamedViewControls(exact, scopeAvailable = { true }, onUse = { applied = it })
                }
            }
        }
        rule.onNodeWithText("Saved views").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("View name").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("View name").performScrollTo().performTextInput("My stopped jobs")
        rule.onNodeWithText("Save current view").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Use My stopped jobs").fetchSemanticsNodes().isNotEmpty() }
        assertNull(applied)
        rule.onNodeWithText("Use My stopped jobs").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Reopen My stopped jobs").fetchSemanticsNodes().isNotEmpty() }
        rule.runOnIdle { assertEquals(exact.copy(search = ""), applied) }
    }

    @Test fun recentsUseImmutableIdentityAndClearIndependentlyOfSavedViewsAndPins() {
        val store = CombinedViewPreferences(context)
        val prefs = context.getSharedPreferences("chunks-combined-view-v1", Context.MODE_PRIVATE)
        val legacyQuery = CombinedViewPreferences.encode(exact)
        assertTrue(prefs.edit().putString("named-views-v1",
            """[{"name":"Original","view":"$legacyQuery"}]""").commit())
        val original = store.namedViews()!!.single()
        assertTrue(store.recordNamedUse(original))
        assertTrue(store.setNamedPinned(original, true))
        val pinned = store.namedCatalog()!!.recent.single()
        assertEquals(original.id, pinned.id)
        assertEquals(exact.copy(search = ""), pinned.query)
        assertTrue(pinned.pinned)

        repeat(6) { assertTrue(store.saveNamed("View $it", UnifiedTransferQuery())) }
        store.namedViews()!!.drop(1).forEach { assertTrue(store.recordNamedUse(it)) }
        val reopened = CombinedViewPreferences(context)
        assertEquals(listOf("View 5", "View 4", "View 3", "View 2", "View 1"),
            reopened.namedCatalog()!!.recent.map { it.name })
        assertTrue(store.recordNamedUse(pinned))
        assertTrue(store.removeNamed(pinned))
        assertTrue(store.saveNamed("Original", exact))
        val successor = reopened.namedViews()!!.last()
        assertNotEquals(original.id, successor.id)
        assertFalse(store.recordNamedUse(pinned))
        assertFalse(store.setNamedPinned(pinned, true))
        assertFalse(reopened.namedCatalog()!!.recent.any { it.name == "Original" })

        assertTrue(store.setNamedPinned(successor, true))
        val before = reopened.namedViews()
        assertTrue(store.clearNamedRecents())
        assertTrue(reopened.namedCatalog()!!.recent.isEmpty())
        assertEquals(before, reopened.namedCatalog()!!.views)
    }

    @Test fun lockingExactScopeHidesPinnedAndRecentNamesAndClearingRetainsSavedView() {
        val store = CombinedViewPreferences(context)
        assertTrue(store.saveNamed("Exact client jobs", exact))
        assertTrue(store.saveNamed("All jobs", UnifiedTransferQuery()))
        val owned = store.namedViews()!!.first()
        assertTrue(store.setNamedPinned(owned, true))
        var unlocked by mutableStateOf(true)
        var applied: UnifiedTransferQuery? = null
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CombinedNamedViewControls(exact,
                        scopeAvailable = { it is EnvironmentViewScope.All || unlocked },
                        onUse = { applied = it })
                }
            }
        }
        rule.onNodeWithText("Saved views").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Use pinned Exact client jobs").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Use pinned Exact client jobs").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Reopen Exact client jobs").fetchSemanticsNodes().isNotEmpty() }
        rule.runOnIdle {
            assertEquals(exact.copy(search = ""), applied)
            unlocked = false
        }
        rule.onAllNodesWithText("Exact client jobs", substring = true).assertCountEquals(0)
        rule.onNodeWithText("Saved view unavailable").assertExists()
        rule.onNodeWithText("Use All jobs").assertExists()
        rule.onNodeWithText("Clear recent views").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Recent views cleared.").fetchSemanticsNodes().isNotEmpty() }
        rule.runOnIdle { unlocked = true }
        rule.onNodeWithText("Use pinned Exact client jobs").assertExists()
        rule.onAllNodesWithText("Reopen Exact client jobs").assertCountEquals(0)
        assertEquals(listOf(owned.id, store.namedViews()!!.last().id), store.namedViews()!!.map { it.id })
        assertTrue(store.namedViews()!!.first().pinned)
    }
}
