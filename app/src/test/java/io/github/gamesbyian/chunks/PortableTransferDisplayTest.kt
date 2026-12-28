package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PortableTransferDisplayTest {
    @get:Rule val rule = createComposeRule()

    private val remote = EnvironmentId("private-profile")
    private val local = EnvironmentId("other-private-profile")
    private val current = UnifiedTransferQuery(scope = EnvironmentViewScope.Only(setOf(remote)),
        search = "confidential search", filter = UnifiedTransferFilter.STOPPED, environmentOrder = listOf(remote, local))
    private val wanted = UnifiedTransferQuery(sortKey = UnifiedSortKey.SIZE, direction = UnifiedSortDirection.DESCENDING,
        groupByStatus = true, rowPresentation = TransferRowPresentation(true, setOf(TransferRowField.SIZE_BYTES),
            TransferRowDensity.ROOMY))

    @Test fun versionedExportRoundTripsOnlyDisplayValuesAndRefusesExtraAuthority() {
        val snapshot = PortableTransferDisplay.export(PortableTransferDisplay.applyTo(current, wanted))
        assertFalse(snapshot.contains("private-profile"))
        assertFalse(snapshot.contains(current.search))
        assertFalse(snapshot.contains(current.filter.name))
        assertEquals(wanted, PortableTransferDisplay.parse(snapshot.replace("\n", "\r\n")))
        assertNull(PortableTransferDisplay.parse(snapshot.replace("DISPLAY-V1", "DISPLAY-V2")))
        assertNull(PortableTransferDisplay.parse(snapshot.replace("*;", "${remote.value};")))
        assertNull(PortableTransferDisplay.parse(snapshot.replace(";ALL;", ";STOPPED;")))
        assertNull(PortableTransferDisplay.parse(snapshot.replace("SIZE_BYTES", "UNKNOWN_FIELD")))
        assertNull(PortableTransferDisplay.parse(snapshot + ";start"))
        assertNull(PortableTransferDisplay.parse("x".repeat(PortableTransferDisplay.MAX_CHARS + 1)))
    }

    /** Earlier versions left the size out for Standard, and everything else too for a plain display. */
    @Test fun textFromAnEarlierVersionStillMeansWhatItDid() {
        val head = "CHUNKS-TRANSFER-DISPLAY-V1\n*;NAME;ASCENDING;0;ALL"
        assertEquals(TransferRowPresentation(density = TransferRowDensity.STANDARD), PortableTransferDisplay.parse(head)?.rowPresentation)
        assertEquals(TransferRowPresentation(true, setOf(TransferRowField.SIZE_BYTES), TransferRowDensity.STANDARD),
            PortableTransferDisplay.parse("$head;1;SIZE_BYTES")?.rowPresentation)
        assertEquals(TransferRowDensity.COMPACT, PortableTransferDisplay.parse("$head;0;;COMPACT")?.rowPresentation?.density)
        // The list itself moves to the compact default, unless a size was chosen.
        assertEquals(TransferRowDensity.COMPACT, CombinedViewPreferences.decode("*;NAME;ASCENDING;0;ALL").rowPresentation.density)
        assertEquals(TransferRowDensity.ROOMY, CombinedViewPreferences.decode("*;NAME;ASCENDING;0;ALL;0;;ROOMY").rowPresentation.density)
    }

    @Test fun scopeTemplateCarriesNoAccountsAndNeedsEveryExactDestination() {
        val here = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
        val source = current.copy(scope = EnvironmentViewScope.Only(setOf(here, remote)), groupByEnvironment = true)
        val exported = requireNotNull(PortableViewScope.from(source)).encode()
        assertFalse(exported.contains("private-profile"))
        assertFalse(exported.contains("confidential"))
        val template = requireNotNull(PortableViewScope.parse(exported))
        assertNull(template.remap(wanted, emptySet()) { true })
        assertNull(template.remap(wanted, setOf(here)) { true })
        assertNull(template.remap(wanted, setOf(local)) { false })
        val mapped = requireNotNull(template.remap(wanted, setOf(local)) { true })
        assertEquals(EnvironmentViewScope.Only(setOf(local, here)), mapped.scope)
        assertEquals(UnifiedTransferFilter.STOPPED, mapped.filter)
        assertEquals(wanted.search, mapped.search)
        assertNull(PortableViewScope.parse(exported.replace("1,1,", "0,0,")))
        assertNull(PortableViewScope.parse(exported.replace("1,1,", "1,65,")))
        assertNull(PortableViewScope.parse(exported + ";remote"))
        assertNull(PortableViewScope.from(wanted))
    }

    @Test fun importWaitsForExplicitAccountMappingAndApply() {
        var applied: UnifiedTransferQuery? = null
        val text = requireNotNull(PortableViewScope.from(current)).encode()
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            PortableTransferDisplayControls(wanted, mapOf(local to "Receiving account"), { true }) { applied = it }
        } } }
        rule.onNodeWithText("Paste to here").performClick()
        rule.onNode(hasText("Display preferences text") and hasSetTextAction()).performTextReplacement(text)
        rule.onNodeWithText("Review display import").performScrollTo().performClick()
        rule.onNodeWithText("Receiving account").performScrollTo().performClick()
        rule.runOnIdle { assertNull(applied) }
        rule.onNodeWithText("Apply view to selected clients").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(EnvironmentViewScope.Only(setOf(local)), applied?.scope) }
    }

    @Test fun importDoesNotChangeTheViewUntilAppliedAndKeepsCurrentClientScope() {
        var applied: UnifiedTransferQuery? = null
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            PortableTransferDisplayControls(current) { applied = it }
        } } }
        rule.onNodeWithText("Paste to here").performClick()
        rule.onNode(hasText("Display preferences text") and hasSetTextAction())
            .performScrollTo().performTextReplacement(PortableTransferDisplay.export(wanted))
        rule.onNodeWithText("Review display import").performScrollTo().performClick()
        rule.onNodeWithText("Roomy cards", substring = true).assertExists()
        assertNull(applied)
        rule.onNodeWithText("Use display preferences").performScrollTo().performClick()
        assertEquals(PortableTransferDisplay.applyTo(current, wanted), applied)
        assertEquals(current.scope, applied?.scope)
        assertEquals(current.search, applied?.search)
        assertEquals(current.filter, applied?.filter)
        assertEquals(current.environmentOrder, applied?.environmentOrder)
    }
}
