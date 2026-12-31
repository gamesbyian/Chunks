package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.runtime.key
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
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The parts of Transfer Details. Files, Copy & move and Share open a view of their own. The others unfold in place on
 * the first page. Each control belongs to exactly one of them, or to the page itself.
 */
internal enum class DetailsSection(private val labelMessage: Message, @DrawableRes val icon: Int) {
    FILES(message("common.files", "Files"), R.drawable.chunks_glyph_file),
    PEERS(message("details_sections.peers_trackers", "Peers & trackers"), R.drawable.chunks_glyph_peers),
    PIECES(message("details_sections.pieces", "Pieces"), R.drawable.chunks_glyph_info),
    SPEED(message("details_sections.speed_limits", "Speed & limits"), R.drawable.chunks_glyph_speed),
    PRIORITY(message("details_sections.priority_queue", "Priority & queue"), R.drawable.chunks_glyph_queue),
    STORAGE(message("details_sections.storage_delivery", "Storage & delivery"), R.drawable.chunks_glyph_storage),
    COPY(message("details_sections.copy_move", "Copy & move"), R.drawable.chunks_glyph_move),
    SHARE(message("common.share", "Share"), R.drawable.chunks_glyph_share),
    COLLECTIONS(message("details_sections.collections_labels", "Collections & labels"), R.drawable.chunks_glyph_collection),
    NOTES(message("details_sections.notes_goals", "Notes & goals"), R.drawable.chunks_glyph_document),
    HISTORY(message("common.history", "History"), R.drawable.chunks_glyph_restore),
    DIAGNOSTICS(message("details_sections.diagnostics", "Diagnostics"), R.drawable.chunks_glyph_info);
    val label: String get() = labelMessage.text

    /** Unfolds in place, and stays open beside others. */
    val inline get() = this != FILES && this != COPY && this != SHARE
    val tag get() = "chunks.details.section." + name.lowercase()
}

/** The dashboard's one row of everyday actions, in reading order. Remove is the screen's own control beside them. */
internal enum class DetailsAction { START_STOP, FILES, RECHECK }

/**
 * Which parts of one transfer's Details are shown. It holds presentation only: no transfer data, consent or
 * command. A part that was opened stays composed when it is left or folded, so its draft, open review and running
 * request are kept exactly as they were when everything stood in one long page. A part never opened reads nothing.
 */
internal class DetailsNav(private val opened: MutableState<String?>, private val unfolded: MutableState<String> = mutableStateOf("")) {
    private val visited = mutableStateMapOf<DetailsSection, Unit>()
    private val parts = mutableStateMapOf<DetailsSection, Int>()
    val actions = mutableStateMapOf<DetailsAction, @Composable (Modifier) -> Unit>()

    /** The view shown in place of the first page. */
    var open: DetailsSection?
        get() = opened.value?.let { name -> DetailsSection.entries.firstOrNull { it.name == name } }
        private set(value) { opened.value = value?.name }

    /** The part to bring into sight, because something other than its own heading opened it. */
    var bring by mutableStateOf<DetailsSection?>(null)

    init {
        open?.let { visited[it] = Unit }
        DetailsSection.entries.filter(::isUnfolded).forEach { visited[it] = Unit }
    }

    fun close() { open = null }
    fun show(section: DetailsSection) {
        visited[section] = Unit
        if (!section.inline) { open = section; return }
        open = null
        if (!isUnfolded(section)) fold(section)
        bring = section
    }

    private val names get() = unfolded.value.split(' ').filter { it.isNotEmpty() }
    fun isUnfolded(section: DetailsSection) = section.name in names
    /** Folds or unfolds [section] in place. */
    fun fold(section: DetailsSection) {
        visited[section] = Unit
        unfolded.value = (if (isUnfolded(section)) names - section.name else names + section.name).joinToString(" ")
    }

    fun wasOpened(section: DetailsSection) = section in visited
    fun offers(section: DetailsSection) = (parts[section] ?: 0) > 0
    fun join(section: DetailsSection, by: Int) { parts[section] = (parts[section] ?: 0) + by }

    /** Contents of the parts that unfold in place, in the order Details offers them. */
    internal val inline = DetailsSection.entries.associateWith { androidx.compose.runtime.mutableStateListOf<InlinePart>() }

