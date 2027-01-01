package io.github.gamesbyian.chunks.local

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import io.github.gamesbyian.chunks.LocalPane
import io.github.gamesbyian.chunks.OptionsCategory
import io.github.gamesbyian.chunks.category
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal class LocalOptionsNavigation(
    val search: MutableState<String>,
    val category: MutableState<OptionsCategory?>,
    val launchError: MutableState<String?>,
    private val returnQuery: MutableState<String>,
    private val indexScroll: MutableState<Int>,
    private val scroll: ScrollState,
    private val scope: CoroutineScope
) {
    private var collectionNamesPending = false
    /** When the action was first brought into view. Panels above it can still finish loading and push it away. */
    private var collectionNamesShownAt: Long? = null
    private var viewportCoordinates: LayoutCoordinates? = null

    fun showsIndex() = category.value == null || search.value.isNotBlank()

    fun requestCollectionNames() {
        collectionNamesPending = true
        collectionNamesShownAt = null
    }

    fun onViewportPlaced(coordinates: LayoutCoordinates) {
        viewportCoordinates = coordinates
    }

    fun onCollectionActionPlaced(coordinates: LayoutCoordinates) {
        if (!collectionNamesPending || category.value != OptionsCategory.DOWNLOADS || search.value.isNotBlank()) return
        val viewport = viewportCoordinates?.takeIf { it.isAttached } ?: return
        if (coordinates.size.height == 0 || viewport.size.height == 0) return
        val now = android.os.SystemClock.uptimeMillis()
        val shownAt = collectionNamesShownAt ?: now.also { collectionNamesShownAt = it }
        if (now - shownAt > COLLECTION_SETTLE_MS) { collectionNamesPending = false; return }
        // Use the measured action, including its position outside the clipped viewport.
        // Center it with room for the archive controls above it to finish loading.
        val actionCenter = coordinates.positionInRoot().y + coordinates.size.height / 2
        val viewportCenter = viewport.positionInRoot().y + viewport.size.height / 2
        val destination = scroll.value + (actionCenter - viewportCenter).toInt()
        if (destination.coerceIn(0, scroll.maxValue) == scroll.value) return
        scope.launch { scroll.scrollTo(destination.coerceIn(0, scroll.maxValue)) }
    }

    fun returnToIndex() {
        collectionNamesPending = false
        launchError.value = null
        category.value = null
        search.value = returnQuery.value
        scope.launch {
            androidx.compose.runtime.withFrameNanos { }
            scroll.scrollTo(indexScroll.value)
        }
    }

    fun openCategory(target: OptionsCategory, resetScroll: Boolean = true) {
        collectionNamesPending = false
        launchError.value = null
        indexScroll.value = scroll.value
        returnQuery.value = search.value
        search.value = ""
        category.value = target
        if (resetScroll) scope.launch { scroll.scrollTo(0) }
    }

    private companion object { const val COLLECTION_SETTLE_MS = 1_000L }
}

/** Search stays attached to the caller-provided state when Local is reached through Combined. */
@Composable
internal fun rememberLocalOptionsNavigation(
    pane: LocalPane,
    scroll: ScrollState,
    scope: CoroutineScope,
    searchOverride: MutableState<String>?,
    categoryOverride: MutableState<OptionsCategory?>?,
    returnQueryOverride: MutableState<String>?,
    indexScrollOverride: MutableState<Int>?
): LocalOptionsNavigation {
    val search = searchOverride ?: rememberSaveable { mutableStateOf("") }
    val category = categoryOverride ?: rememberSaveable { mutableStateOf<OptionsCategory?>(null) }
    val returnQuery = returnQueryOverride ?: rememberSaveable { mutableStateOf("") }
    val indexScroll = indexScrollOverride ?: rememberSaveable { mutableStateOf(0) }
    val launchError = remember { mutableStateOf<String?>(null) }
    val navigation = remember(search, category, launchError, returnQuery, indexScroll, scroll, scope) {
        LocalOptionsNavigation(search, category, launchError, returnQuery, indexScroll, scroll, scope)
    }
    androidx.activity.compose.BackHandler(pane == LocalPane.OPTIONS && category.value != null) {
        navigation.returnToIndex()
    }
    return navigation
}

