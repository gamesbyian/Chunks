package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

/**
 * Which transfer's Details the list is showing. Only this read-only target is restored, never an in-flight command or
 * a batch selection.
 */
internal class CombinedDetailTarget(val state: MutableState<ArrayList<String>?>) {
    val key: UnifiedTransferKey? get() = restoreCombinedDetailTarget(state.value)

    fun open(key: UnifiedTransferKey) { state.value = arrayListOf(key.environment.value, key.storedIdentity()) }

    fun open(key: UnifiedTransferKey, section: DetailsSection) {
        DetailsShortcut.open(key, section)
        open(key)
    }

    fun close() { state.value = null }

    /** A swipe or spoken action on a row. Removal is asked beside the card; the others open their part of Details. */
    fun openReview(row: UnifiedTransferObservation, review: TransferRowReview, swiped: SwipedRow, removal: RemovalHost) {
        if (review == TransferRowReview.REMOVE) {
            // Asks beside the card, in the place of its swipe actions, so the list keeps its place.
            TransferRemovals.dismiss(row.key)
            swiped.value = rowKeyText(row.key)
            removal.ask(row.key, true)
            return
        }
        if (review == TransferRowReview.MOVE) TransferRowReviewRequest.open(row.key, review)
        open(row.key, if (review == TransferRowReview.MOVE) DetailsSection.COPY else DetailsSection.SHARE)
    }
}

/** The target with its return to the list: from Back, and when the catalog is asked for again. */
@Composable
internal fun rememberCombinedDetailTarget(returnToCatalogRevision: Long, visibilityChanged: (Boolean) -> Unit): CombinedDetailTarget {
    val state = rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    val target = remember(state) { CombinedDetailTarget(state) }
    LaunchedEffect(returnToCatalogRevision) { if (returnToCatalogRevision > 0L) target.close() }
    val shown = target.key
    LaunchedEffect(shown) { visibilityChanged(shown != null) }
    BackHandler(shown != null) { target.close() }
    return target
}

internal class CombinedBatchViewControls {
    var selecting by mutableStateOf(false)
    var findingFiles by mutableStateOf(false)
    var fileSelection by mutableStateOf<Set<UnifiedTransferKey>>(emptySet())
    var selected by mutableStateOf<Set<UnifiedTransferKey>>(emptySet())
    var batchRunning by mutableStateOf(false)
    var batchResult by mutableStateOf<List<String>>(emptyList())
    var quickRunning by mutableStateOf<UnifiedTransferKey?>(null)
    /** [quickRunning] is a file check rather than a Start or Stop. */
    var quickRecheck by mutableStateOf(false)
    var quickResults by mutableStateOf<Map<UnifiedTransferKey, List<String>>>(emptyMap())
    val filePriority = SelectedFilePriorityRun()
    val idle get() = !batchRunning && quickRunning == null
    val offersActions get() = selected.isNotEmpty() || !idle || batchResult.isNotEmpty()

    /** Leaves both ways of choosing cards. Runs nothing. */
    fun leave() {
        selecting = false
        selected = emptySet()
        findingFiles = false
        fileSelection = emptySet()
    }

    /** The toolbar's one tap in and out. Going out drops the selection and the last result, and runs nothing. */
    fun toggleSelecting() {
        val on = !selecting
        leave()
        selecting = on
        batchResult = emptyList()
    }
}