    private val heights = mutableStateMapOf<Any, Pair<DetailsSection, Int>>()
    fun measured(part: Any, section: DetailsSection, height: Int?) {
        if (height == null) heights.remove(part) else heights[part] = section to height
    }
    /** Every piece of [section] has been laid out, and none of them has anything to show for this transfer now. */
    fun isEmpty(section: DetailsSection): Boolean {
        val shown = heights.values.filter { it.first == section }
        return shown.size >= (parts[section] ?: 0) && shown.all { it.second == 0 }
    }
    val openIsEmpty: Boolean get() = open?.let(::isEmpty) == true
}

/** What one place in Details contributes to a part. It is composed under that part's heading, not where it stands. */
internal class InlinePart(val id: Int, val spacing: Dp, val always: Boolean) {
    /** Tells parts from one repeated place apart. */
    var nth = 0
    var content by mutableStateOf<(@Composable () -> Unit)?>(null)
    var surroundings by mutableStateOf<androidx.compose.runtime.CompositionLocalContext?>(null)
}

/** Null wherever a control is shown outside Transfer Details. Everything below then stands in place, unchanged. */
internal val LocalDetailsNav = staticCompositionLocalOf<DetailsNav?> { null }

/** False inside a Details view that was left. Its Back handling and polling wait until it is shown again. */
internal val LocalDetailsPartShown = compositionLocalOf { true }

/**
 * Puts [content] in one part of Transfer Details. Outside Details it is simply the content. [always] composes it
 * before its view is opened, only for parts that keep a history from observations Details already has.
 */
