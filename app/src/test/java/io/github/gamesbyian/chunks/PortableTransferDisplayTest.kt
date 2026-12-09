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

    @Test fun importDoesNotChangeTheViewUntilAppliedAndKeepsCurrentClientScope() {
        var applied: UnifiedTransferQuery? = null
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            PortableTransferDisplayControls(current) { applied = it }
        } } }
        rule.onNodeWithText("Transfer display preferences").performClick()
        rule.onNode(hasText("Display preferences text") and hasSetTextAction())
            .performScrollTo().performTextReplacement(PortableTransferDisplay.export(wanted))
        rule.onNodeWithText("Review display import").performScrollTo().performClick()
        rule.onNodeWithText("Roomy rows", substring = true).assertExists()
        assertNull(applied)
        rule.onNodeWithText("Apply display preferences").performScrollTo().performClick()
        assertEquals(PortableTransferDisplay.applyTo(current, wanted), applied)
        assertEquals(current.scope, applied?.scope)
        assertEquals(current.search, applied?.search)
        assertEquals(current.filter, applied?.filter)
        assertEquals(current.environmentOrder, applied?.environmentOrder)
    }
}
