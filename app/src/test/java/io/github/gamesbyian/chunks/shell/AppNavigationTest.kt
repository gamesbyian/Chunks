package io.github.gamesbyian.chunks.shell

import androidx.compose.runtime.mutableStateOf
import io.github.gamesbyian.chunks.Section
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNavigationTest {
    private val catalog = CatalogNavigationState()
    private val nav = AppNavigation(mutableStateOf(Section.COMBINED), mutableStateOf(emptyList()),
        mutableStateOf(false), mutableStateOf(false), mutableStateOf(false), catalog)

    @Test fun aToolReturnsToItsOpenerAndGivesItsButtonFocusOnTheLocalDevice() {
        nav.openTool(Section.SEEDING, Section.OPTIONS)
        nav.openTool(Section.ROUTING, Section.SEEDING)
        nav.leaveTool()
        assertEquals(Section.SEEDING, nav.section)
        assertNull(catalog.localReturnFocus)
        nav.leaveTool()
        assertEquals(Section.OPTIONS, nav.section)
        assertEquals("SEEDING", catalog.localReturnFocus)
        assertTrue(nav.screensBehind.isEmpty())
    }

    @Test fun aClientScreenOpenedByTheServerListReturnsThere() {
        nav.section = Section.NAMES
        nav.leaveClientScreen()
        assertEquals(Section.TRANSFERS, nav.section)
    }

    @Test fun localBackReturnsToAllClientsOnlyWhenItCameFromThere() {
        nav.openLocalFromCombined()
        nav.leaveLocal()
        assertEquals(Section.COMBINED, nav.section)
        nav.leaveLocal()
        assertEquals(Section.LOCAL, nav.section)
    }

    @Test fun allClientsBackLeadsToWhereItWasOpenedFrom() {
        nav.showClientFromConnections("server:a")
        nav.backFromCombined(serverConnected = true)
        assertEquals(Section.SERVER, nav.section)
        nav.showAllClientsFromLocal()
        nav.backFromCombined(serverConnected = true)
        assertEquals(Section.LOCAL, nav.section)
        nav.showAllClientsFromServer()
        nav.backFromCombined(serverConnected = true)
        assertEquals(Section.TRANSFERS, nav.section)
        nav.showAllClientsFromServer()
        nav.backFromCombined(serverConnected = false)
        assertEquals(Section.LOCAL, nav.section)
    }

    @Test fun focusingOneClientSpendsAnEarlierShowAllRequest() {
        nav.showAllClientsFromLocal()
        nav.showClientOfAddedTransfer(EnvironmentId("server:a"))
        assertEquals(catalog.showAllEnvironmentsRevision, catalog.consumedShowAllEnvironmentsRevision)
        assertEquals("server:a", catalog.savedProfileCatalogFocus)
        nav.backFromCombined(serverConnected = false)
        assertEquals(Section.SERVER, nav.section)
        nav.showClientOfAddedTransfer(EnvironmentSnapshots.LOCAL)
        nav.backFromCombined(serverConnected = true)
        assertEquals(Section.LOCAL, nav.section)
    }

    @Test fun theFooterKnowsARetapOfTheListInFront() {
        assertTrue(nav.footerTransfers())
        catalog.combinedDetailsVisible = true
        assertFalse(nav.footerTransfers())
        nav.openTool(Section.SEEDING, Section.COMBINED)
        assertFalse(nav.footerTransfers())
        nav.openTool(Section.SEEDING, Section.COMBINED)
        nav.footerConnections()
        assertEquals(Section.SERVER, nav.section)
        assertTrue(nav.screensBehind.isEmpty())
    }
}
