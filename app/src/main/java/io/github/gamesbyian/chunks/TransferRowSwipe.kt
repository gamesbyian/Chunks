package io.github.gamesbyian.chunks

import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Move opens its review in Details. Remove asks in the row itself. Neither changes a transfer by itself. */
internal enum class TransferRowReview(val label: String) { MOVE("Move"), REMOVE("Remove") }

/**
 * One navigation request from a transfer row to the review its exact client already owns.
 * It carries no command, consent or session authority and is dropped when Details closes.
 */
internal object TransferRowReviewRequest {
    data class Request(val key: UnifiedTransferKey, val review: TransferRowReview)

    var pending by mutableStateOf<Request?>(null)
        private set

    fun open(key: UnifiedTransferKey, review: TransferRowReview) { pending = Request(key, review) }

    fun matching(environment: String, hash: String, review: TransferRowReview): Request? = pending?.takeIf {
        it.review == review && it.key.environment.value == environment && it.key.infoHash.equals(hash, ignoreCase = true)
    }

    /** Only the request that was acted on is cleared; a newer one stays. */
    fun finish(request: Request) { if (pending === request) pending = null }

    fun closed(key: UnifiedTransferKey) { if (pending?.key == key) pending = null }
}

/** Marks an existing review control. [open] may only reveal that review, exactly as its own button does. */
@Composable
internal fun rowReviewTarget(environment: String, hash: String, review: TransferRowReview,
                             ready: Boolean, open: () -> Unit): Modifier {
    val requester = remember { BringIntoViewRequester() }
    val reveal by rememberUpdatedState(open)
    val request = TransferRowReviewRequest.matching(environment, hash, review)
    LaunchedEffect(request, ready) {
        if (request != null && ready) {
            reveal()
            withFrameNanos { }
            requester.bringIntoView()
            TransferRowReviewRequest.finish(request)
        }
    }
    return Modifier.bringIntoViewRequester(requester)
}

/** Explains a requested review that this client, session or list state cannot offer now. */
@Composable
internal fun TransferRowReviewNotice(key: UnifiedTransferKey) {
    val request = TransferRowReviewRequest.pending?.takeIf { it.key == key }
    var unavailable by remember(key) { mutableStateOf<TransferRowReview?>(null) }
    LaunchedEffect(request) {
        if (request != null) {
            unavailable = null
            // A connected client may still be reading its controls.
            delay(REVIEW_WAIT_MS)
            unavailable = request.review
            TransferRowReviewRequest.finish(request)
        }
    }
    DisposableEffect(key) { onDispose { TransferRowReviewRequest.closed(key) } }
    unavailable?.let { review ->
        Text(when (review) {
            TransferRowReview.MOVE -> "Move isn't available for this transfer right now. It needs a current list from its own " +
                "client and another connected client. Check Connections, then refresh. Nothing was changed."
            // Remove asks where it was pressed and explains itself there.
            TransferRowReview.REMOVE -> "Remove isn't available for this transfer right now. Nothing was changed."
        }, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
    }
}

private const val REVIEW_WAIT_MS = 6_000L

/**
 * The same two actions as visible controls in the expanded row, for keyboard and TalkBack.
 * [removal] is the row's own Remove, which takes the whole line while it asks what to remove.
 */
@Composable
internal fun TransferRowActions(name: String, available: Boolean, removing: Boolean, onMove: () -> Unit,
                                removal: @Composable (Modifier) -> Unit) {
    if (removing) removal(Modifier.fillMaxWidth())
    else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            TransferRowReviewTile(TransferRowReview.MOVE, "Move…", name, stacked = false, available,
                Modifier.fillMaxWidth()) { onMove() }
        }
        removal(Modifier.weight(1f))
    }
}

/**
 * Reveals Move and Remove beside one row. A horizontal drag never runs either, however far it goes.
 * [opened] is shared by the list so only one row's actions show.
 */
@Composable
internal fun TransferRowSwipe(id: String, name: String, opened: MutableState<String?>, enabled: Boolean = true,
                              available: Boolean = true, onReview: (TransferRowReview) -> Unit, content: @Composable () -> Unit) {
    val context = LocalContext.current
    // Physical left in left-to-right layouts; mirrored with the row itself otherwise.
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1f else -1f
    var shown by remember(id) { mutableFloatStateOf(0f) }
    var width by remember(id) { mutableIntStateOf(0) }
    var dragging by remember(id) { mutableStateOf(false) }
    val open = enabled && opened.value == id
    LaunchedEffect(open, width, dragging) {
        if (!dragging) {
            val target = if (open) width.toFloat() else 0f
            if (shown != target) {
                if (ReturnToTopPolicy.animationsEnabled(context)) animate(shown, target) { value, _ -> shown = value }
                else shown = target
            }
        }
    }
    // The labels set the reveal distance, so large text stays fully visible.
    val drag = rememberDraggableState { delta ->
        val limit = if (width > 0) width.toFloat() else Float.MAX_VALUE
        shown = (shown + delta * direction).coerceIn(0f, limit)
    }
    Box(Modifier.fillMaxWidth()
        .pointerInput(id) {
            // Touching another row dismisses the open one without taking that row's tap or scroll.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (opened.value != null && opened.value != id) opened.value = null
            }
        }
        .draggable(drag, Orientation.Horizontal, enabled = enabled,
            onDragStarted = { dragging = true },
            onDragStopped = { velocity ->
                val towardOpen = velocity * direction
                val reveal = if (kotlin.math.abs(towardOpen) > FLING_PX) towardOpen > 0 else shown > width / 2f
                if (reveal) opened.value = id else if (opened.value == id) opened.value = null
                dragging = false
            })) {
        // Absent until revealed, so a closed row has no concealed focus or TalkBack target.
        if (open || dragging || shown > 0f) TransferRowSwipeActions(name, available, onWidth = { width = it },
            modifier = Modifier.matchParentSize()) { review ->
            opened.value = null
            onReview(review)
        }
        Box(Modifier.offset { IntOffset((shown * direction).roundToInt(), 0) }) { content() }
    }
}

/**
 * Cyan Move and orange Remove, the same in the swipe and the expanded row. Neither acts by itself.
 * Without a current list they turn neutral but still open, because what opens says what is needed.
 */
@Composable
private fun TransferRowReviewTile(review: TransferRowReview, label: String, name: String, stacked: Boolean, available: Boolean,
                                  modifier: Modifier = Modifier, onReview: (TransferRowReview) -> Unit) {
    val move = review == TransferRowReview.MOVE
    ActionTile(label, if (move) ChunksColors.Cyan else ChunksColors.Orange, onClick = { onReview(review) },
        modifier = modifier.semantics { contentDescription = "${review.label} $name. Asks first" +
            if (available) "" else ". Needs a current list from its client" },
        icon = if (move) R.drawable.chunks_glyph_move else R.drawable.chunks_glyph_remove, stacked = stacked,
        unavailable = !available)
}

private const val FLING_PX = 600f

@Composable
private fun TransferRowSwipeActions(name: String, available: Boolean, onWidth: (Int) -> Unit, modifier: Modifier,
                                    onReview: (TransferRowReview) -> Unit) {
    Box(modifier, contentAlignment = Alignment.CenterEnd) {
        Row(Modifier.fillMaxHeight().onSizeChanged { onWidth(it.width) }.padding(start = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TransferRowReview.entries.forEach { review ->
                TransferRowReviewTile(review, review.label, name, stacked = true, available, onReview = onReview)
            }
        }
    }
}
