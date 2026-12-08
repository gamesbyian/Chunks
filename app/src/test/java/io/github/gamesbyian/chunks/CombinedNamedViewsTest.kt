package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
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
                    CombinedNamedViewControls(exact, onUse = { applied = it })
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
        assertEquals(exact.copy(search = ""), applied)
    }
}
