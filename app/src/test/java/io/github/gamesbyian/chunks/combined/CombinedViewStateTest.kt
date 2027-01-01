package io.github.gamesbyian.chunks.combined

import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CombinedViewStateTest {
    private val saves = mutableListOf<UnifiedTransferQuery>()
    private val stored = UnifiedTransferQuery(sortKey = UnifiedSortKey.SIZE)
    private fun state(search: String = "", load: () -> UnifiedTransferQuery = { stored }) = CombinedViewState(search, load) { saves += it }
    private fun CombinedViewState.restored() = apply { runBlocking { restore { it() } } }

    @Test fun theSavedViewReturnsWithTheTextThatIsBeingSearched() {
        val view = state("ubuntu").restored()
        assertEquals(stored.copy(search = "ubuntu"), view.query)
        assertEquals(emptyList<UnifiedTransferQuery>(), saves)
    }

    @Test fun aSavedViewThatArrivesLateNeverReplacesAChoice() {
        val view = state()
        view.update(view.query.copy(sortKey = UnifiedSortKey.NAME))
        view.restored()
        assertEquals(UnifiedSortKey.NAME, view.query.sortKey)
    }

    @Test fun twoQuickChoicesBuildOnEachOther() {
        val view = state().restored()
        view.update(view.query.copy(sortKey = UnifiedSortKey.NAME))
        view.update(view.query.copy(direction = UnifiedSortDirection.DESCENDING))
        assertEquals(stored.copy(sortKey = UnifiedSortKey.NAME, direction = UnifiedSortDirection.DESCENDING), view.query)
        assertEquals(2, saves.size)
    }

    @Test fun searchTextIsReportedAndNeverCausesASave() {
        val view = state().restored()
        val heard = mutableListOf<String>()
        view.update(view.query.copy(search = "film")) { heard += it }
        view.update(view.query.copy(sortKey = UnifiedSortKey.NAME), saveView = false) { heard += it }
        assertEquals(listOf("film"), heard)
        assertEquals(emptyList<UnifiedTransferQuery>(), saves)
    }

    @Test fun anUnreadableViewLeavesThePresentOneAndCancellationIsPassedOn() {
        assertEquals(UnifiedTransferQuery(search = "a"), state("a") { error("damaged") }.restored().query)
        assertThrows(CancellationException::class.java) { state { throw CancellationException() }.restored() }
    }
}
