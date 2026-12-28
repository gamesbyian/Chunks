package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.ParentDataModifier
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** The focused views of Transfer Details. Each existing control belongs to exactly one, or to the dashboard. */
internal enum class DetailsSection(val label: String, @DrawableRes val icon: Int) {
    FILES("Files", R.drawable.chunks_glyph_file),
    PEERS("Peers & trackers", R.drawable.chunks_glyph_peers),
    SPEED("Speed & limits", R.drawable.chunks_glyph_speed),
    PRIORITY("Priority & queue", R.drawable.chunks_glyph_queue),
    STORAGE("Storage & delivery", R.drawable.chunks_glyph_storage),
    COPY("Copy & move", R.drawable.chunks_glyph_move),
    SHARE("Share", R.drawable.chunks_glyph_share),
    COLLECTIONS("Collections & labels", R.drawable.chunks_glyph_collection),
    NOTES("Notes & goals", R.drawable.chunks_glyph_document),
    HISTORY("History", R.drawable.chunks_glyph_restore),
    DIAGNOSTICS("Diagnostics", R.drawable.chunks_glyph_info);

    val tag get() = "chunks.details.section." + name.lowercase()
}

/** The dashboard's one row of everyday actions, in reading order. Remove is the screen's own control beside them. */
internal enum class DetailsAction { START_STOP, FILES, RECHECK }

/**
 * Which view of one transfer's Details is shown. It holds presentation only: no transfer data, consent or
 * command. A view that was opened stays composed when it is left, so its draft, open review and running request
 * are kept exactly as they were when everything stood in one long page. A view never opened reads nothing.
 */
internal class DetailsNav(private val opened: MutableState<String?>) {
    private val visited = mutableStateMapOf<DetailsSection, Unit>()
    private val parts = mutableStateMapOf<DetailsSection, Int>()
    val actions = mutableStateMapOf<DetailsAction, @Composable (Modifier) -> Unit>()

    var open: DetailsSection?
        get() = opened.value?.let { name -> DetailsSection.entries.firstOrNull { it.name == name } }
        set(value) { opened.value = value?.name }

    init { open?.let { visited[it] = Unit } }

    fun show(section: DetailsSection) { visited[section] = Unit; open = section }
    fun wasOpened(section: DetailsSection) = section in visited
    fun offers(section: DetailsSection) = (parts[section] ?: 0) > 0
    fun join(section: DetailsSection, by: Int) { parts[section] = (parts[section] ?: 0) + by }

    private val heights = mutableStateMapOf<Any, Pair<DetailsSection, Int>>()
    fun measured(part: Any, section: DetailsSection, height: Int?) {
        if (height == null) heights.remove(part) else heights[part] = section to height
    }
    /** Every part of the open view has been laid out, and none of them has anything to show for this transfer now. */
    val openIsEmpty: Boolean get() = open?.let { section ->
        val shown = heights.values.filter { it.first == section }
        shown.size >= (parts[section] ?: 0) && shown.all { it.second == 0 }
    } == true
}

/** Null wherever a control is shown outside Transfer Details. Everything below then stands in place, unchanged. */
internal val LocalDetailsNav = staticCompositionLocalOf<DetailsNav?> { null }

/** False inside a Details view that was left. Its Back handling and polling wait until it is shown again. */
internal val LocalDetailsPartShown = compositionLocalOf { true }

/**
 * Puts [content] in one view of Transfer Details. Outside Details it is simply the content. [always] composes it
 * before its view is opened, only for parts that keep a history from observations Details already has.
 */
@Composable
internal fun InSection(section: DetailsSection, spacing: Dp = 10.dp, always: Boolean = false, content: @Composable () -> Unit) {
    val nav = LocalDetailsNav.current ?: return content()
    DisposableEffect(nav, section) { nav.join(section, 1); onDispose { nav.join(section, -1) } }
    if (always || nav.wasOpened(section)) {
        val part = remember { Any() }
        DisposableEffect(nav, part) { onDispose { nav.measured(part, section, null) } }
        val shown = nav.open == section
        DetailsPart(shown, spacing, if (shown) Modifier.onSizeChanged { nav.measured(part, section, it.height) } else Modifier, content)
    }
}

/** Shown only on the dashboard, never above an opened view. */
@Composable
internal fun OnDetailsDashboard(spacing: Dp = 10.dp, content: @Composable () -> Unit) {
    val nav = LocalDetailsNav.current ?: return content()
    DetailsPart(nav.open == null, spacing, content = content)
}

