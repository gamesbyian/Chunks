package io.github.gamesbyian.chunks

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator
import io.github.gamesbyian.chunks.model.UnifiedTransferCatalog
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Takes the person from their own finished Add to the new transfer, once. Only an Add they sent and stayed with counts:
 * leaving Add, another Add or an Add that Chunks sent by itself never moves them. In memory only, so a restart shows nothing
 * again. It reads what the Add's own coordinator has verified and never sends anything.
 */
internal class AddReveal {
    class Added(val key: UnifiedTransferKey)

    private var attended = false
    private var sent: UniversalAddCoordinator.Ticket? = null

    /** Verified, and the person is still in Add. */
    var arrived by mutableStateOf<Added?>(null)
        private set
    /** To be found in Transfers. Taken once. */
    var target by mutableStateOf<Added?>(null)
        private set
    /** Said for a few seconds in the activity strip. */
    var confirmation by mutableStateOf<Added?>(null)
        private set
    /** The client's list hasn't shown it yet, which is not the same as a filter hiding it. */
    var notListed by mutableStateOf(false)
        private set

    /** The screen in front changed. */
    fun shown(inAdd: Boolean, inTransfers: Boolean) {
        attended = inAdd
        if (!inAdd) { sent = null; arrived = null }
        if (!inTransfers) { target = null; confirmation = null }
    }

    /** One Add was sent from the open Add screen. */
    fun sent(ticket: UniversalAddCoordinator.Ticket) {
        arrived = null
        sent = ticket.takeIf { attended }
    }

    /** The person went on to something else. */
    fun cancel() { sent = null; arrived = null; target = null }

    /** The coordinator has new evidence. A duplicate, failed or uncertain Add stays where it is. */
    fun observed(coordinator: UniversalAddCoordinator) {
        val mine = sent ?: return
        if (coordinator.retainedTicket !== mine || coordinator.phase != UniversalAddCoordinator.Phase.VERIFIED) return
        sent = null
        val environment = mine.intent.target.environment
        arrived = Added(coordinator.receiptIdentity?.let { UnifiedTransferKey.verified(environment, it) }
            ?: UnifiedTransferKey.of(environment, mine.intent.source.expectedInfoHash))
    }

    /** Add is being left for Transfers because of [added]. */
    fun leave(added: Added) {
        if (arrived !== added) return
        arrived = null
        pointAt(added)
    }

    internal fun pointAt(added: Added) {
        target = added
        confirmation = added
        notListed = false
    }

    fun take(added: Added): Boolean {
        if (target !== added) return false
        target = null
        return true
    }

    fun missing(added: Added) { if (confirmation === added) notListed = true }
    fun said(added: Added?) { if (confirmation === added) confirmation = null }
    /** A locked client's new transfer isn't pointed at, now or after the unlock. */
    fun forget(environment: EnvironmentId) {
        if (target?.key?.environment == environment) target = null
        if (confirmation?.key?.environment == environment) confirmation = null
    }
}

/** Follows the screen in front, and leaves Add for Transfers when the person's own Add has been verified and is [finished]. */
@Composable
internal fun LeaveAddWhenVerified(reveal: AddReveal, inAdd: Boolean, inTransfers: Boolean, finished: (EnvironmentId) -> Boolean,
                                  toTransfers: () -> Unit) {
    val done by rememberUpdatedState(finished)
    val go by rememberUpdatedState(toTransfers)
    LaunchedEffect(inAdd, inTransfers) { reveal.shown(inAdd, inTransfers) }
    val arrived = reveal.arrived
    LaunchedEffect(arrived, inAdd) {
        if (arrived == null || !inAdd) return@LaunchedEffect
        // A question about the original file, or something that went wrong beside the Add, is read here first.
        snapshotFlow { done(arrived.key.environment) }.first { it }
        go()
        reveal.leave(arrived)
    }
}