@Composable
internal fun InSection(section: DetailsSection, spacing: Dp = 10.dp, always: Boolean = false, content: @Composable () -> Unit) {
    val nav = LocalDetailsNav.current ?: return content()
    DisposableEffect(nav, section) { nav.join(section, 1); onDispose { nav.join(section, -1) } }
    if (section.inline) {
        // Stable over recreation, so what the part saves is found again.
        val id = androidx.compose.runtime.currentCompositeKeyHash
        val part = remember(nav, section, id) { InlinePart(id, spacing, always) }
        val surroundings = androidx.compose.runtime.currentCompositionLocalContext
        SideEffect { part.content = content; part.surroundings = surroundings }
        DisposableEffect(nav, part) {
            nav.inline.getValue(section).let { parts -> part.nth = parts.count { it.id == part.id }; parts.add(part) }
            onDispose { nav.inline.getValue(section).remove(part); nav.measured(part, section, null) }
        }
        return
    }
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
        val partner = IntArray(children.size) { -1 }
        var next = 0
        while (next < children.size) {
            val first = next++
            if (placed[first] != null) continue
            // Collapsed sections do not break a button pair.
            while (next < children.size && placed[next]?.height == 0) next++
            if (!constraints.hasBoundedWidth || next == children.size || placed[next] != null) {
                placed[first] = children[first].measure(room)
                continue
            }
            val second = next++
            val half = (constraints.maxWidth - 8.dp.roundToPx()) / 2
            val height = maxOf(children[first].minIntrinsicHeight(half), children[second].minIntrinsicHeight(half))
            val cell = Constraints(minWidth = half, maxWidth = half, minHeight = height)
            placed[first] = children[first].measure(cell)
            placed[second] = children[second].measure(cell)
            lefts[second] = constraints.maxWidth - half
            partner[first] = second
            partner[second] = first
        }
        val tops = IntArray(children.size)
        var height = 0
        for (index in children.indices) {
            val sibling = partner[index]
            if (sibling >= 0 && sibling < index) {
                tops[index] = tops[sibling]
                continue
            }
            val tall = maxOf(requireNotNull(placed[index]).height,
                if (sibling >= 0) requireNotNull(placed[sibling]).height else 0)
            if (tall > 0 && height > 0) height += gap
            tops[index] = height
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
        .semantics { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) { Text(if (open) hide else show) }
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
        .testTag(DETAILS_MORE_TOOLS).semantics { stateDescription = if (opened) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) { Text(label) }
    if (used) DetailsPart(opened && LocalDetailsPartShown.current, 10.dp, content = content)
}

/** The open view's title, with the way back to the dashboard. */
@Composable
internal fun DetailsSectionHeader(section: DetailsSection, transferName: String?, onBack: () -> Unit) =
    FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp).testTag(DETAILS_SECTION_BACK)) { Text(tr("common.back",
            "Back")) }
        // Large text puts the title on its own line instead of breaking its words beside Back.
        Column(if (LocalDensity.current.fontScale > 1.3f) Modifier.fillMaxWidth() else Modifier.weight(1f)) {
            Text(section.label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            transferName?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }

/** Copy & move and Share, beside each other under the everyday actions. */
@Composable
internal fun DetailsMoreActions(nav: DetailsNav) {
    val offered = listOf(DetailsSection.COPY, DetailsSection.SHARE).filter(nav::offers)
    if (offered.isNotEmpty()) ResponsiveActionGroup(maxColumns = 2) { cell ->
        offered.forEach { section ->
            OutlinedButton(onClick = { nav.show(section) }, modifier = cell.testTag(section.tag), shape = MouldedButtonShape(section.tag),
                contentPadding = CompactButtonPadding) { GlyphLabel(section.icon, section.label) }
        }
    }
}

/** Every part this transfer's own client offers, folded at first. Any number may be open. */
@Composable
internal fun DetailsInlineSections(nav: DetailsNav, environmentLabel: String) {
    DetailsSection.entries.filter { it.inline && nav.offers(it) }.forEach { section ->
        key(section) {
            val open = nav.isUnfolded(section)
            val sight = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
            val density = LocalDensity.current
            val tall = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * .6f
            LaunchedEffect(nav.bring) {
                if (nav.bring != section) return@LaunchedEffect
                // Its contents are laid out a moment after it is opened.
                repeat(3) { androidx.compose.runtime.withFrameNanos { } }
                sight.bringIntoView(androidx.compose.ui.geometry.Rect(0f, 0f, 1f, tall * density.density))
                nav.bring = null
            }
            DetailsColumn(spacing = 8.dp) {
                DisclosureHeading(section.label, open, Modifier.testTag(section.tag)
                    .bringIntoViewRequester(sight)) { nav.fold(section) }
                nav.inline.getValue(section).forEach { part ->
                    key(part.id, part.nth) {
                        InlinePartContent(nav, section, part, open)
                    }
                }
                if (open) EmptyPart(nav, section, environmentLabel)
            }
        }
    }
}

@Composable
private fun InlinePartContent(nav: DetailsNav, section: DetailsSection, part: InlinePart, open: Boolean) {
    val content = part.content ?: return
    val surroundings = part.surroundings ?: return
    if (!part.always && !nav.wasOpened(section)) return
    val shown = open && LocalDetailsPartShown.current
    CompositionLocalProvider(surroundings) {
        DetailsPart(shown, part.spacing, if (shown) Modifier.onSizeChanged { nav.measured(part, section, it.height) } else Modifier, content)
    }
}

/** Says so when an open part has nothing for this transfer. A client that is still being asked gets a moment first. */
@Composable
internal fun EmptyPart(nav: DetailsNav, section: DetailsSection, environmentLabel: String) {
    val empty = nav.isEmpty(section)
    var said by remember(section) { mutableStateOf(false) }
    LaunchedEffect(section, empty) {
        if (empty) delay(EMPTY_PART_WAIT_MS)
        said = empty
    }
    if (said && empty) Text(tr("details_sections.has_nothing_to_show_here_for_this",
        "{environmentLabel} has nothing to show here for this transfer now.",
        environmentLabel),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A full-width heading that folds or unfolds what stands under it. */
@Composable
internal fun DisclosureHeading(title: String, open: Boolean, modifier: Modifier = Modifier, toggle: () -> Unit) =
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = toggle)
        .semantics(mergeDescendants = true) { heading(); stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (open) "▾" else "▸", Modifier.clearAndSetSemantics {}, color = ChunksColors.TextSecondary, style = MaterialTheme.typography.titleMedium)
        Text(title, Modifier.weight(1f), color = ChunksColors.Text, style = MaterialTheme.typography.titleSmall)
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
            ActionTile(tr("common.files", "Files"), ChunksColors.Cyan, onClick = { nav.show(DetailsSection.FILES) },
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
private const val EMPTY_PART_WAIT_MS = 1_500L
