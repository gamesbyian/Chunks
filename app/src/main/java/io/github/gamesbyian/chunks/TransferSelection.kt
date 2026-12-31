package io.github.gamesbyian.chunks

import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.tr


/** The tick on a card while selecting. The whole card is the control, so this only shows the choice. */
@Composable
internal fun SelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.background(ChunksColors.Surface, CircleShape).padding(3.dp).testTag("transfer-selection-mark")) {
        Checkbox("transfer-selection", checked = selected, onCheckedChange = null)
    }
}

/** The selection's count and actions, between the list and the footer. A long set of actions scrolls inside it. */
@Composable
internal fun SelectionDock(actions: @Composable () -> Unit) {
    val most = LocalConfiguration.current.screenHeightDp.dp * .45f
    Column(Modifier.fillMaxWidth().background(ChunksColors.SurfaceRaised).heightIn(max = most).testTag("transfers-selection-actions")
        .verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
}

internal enum class TransferTool { NONE, SHORTCUTS, NAMES }

/** Discovery and the occasional transfer tools, under the shared search field. */
@Composable
internal fun TransferToolButtons(
    files: Boolean, onFilesMode: (Boolean) -> Unit, onTasks: () -> Unit,
    onDiscover: (() -> Unit)?, onShortcuts: () -> Unit,
    /** Null when there is nothing whose text could be selected. */
    onSelectText: (() -> Unit)?, onNames: () -> Unit, onDevice: () -> Unit
) = FilledRows(gap = 4.dp) {
    val place = Modifier.heightIn(min = 48.dp)
    // Just enough room at the sides to keep the row whole at slightly larger text on a narrow phone.
    val padding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
    for (fileMode in listOf(false, true)) {
        val label = if (fileMode) tr("common.files", "Files") else tr("common.transfers", "Transfers")
        val selected = files == fileMode
        val shape = MouldedButtonShape("search mode $label", 12.dp)
        val fill = if (selected) ColourRole.ACCENT.color else ChunksColors.Text.copy(alpha = .1f)
        Box(place.widthIn(min = 48.dp).layoutId(Stretch).testTag("transfer-search-mode-$label").clip(shape)
            .background(fill).selectable(selected, role = Role.Tab, onClick = { onFilesMode(fileMode) })
            .padding(horizontal = 5.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelMedium,
                color = if (selected) ChunksColors.OnAccent else ChunksColors.Text)
        }
    }
    if (onDiscover != null) OutlinedButton(onClick = onDiscover, contentPadding = padding,
        modifier = place.layoutId(Stretch).testTag("transfers-discover")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ChunksGlyph(R.drawable.chunks_glyph_feed, 18.dp.withText())
            Text(tr("common.discover", "Discover"), style = MaterialTheme.typography.labelMedium)
        }
    }
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, contentPadding = PaddingValues(0.dp),
            modifier = Modifier.size(48.dp).testTag("transfers-list-menu").semantics { contentDescription = tr("transfer_selection.pinned_recent_and_list_tools",
                "Pinned, recent and list tools") }) {
            Text("⋮", style = MaterialTheme.typography.titleLarge)
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            @Composable fun tool(label: String, tag: String, act: (() -> Unit)?) {
                if (act != null) DropdownMenuItem({ Text(label) }, onClick = { open = false; act() },
                    modifier = Modifier.heightIn(min = 48.dp).testTag(tag))
            }
            tool(tr("transfer_selection.saved_tasks_and_smart_routing", "Saved tasks and Smart Routing"), "transfers-saved-tasks", onTasks)
            tool(tr("transfer_selection.pinned_and_recent_transfers", "Pinned and recent transfers"), "transfers-shortcuts", onShortcuts)
            tool(tr("common.select_transfer_text", "Select transfer text"), "transfers-select-text", onSelectText)
            tool(tr("transfer_selection.review_names", "Review names"), "transfers-review-names", onNames)
            tool(tr("transfer_selection.device_transfer_controls", "Device transfer controls"), "transfers-device-controls", onDevice)
        }
    }
}

private val Stretch = Any()

/**
 * Items side by side for as long as each fits with its words on one line, then on a further row. Those marked [Stretch]
 * share what is left of their row; the others keep their own size. Items in one row are equally high.
 */
@Composable
private fun FilledRows(gap: Dp, content: @Composable () -> Unit) = Layout(content, Modifier.fillMaxWidth()) { items, limits ->
    val space = gap.roundToPx()
    val room = limits.maxWidth
    val wanted = items.map { it.maxIntrinsicWidth(Constraints.Infinity).coerceAtMost(room) }
    val rows = mutableListOf<MutableList<Int>>()
    var used = 0
    items.indices.forEach { index ->
        if (rows.isEmpty() || used + space + wanted[index] > room) { rows += mutableListOf(index); used = wanted[index] }
        else { rows.last() += index; used += space + wanted[index] }
    }
    val placed = rows.map { row ->
        val grow = row.filter { items[it].layoutId === Stretch }
        val left = room - space * (row.size - 1) - row.sumOf { wanted[it] }
        // Equal widths when every label fits in one, otherwise each gets its own and a share of the rest.
        val even = if (grow.isEmpty()) 0 else (left + grow.sumOf { wanted[it] }) / grow.size
        val widths = row.map { if (it !in grow) wanted[it] else if (grow.all { one -> wanted[one] <= even }) even else wanted[it] + left / grow.size }
        val height = row.indices.maxOf { items[row[it]].minIntrinsicHeight(widths[it]) }
        row.indices.map { items[row[it]].measure(Constraints.fixedWidth(widths[it]).copy(minHeight = height)) }
    }
    val heights = placed.map { row -> row.maxOf { it.height } }
    layout(room, heights.sum() + space * (rows.size - 1).coerceAtLeast(0)) {
        var y = 0
        placed.forEachIndexed { index, row ->
            var x = 0
            row.forEach { it.placeRelative(x, y); x += it.width + space }
            y += heights[index] + space
        }
    }
}

@Composable
internal fun TransferShortcutsModal(resolve: (Collection<UnifiedTransferKey>) -> Map<UnifiedTransferKey, UnifiedTransferObservation>,
                                    label: (EnvironmentId) -> String,
                                    onDismiss: () -> Unit, onOpen: (UnifiedTransferKey) -> Unit) =
    ChunksModal(tr("transfer_selection.pinned_and_recent_transfers", "Pinned and recent transfers"), onDismiss, tall = false, footer = {
        OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.close", "Close")) }
    }) { place ->
        Column(place.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TransferShortcutControls(resolve, label, onOpen)
        }
    }