/** Navigation targets belong to this screen; no transfer or Add state is retained here. */
internal class LocalScrollTargets {
    val transfersRequester = BringIntoViewRequester()
    val optionsRequester = BringIntoViewRequester()
    // Local options search targets: existing panels on this screen.
    val speedRequester = BringIntoViewRequester()
    val queueRequester = BringIntoViewRequester()
    val dhtRequester = BringIntoViewRequester()
    val clipboardRequester = BringIntoViewRequester()
    val blocklistRequester = BringIntoViewRequester()
    val listenPortRequester = BringIntoViewRequester()
    val exchangeRequester = BringIntoViewRequester()
    val transportRequester = BringIntoViewRequester()
    val webSeedRequester = BringIntoViewRequester()
    val trackerRequester = BringIntoViewRequester()
    val remoteInventoryRefreshRequester = BringIntoViewRequester()
    val actionHistoryRequester = BringIntoViewRequester()
    val privacyRequester = BringIntoViewRequester()
    val restoreRequester = BringIntoViewRequester()
    val exportsRequester = BringIntoViewRequester()
    val devicePreferencesRequester = BringIntoViewRequester()
    val originalFilesRequester = BringIntoViewRequester()
    val archiveRequester = BringIntoViewRequester()
    val swarmRequester = BringIntoViewRequester()
    val downloadReceiptsRequester = BringIntoViewRequester()
    val watchedFolderRequester = BringIntoViewRequester()
    val transferConditionsRequester = BringIntoViewRequester()
    val storageLimitsRequester = BringIntoViewRequester()
}

internal class LocalToolReturnTargets {
    val seedingFocus = androidx.compose.ui.focus.FocusRequester()
    val createFocus = androidx.compose.ui.focus.FocusRequester()
    val zipFocus = androidx.compose.ui.focus.FocusRequester()
    val seedingReturnIntoView = BringIntoViewRequester()
    val createReturnIntoView = BringIntoViewRequester()
    val zipReturnIntoView = BringIntoViewRequester()
}

/** Restore keyboard focus only for the existing Options tool-return route. */
@Composable
internal fun rememberLocalToolReturnTargets(
    returnFocusTool: String?,
    pane: LocalPane,
    onReturnFocusConsumed: () -> Unit
): LocalToolReturnTargets {
    val targets = remember { LocalToolReturnTargets() }
    LaunchedEffect(returnFocusTool, pane) {
        val target = when (returnFocusTool) {
            "SEEDING" -> targets.seedingFocus
            "CREATE" -> targets.createFocus
            "ARCHIVES" -> targets.zipFocus
            else -> null
        } ?: return@LaunchedEffect
        // Those tool entry buttons are mounted on Options, not Transfers.
        // A return to a different pane must not steal keyboard focus later.
        if (pane != LocalPane.OPTIONS) {
            onReturnFocusConsumed()
            return@LaunchedEffect
        }
        // Ensure the entry button is laid out and visible before keyboard focus
        // is restored. ZIP review may be far below the fold even when the
        // Options scroll state was retained. A focus request on a detached or
        // offscreen target can otherwise fail silently.
        val intoView = when (returnFocusTool) {
            "SEEDING" -> targets.seedingReturnIntoView
            "CREATE" -> targets.createReturnIntoView
            "ARCHIVES" -> targets.zipReturnIntoView
            else -> null
        }
        repeat(18) {
            androidx.compose.runtime.withFrameNanos { }
            if (intoView != null) runCatching { intoView.bringIntoView() }
            if (runCatching { target.requestFocus() }.getOrDefault(false)) {
                onReturnFocusConsumed()
                return@LaunchedEffect
            }
        }
        // Leave the in-process request pending if the options button never
        // became focusable. A future explicit pane mount can try again.
    }
    return targets
}