/** The content's own copy of an everyday action moves to the dashboard row; outside Details it stays in [cell]. */
@Composable
internal fun DashboardAction(action: DetailsAction, cell: Modifier, content: @Composable (Modifier) -> Unit) {
    val nav = LocalDetailsNav.current ?: return content(cell)
    SideEffect { nav.actions[action] = content }
    DisposableEffect(nav, action) { onDispose { nav.actions.remove(action) } }
}

/**
 * Runs [read] once when this part's view is first shown, in place of a Check or Show step. Only for bounded reads
 * from the transfer's own client that change nothing. Outside Details the person still asks for it. [spaced] false
 * lets a change the person made be read back at once.
 */
@Composable
internal fun ReadWhenShown(vararg keys: Any?, ready: Boolean = true, spaced: Boolean = true, read: () -> Unit) {
    if (LocalDetailsNav.current == null) return
    val shown = LocalDetailsPartShown.current
    val done = remember(*keys) { booleanArrayOf(false) }
    val last = remember { longArrayOf(0L) }
    LaunchedEffect(done, shown, ready) {
        if (!shown || !ready || done[0]) return@LaunchedEffect
        // A client whose session is replaced on every list read must not turn this into polling.
        val since = android.os.SystemClock.elapsedRealtime() - last[0]
        if (spaced && last[0] != 0L && since < AUTOMATIC_READ_GAP_MS) delay(AUTOMATIC_READ_GAP_MS - since)
        done[0] = true
        last[0] = android.os.SystemClock.elapsedRealtime()
        read()
    }
}

/** Whether a read-only disclosure starts open: its own view was already asked for. */
@Composable
internal fun startsOpen(): Boolean = LocalDetailsNav.current != null

/** Back inside a Details part that may be out of sight. */
@Composable
internal fun PartBackHandler(enabled: Boolean = true, onBack: () -> Unit) =
    BackHandler(enabled && LocalDetailsPartShown.current, onBack)

@Composable
private fun DetailsPart(shown: Boolean, spacing: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalDetailsPartShown provides shown) {
        DetailsColumn(if (shown) modifier else Modifier.clearAndSetSemantics {}, spacing, shown, content)
    }

/** Marks a secondary button that may share a line with the next one in a Details view. Elsewhere it has no effect. */
internal fun Modifier.pairInDetails(): Modifier = then(PairedButton)

private object PairedButton : ParentDataModifier {
    override fun Density.modifyParentData(parentData: Any?): Any = PairedButton
}

/**
 * A column that gives no gap to a child without height, so a part shown elsewhere leaves no hole. Two adjacent
 * [pairInDetails] buttons stand side by side at equal size; whatever one of them opens takes the full width below.
 */
@Composable
internal fun DetailsColumn(modifier: Modifier = Modifier, spacing: Dp = 10.dp, shown: Boolean = true,
                           content: @Composable () -> Unit) =
    Layout(content, modifier) { children, constraints ->
        if (!shown) return@Layout layout(constraints.minWidth, 0) {}
        val room = Constraints(maxWidth = constraints.maxWidth)
        val gap = spacing.roundToPx()
        val placed = arrayOfNulls<Placeable>(children.size)
        children.forEachIndexed { i, child -> if (child.parentData !== PairedButton) placed[i] = child.measure(room) }
        val lefts = IntArray(children.size)
        val lineOf = IntArray(children.size) { it }
        val present = children.indices.filter { placed[it]?.height != 0 }
        var at = 0
        while (at < present.size) {
            val i = present[at++]
            if (placed[i] != null) continue
            val next = present.getOrNull(at)?.takeIf { placed[it] == null }
            if (next == null || !constraints.hasBoundedWidth) { placed[i] = children[i].measure(room); continue }
            at++
            val half = (constraints.maxWidth - 8.dp.roundToPx()) / 2
            val height = maxOf(children[i].minIntrinsicHeight(half), children[next].minIntrinsicHeight(half))
            val cell = Constraints(minWidth = half, maxWidth = half, minHeight = height)
            placed[i] = children[i].measure(cell)
            placed[next] = children[next].measure(cell)
            lefts[next] = constraints.maxWidth - half
            lineOf[next] = i
        }
        val tops = IntArray(children.size)
        var height = 0
        children.indices.forEach { i ->
            if (lineOf[i] != i) { tops[i] = tops[lineOf[i]]; return@forEach }
            val tall = children.indices.filter { lineOf[it] == i }.maxOf { requireNotNull(placed[it]).height }
            if (tall > 0 && height > 0) height += gap
            tops[i] = height
            height += tall
        }
        val width = children.indices.maxOfOrNull { lefts[it] + requireNotNull(placed[it]).width } ?: 0
        layout(width.coerceIn(constraints.minWidth, constraints.maxWidth), height.coerceAtLeast(constraints.minHeight)) {
            placed.forEachIndexed { i, child -> requireNotNull(child).placeRelative(lefts[i], tops[i]) }
        }
    }

