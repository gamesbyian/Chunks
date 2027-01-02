package io.github.gamesbyian.chunks

import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Move opens its review in Details. Remove asks in the place of these actions. Neither changes a transfer by itself. */
internal enum class TransferRowReview(private val labelMessage: Message) { MOVE(message("transfer_row_swipe.move", "Move")), REMOVE(message("common.remove", "Remove")), SHARE(message("common.share", "Share"));
    val label: String get() = labelMessage.text }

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
            TransferRowReview.MOVE -> tr("transfer_row_swipe.move_isnt_available_for_this_transfer_right",
                "Move isn't available for this transfer right now. It needs a current list from its own client and another connected " +
                "client. Check Connections, then refresh. Nothing was changed.")
            // Remove asks where it was pressed and explains itself there.
            TransferRowReview.REMOVE -> tr("transfer_row_swipe.remove_isnt_available_for_this_transfer_right",
                "Remove isn't available for this transfer right now. Nothing was changed.")
            TransferRowReview.SHARE -> tr("transfer_row_swipe.sharing_isnt_available_for_this_transfer_right",
                "Sharing isn't available for this transfer right now. Nothing was shared.")
        }, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
    }
}

private const val REVIEW_WAIT_MS = 6_000L

/**
 * Reveals Move, Pin, Remove and Share beside one row, two by two. A horizontal drag never runs any of them, however far
 * it goes.
 * [opened] is shared by the list so only one row's actions show.
 */
@Composable
internal fun TransferRowSwipe(id: String, name: String, opened: MutableState<String?>, enabled: Boolean = true,
                              available: Boolean = true, removal: SwipeRemoval? = null, pin: TransferPin,
                              onReview: (TransferRowReview) -> Unit, content: @Composable () -> Unit) {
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
    val shows = open || dragging || shown > 0f
    // Every ordinary card is taller than this. Only one much shorter than its actions makes room for them.
    val roomForGrid = if (shows) Modifier.heightIn(min = leastGridHeight()) else Modifier
    Box(Modifier.fillMaxWidth().then(roomForGrid)
        .pointerInput(id) {
            // Touching another row dismisses the open one without taking that row's tap or scroll.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (opened.value == id) (opened as? SwipedRow)?.touched = true
                else if (opened.value != null) opened.value = null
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
        if (shows) TransferRowSwipeActions(name, available, removal, pin, open, width, onWidth = { width = it },
            modifier = Modifier.matchParentSize(), done = { opened.value = null }) { review ->
            if (review == TransferRowReview.REMOVE && removal != null) {
                TransferRemovals.dismiss(removal.row.key)
                removal.ask(true)
            } else {
                opened.value = null
                onReview(review)
            }
        }
        Box(Modifier.offset { IntOffset((shown * direction).roundToInt(), 0) }) {
            content()
            // The moved card only closes its own actions. It neither expands nor opens Details from where it stands now.
            if (open) Box(Modifier.matchParentSize().pointerInput(id) { detectTapGestures { opened.value = null } }
                .clearAndSetSemantics { })
        }
    }
}

/** Which row shows its actions, and whether the current touch began on it. */
internal class SwipedRow(private val row: MutableState<String?> = mutableStateOf(null)) : MutableState<String?> by row {
    var touched = false
}

/** A touch anywhere here but on the opened row dismisses its actions, without taking the touch from what it was for. */
internal fun Modifier.dismissesSwipe(opened: SwipedRow): Modifier = pointerInput(opened) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        opened.touched = false
        // The rows see this same touch before its last pass.
        awaitPointerEvent(PointerEventPass.Final)
        if (!opened.touched) opened.value = null
    }
}

/**
 * None of these acts by itself: Move and Share open their view, Remove asks in the place of these actions. Without a current list they turn
 * neutral but still open, because what opens says what is needed.
 */
@Composable
private fun TransferRowReviewTile(review: TransferRowReview, name: String, available: Boolean, label: TextStyle, modifier: Modifier,
                                  onReview: (TransferRowReview) -> Unit) {
    val (colour, icon) = when (review) {
        TransferRowReview.MOVE -> ChunksColors.Cyan to R.drawable.chunks_glyph_move
        TransferRowReview.REMOVE -> RemovalColours.Keep to R.drawable.chunks_glyph_remove
        TransferRowReview.SHARE -> ChunksColors.Blue to R.drawable.chunks_glyph_share
    }
    ActionTile(review.label, colour, onClick = { onReview(review) },
        modifier = modifier.semantics { contentDescription = tr("transfer_row_swipe.asks_first",
            "{reviewLabel} {name}. Asks first{available, select, yes {} other {. Needs a current list from its client}}",
            review.label, name, available) },
        icon = icon, unavailable = !available, compact = true, fitted = label,
        ink = if (review == TransferRowReview.REMOVE) RemovalColours.Ink else ChunksColors.OnAccent)
}