/** The short confirmation. [review] opens the Add's own receipt, which stays there until the next Add. */
@Composable
internal fun addedStripItem(
    reveal: AddReveal?, label: (EnvironmentId) -> String?, review: (EnvironmentId) -> Unit, waitForList: Boolean = true
): StripItem? {
    val said = reveal?.confirmation
    val client = said?.let { label(it.key.environment) }
    val readable = readingTime(STRIP_MS)
    LaunchedEffect(said, reveal?.notListed, client == null, waitForList) {
        if (said == null) return@LaunchedEffect
        // Its list may still be on its way. A client that stays locked is never named.
        if (client == null) { delay(WAIT_MS); reveal.forget(said.key.environment); return@LaunchedEffect }
        delay(readable)
        if (!waitForList) { reveal.said(said); return@LaunchedEffect }
        // While the list is still being read, it stays to say how that ended.
        val waited = reveal.target != null
        snapshotFlow { reveal.target }.first { it == null }
        if (!waited || !reveal.notListed) reveal.said(said)
    }
    if (said == null || client == null) return null
    return StripItem("added", tr("add_reveal.transfer_added_to_its_list_doesnt_show",
        "Transfer added to {client}{notListed, select, yes {. Its list doesn't show it yet.} other {}}",
        client, reveal.notListed), false,
        justNow = true, action = StripAction(tr("common.review", "Review"), tr("add_reveal.review_add_on", "Review Add on {client}", client)) { review(said.key.environment) })
}

private const val STRIP_MS = 5_000L
private const val TIP_MS = 2_000L
private const val PULSE_MS = 600
private const val PULSES = 3
/** How long a client's list may take to show what it has just confirmed. */
private const val WAIT_MS = 15_000L

/** Longer where the person has asked the device for more time to read. */
@Composable
private fun readingTime(ms: Long): Long =
    LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(ms, containsIcons = false, containsText = true, containsControls = false) ?: ms

/** What is being pointed at in the list now. */
@Stable
internal class RevealHighlight {
    var row by mutableStateOf<UnifiedTransferKey?>(null)
    var filter by mutableStateOf(false)
    var strength by mutableFloatStateOf(0f)
    var tip by mutableStateOf<String?>(null)
    var filterBounds by mutableStateOf<Rect?>(null)
    /** Room under the list, so that a card near its end can come to the top too. */
    var room by mutableStateOf(false)
}

/** The row of [added] in its own client's list. Some clients list a torrent with two hashes under one of them. */
internal fun listedKey(added: UnifiedTransferKey, sources: List<EnvironmentTransferSnapshot>): UnifiedTransferKey {
    val rows = sources.firstOrNull { it.environment == added.environment }?.transfers.orEmpty().map { it.key }
    if (added in rows) return added
    return rows.singleOrNull { row ->
        row.identity.v2 == null && row.identity.v1 != null && row.identity.v1 == added.identity.v1 ||
            row.identity.v1 == null && row.identity.v2 != null && row.identity.v2 == added.identity.v2
    } ?: added
}

/** What of the current view keeps [key] out, in the words of the tooltip. */
internal fun hiddenBy(key: UnifiedTransferKey, sources: List<EnvironmentTransferSnapshot>, query: UnifiedTransferQuery,
                      narrowed: Boolean, client: String): String {
    if (!environmentVisible(query.scope, key.environment)) return tr("add_reveal.show_to_see_your_added_transfer",
        "Show {client} to see your added transfer",
        client)
    val withoutSearch = UnifiedTransferCatalog.query(sources, query.copy(search = "")).transfers.any { it.key == key }
    return if (query.search.isNotBlank() && !narrowed && withoutSearch) tr("add_reveal.clear_the_search_to_see_your_added",
        "Clear the search to see your added transfer")
    else tr("add_reveal.change_filters_to_see_your_added_transfer", "Change filters to see your added transfer")
}

/**
 * Finds [AddReveal.target] in the list as it is, by its exact client and identity. Shown: its card comes to the top and
 * pulses. Kept out by the view: the filter button pulses, with a short tooltip. Nothing of the view is changed.
 */
