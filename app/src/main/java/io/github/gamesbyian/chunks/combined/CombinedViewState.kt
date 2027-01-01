package io.github.gamesbyian.chunks.combined

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.CombinedViewPreferences
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery

/**
 * The search, filters, sorting and client choice of the all-clients list. It owns the rule between what a person
 * chose now and the view that was saved earlier: a saved view that arrives late never replaces a choice.
 */
internal class CombinedViewState(
    search: String,
    private val load: () -> UnifiedTransferQuery,
    private val save: (UnifiedTransferQuery) -> Unit
) {
    var query by mutableStateOf(UnifiedTransferQuery(search = search))
        private set
    private var touched = false
    private var loaded = false

    /** Reads the saved view with [reading], off the main thread. An unreadable one leaves the present view alone. */
    suspend fun restore(reading: suspend (() -> UnifiedTransferQuery) -> UnifiedTransferQuery) {
        try {
            val saved = reading(load)
            query = CombinedViewPreferences.reconcileLoadedView(query, saved, touched).copy(search = query.search)
            loaded = true
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Unknown or unreadable persisted view cannot replace user input.
        }
    }

    /**
     * Shows [next]. The search text is never saved; [searched] hears when it changed. Callers read [query] when a
     * control is used, not when it was drawn, so that two quick taps build on each other.
     */
    fun update(next: UnifiedTransferQuery, saveView: Boolean = true, searched: (String) -> Unit = {}) {
        touched = true
        val viewChanged = saveView && (!loaded || next.copy(search = query.search) != query)
        if (next.search != query.search) searched(next.search)
        query = next
        // SharedPreferences publishes each navigation choice to memory in event order.
        if (viewChanged) save(next)
    }
}