/** The same stored pin as in Details. It acts at once, on this phone only, and its label follows what was saved. */
@Composable
private fun TransferRowPinTile(pin: TransferPin, name: String, label: TextStyle, modifier: Modifier) =
    ActionTile(pinLabel(pin), ChunksColors.PurpleLight, onClick = pin.toggle, modifier = modifier.semantics {
        contentDescription = "${pinLabel(pin)} $name" + pin.problem?.let { ". $it" }.orEmpty()
    }, enabled = !pin.busy, unavailable = pin.problem != null, compact = true, identity = "Pin", fitted = label,
        icon = if (pin.pinned) R.drawable.chunks_glyph_unpin else R.drawable.chunks_glyph_pin)

internal fun pinLabel(pin: TransferPin): String = if (pin.pinned) tr("common.unpin", "Unpin") else tr("common.pin", "Pin")

private const val FLING_PX = 600f

private val GridGap = 6.dp
/** What a cell is wider than its label, both sides together. */
private val CellRim = 14.dp
/** The part of its card that always stays in sight beside its actions. */
private val CardInSight = 56.dp

/** Two rows of an icon over one line of text, each at least a full touch target. */
@Composable
private fun leastGridHeight(): Dp {
    val label = MaterialTheme.typography.labelMedium
    // Android enlarges small text more than large, and a line keeps its proportion to the letters in it.
    val line = with(LocalDensity.current) { label.fontSize.toDp() } * (label.lineHeight.value / label.fontSize.value)
    return maxOf(48.dp, 24.dp.withText() + line + FittedRim * 2 + 2.dp) * 2 + GridGap
}

/**
 * The widest of [labels] on one line decides the cells. In a language or at a text size where two such cells would hide the
 * card, all of them get the largest size that still fits.
 */
@Composable
private fun gridCell(labels: List<String>, room: Dp): Pair<Dp, TextStyle> {
    val style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.ExtraBold)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(labels, room, style, density) {
        val widest = with(density) { labels.maxOf { measurer.measure(it, style, maxLines = 1, softWrap = false).size.width }.toDp() } + 1.dp
        val most = ((room - CardInSight - GridGap * 2) / 2 - CellRim).coerceAtLeast(40.dp)
        maxOf(minOf(widest, most) + CellRim, 56.dp) to if (widest <= most) style
            else style.copy(fontSize = style.fontSize * (most / widest * .97f), letterSpacing = 0.sp)
    }
}

/** Move and Pin above Remove and Share. Remove's own choices take exactly the same room. */
@Composable
private fun TransferRowSwipeActions(name: String, available: Boolean, removal: SwipeRemoval?, pin: TransferPin, open: Boolean, width: Int,
                                    onWidth: (Int) -> Unit, modifier: Modifier, done: () -> Unit,
                                    onReview: (TransferRowReview) -> Unit) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.CenterEnd) {
        // Both pin labels count, so pinning moves nothing.
        val (cell, label) = gridCell(TransferRowReview.entries.map { it.label } + tr("common.pin", "Pin") + tr("common.unpin", "Unpin"), maxWidth)
        val grid = Modifier.onSizeChanged { onWidth(it.width) }.padding(start = GridGap).width(cell * 2 + GridGap)
            .heightIn(max = maxOf(leastGridHeight(), 150.dp)).fillMaxHeight()
        // Asked for one revealed row only, and dropped with it.
        val target = if (removal != null && open) removal.host.target(removal.row) else null
        val files = if (removal != null && target != null) rememberFileChoice(removal.row, target, removal.host.problemWithFiles) else null
        if (removal != null) DisposableEffect(removal.row.key, open) {
            onDispose { if (open && removal.host.asking(removal.row.key)) removal.ask(false) }
        }
        if (removal != null && open && removal.asking && width > 0)
            SwipeRemovalChoices(removal, target, files, label, GridGap, grid, close = { removal.ask(false) }, done = done)
        else Column(grid, verticalArrangement = Arrangement.spacedBy(GridGap)) {
            val tile: @Composable (TransferRowReview, Modifier) -> Unit = { review, place ->
                TransferRowReviewTile(review, name, available, label, place, onReview) }
            GridRow { tile(TransferRowReview.MOVE, it); TransferRowPinTile(pin, name, label, it) }
            GridRow { tile(TransferRowReview.REMOVE, it); tile(TransferRowReview.SHARE, it) }
        }
    }
}

/** One of the grid's two equal rows; its content gives each tile an equal cell. */
@Composable
internal fun ColumnScope.GridRow(gap: Dp = GridGap, tiles: @Composable (Modifier) -> Unit) =
    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) { tiles(Modifier.weight(1f).fillMaxHeight()) }