@Composable
internal fun RevealAddedTransfer(reveal: AddReveal?, highlight: RevealHighlight, listState: LazyListState, rowKeys: List<String>?, listed: (UnifiedTransferKey) -> UnifiedTransferKey,
                                 shown: (UnifiedTransferKey) -> Boolean, hidden: (UnifiedTransferKey) -> Boolean, reason: (UnifiedTransferKey) -> String,
                                 view: Any?, reload: (EnvironmentId) -> Unit) {
    val context = LocalContext.current
    val rows by rememberUpdatedState(rowKeys)
    val inList by rememberUpdatedState(listed)
    val isShown by rememberUpdatedState(shown)
    val isHidden by rememberUpdatedState(hidden)
    val why by rememberUpdatedState(reason)
    val current by rememberUpdatedState(view)
    val read by rememberUpdatedState(reload)
    val tipTime = readingTime(TIP_MS)
    val added = reveal?.target
    // Keyed by the last one, so that taking it doesn't end its own pulses.
    val last = androidx.compose.runtime.remember { mutableStateOf<AddReveal.Added?>(null) }
    if (added != null && last.value !== added) last.value = added
    val goal = last.value
    LaunchedEffect(goal) {
        if (reveal == null || goal == null || reveal.target !== goal) return@LaunchedEffect
        var key = goal.key
        val motion = ReturnToTopPolicy.animationsEnabled(context)
        var moved = false
        val found = coroutineScope {
            // Someone who scrolls while waiting has gone on with something else.
            val hands = launch { listState.interactionSource.interactions.first { it is DragInteraction.Start }; moved = true }
            val reads = launch { repeat(4) { read(key.environment); delay(4_000) } }
            withTimeoutOrNull(WAIT_MS) {
                snapshotFlow { moved || rows != null && inList(goal.key).let { isShown(it) || isHidden(it) } || reveal.target !== goal }.first { it }
                true
            }.also { hands.cancel(); reads.cancel() }
        }
        if (!reveal.take(goal) || moved) return@LaunchedEffect
        if (found == null) { reveal.missing(goal); return@LaunchedEffect }
        key = inList(goal.key)
        try {
            if (isShown(key)) {
                highlight.room = true
                withFrameNanos { }
                bringToTop(listState, rows.orEmpty(), combinedRowKey(key))
                highlight.row = key
                pulse(highlight, motion)
            } else {
                highlight.tip = why(key)
                bringToTop(listState, listOf(TOOLBAR_KEY), TOOLBAR_KEY)
                highlight.filter = true
                coroutineScope {
                    val pulses = launch { pulse(highlight, motion) }
                    val tip = launch {
                        withTimeoutOrNull(tipTime) {
                            coroutineScope {
                                val drag = launch { listState.interactionSource.interactions.first { it is DragInteraction.Start } }
                                val change = launch { snapshotFlow { current }.drop(1).first() }
                                launch { drag.join(); change.cancel() }
                                launch { change.join(); drag.cancel() }
                            }
                        }
                        highlight.tip = null
                    }
                    pulses.join(); tip.join()
                }
            }
        } finally {
            highlight.row = null; highlight.filter = false; highlight.strength = 0f; highlight.tip = null
        }
    }
    val density = androidx.compose.ui.platform.LocalDensity.current
    LaunchedEffect(highlight.room, highlight.row) {
        if (!highlight.room || highlight.row != null || reveal?.target != null) return@LaunchedEffect
        // The room goes as soon as the list no longer rests on it, so nothing jumps.
        val usual = with(density) { LIST_END.roundToPx() }
        snapshotFlow {
            val info = listState.layoutInfo
            val end = info.visibleItemsInfo.lastOrNull()
            end == null || end.index < info.totalItemsCount - 1 || end.offset + end.size >= info.viewportSize.height - usual
        }.first { it }
        highlight.room = false
    }
}

internal const val TOOLBAR_KEY = "transfers-search-tools"
internal val LIST_END = 88.dp
internal fun combinedRowKey(key: UnifiedTransferKey) = "row-" + key.environment.value + key.infoHash

/** Puts the item with [goal] first in view. [keys] are neighbours in list order; what is already in view tells where they are. */
private suspend fun bringToTop(list: LazyListState, keys: List<String>, goal: String) {
    val place = keys.indexOf(goal)
    if (place < 0) return
    fun seen(): Int? = list.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { item ->
        keys.indexOf(item.key as? String).takeIf { it >= 0 }?.let { item.index - it + place } }
    // The rows end just before the client status, the last item; the few items in front of the toolbar are at the start.
    var index = seen() ?: if (goal == TOOLBAR_KEY) 0 else list.layoutInfo.totalItemsCount - 1 - keys.size + place
    repeat(6) {
        list.scrollToItem(index.coerceIn(0, maxOf(0, list.layoutInfo.totalItemsCount - 1)))
        withFrameNanos { }
        val exact = seen()
        if (exact == index) return
        index = exact ?: if (goal == TOOLBAR_KEY) index + 1 else index - 1
    }
}