/**
 * The button that shows or hides one part. In a Details view the part is already open, because opening the view
 * asked for it, so a plain title stands here instead.
 */
@Composable
internal fun PartDisclosure(title: String, open: Boolean, show: String, hide: String, tag: String? = null, toggle: () -> Unit) {
    val named = if (tag == null) Modifier else Modifier.testTag(tag)
    if (startsOpen() && open) Text(title, style = MaterialTheme.typography.titleSmall,
        modifier = named.semantics { heading() })
    else OutlinedButton(onClick = toggle, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).then(named)
        .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }) { Text(if (open) hide else show) }
}

/**
 * The button that reads one part, and reads it again. In a Details view the part reads itself when it is shown, so
 * its [title] stands here with a small refresh beside it.
 */
@Composable
internal fun PartRead(title: String, label: String, enabled: Boolean, tag: String?, onClick: () -> Unit) {
    val named = if (tag == null) Modifier else Modifier.testTag(tag)
    if (LocalDetailsNav.current == null) OutlinedButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).then(named)) { Text(label) }
    else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp).then(named)
            .semantics { contentDescription = label }) { ChunksGlyph(R.drawable.chunks_glyph_refresh, 24.dp) }
    }
}

/** Less common tools of a view behind one button. Once opened they stay composed, so their work is kept. */
@Composable
internal fun MoreTools(label: String, content: @Composable () -> Unit) {
    if (LocalDetailsNav.current == null) return content()
    var opened by rememberSaveable { mutableStateOf(false) }
    var used by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = { opened = !opened; used = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .testTag(DETAILS_MORE_TOOLS).semantics { stateDescription = if (opened) "Expanded" else "Collapsed" }) { Text(label) }
    if (used) DetailsPart(opened && LocalDetailsPartShown.current, 10.dp, content = content)
}

/** The open view's title, with the way back to the dashboard. */
@Composable
internal fun DetailsSectionHeader(section: DetailsSection, transferName: String?, onBack: () -> Unit) =
    FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp).testTag(DETAILS_SECTION_BACK)) { Text("Back") }
        // Large text puts the title on its own line instead of breaking its words beside Back.
        Column(if (LocalDensity.current.fontScale > 1.3f) Modifier.fillMaxWidth() else Modifier.weight(1f)) {
            Text(section.label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            transferName?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }

/** Two across: every view this transfer's own client offers. Files stands with the everyday actions instead. */
@Composable
internal fun DetailsSectionButtons(nav: DetailsNav) = ResponsiveActionGroup(maxColumns = 2) { cell ->
    DetailsSection.entries.filter { it != DetailsSection.FILES && nav.offers(it) }.forEach { section ->
        OutlinedButton(onClick = { nav.show(section) }, modifier = cell.testTag(section.tag), shape = MouldedButtonShape(section.tag),
            contentPadding = CompactButtonPadding) { GlyphLabel(section.icon, section.label) }
    }
}

/**
 * Start or Stop, Files, Recheck and Remove in one row, or two by two on a narrow screen or with large text.
 * [removal] takes the whole line while it asks what to remove.
 */
@Composable
internal fun DetailsActionRow(nav: DetailsNav, removing: Boolean, removal: (@Composable (Modifier) -> Unit)?) {
    val tiles = buildList<@Composable (Modifier) -> Unit> {
        nav.actions[DetailsAction.START_STOP]?.let(::add)
        nav.actions[DetailsAction.FILES]?.let(::add) ?: if (nav.offers(DetailsSection.FILES)) add { cell ->
            ActionTile("Files", ChunksColors.Cyan, onClick = { nav.show(DetailsSection.FILES) },
                modifier = cell.testTag(DetailsSection.FILES.tag), icon = R.drawable.chunks_glyph_folder, compact = true)
        } else Unit
        nav.actions[DetailsAction.RECHECK]?.let(::add)
        if (removal != null && !removing) add(removal)
    }
    if (tiles.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth()) {
        val across = if (maxWidth < 320.dp || LocalDensity.current.fontScale > 1.15f) 2 else 4
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            tiles.chunked(across).forEach { line ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    line.forEach { it(Modifier.weight(1f).fillMaxHeight()) }
                }
            }
        }
    }
    if (removing) removal?.invoke(Modifier.fillMaxWidth())
}

internal const val DETAILS_MORE_TOOLS = "chunks.details.tools"
internal const val DETAILS_SECTION_BACK = "chunks.details.section.back"
private const val AUTOMATIC_READ_GAP_MS = 30_000L