private suspend fun pulse(highlight: RevealHighlight, motion: Boolean) {
    if (!motion) {
        highlight.strength = 1f
        delay(PULSE_MS.toLong() * PULSES)
        return
    }
    val strength = Animatable(0f)
    repeat(PULSES) {
        strength.animateTo(1f, tween(PULSE_MS / 2)) { highlight.strength = value }
        strength.animateTo(0f, tween(PULSE_MS / 2)) { highlight.strength = value }
    }
}

/** A quiet outline and tint over [shape]. Costs nothing while [on] is false. */
@Composable
internal fun Modifier.pulsing(on: Boolean, shape: Shape, strength: () -> Float): Modifier {
    if (!on) return this
    val color = ColourRole.ACCENT.color
    return drawWithContent {
        drawContent()
        val outline = shape.createOutline(size, layoutDirection, this)
        val now = strength()
        drawOutline(outline, color, alpha = .12f * now)
        drawOutline(outline, color, alpha = now, style = Stroke(3.dp.toPx()))
    }
}

/** One card of the list, pointed at while it is the new one. */
@Composable
internal fun RevealedCard(key: UnifiedTransferKey, highlight: RevealHighlight, card: @Composable () -> Unit) {
    val on = highlight.row == key
    val shape = androidx.compose.runtime.remember(key) { TransferShapes.card(key) }
    Box(Modifier.pulsing(on, shape) { highlight.strength }.then(if (on) Modifier.testTag("just-added") else Modifier)) { card() }
}

/** Remembers where the filter button is, only while it is pointed at. */
internal fun Modifier.anchorFilter(highlight: RevealHighlight?): Modifier =
    if (highlight?.tip == null) this else onGloballyPositioned { highlight.filterBounds = it.boundsInWindow() }

/** The words under the filter button, over the list. It takes no room and no touches. */
@Composable
internal fun FilterTooltip(highlight: RevealHighlight) {
    val text = highlight.tip ?: return
    val anchor = highlight.filterBounds ?: return
    var origin by androidx.compose.runtime.remember { mutableStateOf(Offset.Zero) }
    var point by androidx.compose.runtime.remember { mutableFloatStateOf(0f) }
    val fill = ColourRole.ACCENT.color
    val body = androidx.compose.runtime.remember { MouldedShape("filter-tooltip", ChunksMoulds.Panel) }
    Layout(content = {
        Box(Modifier.drawBehind {
            val tall = POINTER.toPx()
            val path = Path().apply { addOutline(body.createOutline(Size(size.width, size.height - tall), layoutDirection, this@drawBehind)); translate(Offset(0f, tall)) }
            val tip = Path().apply { moveTo(point, 0f); lineTo(point - tall, tall * 1.5f); lineTo(point + tall, tall * 1.5f); close() }
            drawPath(Path().apply { op(path, tip, PathOperation.Union) }, fill)
        }.testTag("filter-tooltip").semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(text, Modifier.padding(start = 12.dp, end = 12.dp, top = POINTER + 8.dp, bottom = 8.dp).widthIn(max = 220.dp),
                color = ChunksColors.OnAccent, style = MaterialTheme.typography.bodyMedium)
        }
    }, modifier = Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInWindow() }) { parts, limits ->
        val edge = 8.dp.roundToPx()
        val tip = parts.single().measure(Constraints(maxWidth = (limits.maxWidth - 2 * edge).coerceAtLeast(0)))
        layout(limits.maxWidth, limits.maxHeight) {
            val centre = anchor.center.x - origin.x
            val x = (centre - tip.width / 2f).roundToInt().coerceIn(edge, maxOf(edge, limits.maxWidth - tip.width - edge))
            val inner = POINTER.toPx() * 2
            point = (centre - x).coerceIn(inner, maxOf(inner, tip.width - inner))
            tip.place(x, (anchor.bottom - origin.y + 2.dp.toPx()).roundToInt())
        }
    }
}

private val POINTER = 9.dp
