package io.github.gamesbyian.chunks

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/**
 * Search, refresh, the filter window and selecting. The filter button is marked only while a filter leaves
 * transfers out of the list. The selection button enters and leaves selecting; neither can run anything.
 */
@Composable
internal fun TransfersInlineToolbar(
    search: String,
    onSearchChange: (String) -> Unit,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    filtersActive: Boolean,
    onFilters: () -> Unit,
    selecting: Boolean,
    selected: Int,
    /** False while a batch runs: what it works through stays on screen until its result is known. */
    selectingEnabled: Boolean,
    onSelecting: () -> Unit,
    /** Points at the filter button while it is what hides a new transfer. */
    highlight: RevealHighlight? = null,
    fileMode: Boolean = false,
    /** The magic pencil. */
    autoName: @Composable () -> Unit = {}
) {
    val field: @Composable (Modifier) -> Unit = { place ->
        ClearableTransferSearchField(
            value = search,
            onValueChange = onSearchChange,
            label = if (fileMode) "Search file names or paths" else "Search names or hashes",
            modifier = place,
            semanticTag = ChunksSemantics.TRANSFERS_SEARCH
        )
    }
    val buttons: @Composable () -> Unit = {
        ToolbarButton("refresh", R.drawable.chunks_glyph_refresh, false, !refreshing,
            Modifier.testTag(ChunksSemantics.TRANSFERS_REFRESH).semantics {
                contentDescription = "Refresh transfers"
                stateDescription = if (refreshing) "Refreshing" else "Ready"
            }, onRefresh)
        autoName()
        ToolbarButton("filters", R.drawable.chunks_glyph_filter, filtersActive, true,
            Modifier.anchorFilter(highlight)
                .pulsing(highlight?.filter == true, MouldedButtonShape("toolbar.filters", 12.dp)) { highlight?.strength ?: 0f }
                .testTag(ChunksSemantics.TRANSFERS_FILTER_SORT).semantics {
                    contentDescription = "Filter, sort and display"
                    stateDescription = if (filtersActive) "Filters active" else "No filters"
                }, onFilters)
        ToolbarButton("batch", R.drawable.chunks_glyph_bulk_select, selecting, selectingEnabled,
            Modifier.testTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS).semantics {
                contentDescription = "Select transfers"
                stateDescription = if (selecting) "On, $selected selected" else "Off"
            }, onSelecting)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // The search keeps a readable width: the buttons take a line of their own when it is tight.
        if (maxWidth < 370.dp || LocalDensity.current.fontScale >= 1.5f) Column(Modifier.fillMaxWidth()) {
            field(Modifier.fillMaxWidth())
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
        } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            field(Modifier.weight(1f))
            // Level with the field itself, below the space its floating label takes.
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) { buttons() }
        }
    }
}

@Composable
internal fun ToolbarButton(name: String, @DrawableRes icon: Int, active: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) =
    OutlinedIconButton(onClick = onClick, enabled = enabled, border = toolbarBorder(active),
        shape = MouldedButtonShape("toolbar.$name", 12.dp), modifier = Modifier.size(48.dp).then(modifier)) { ToolbarGlyph(icon, active) }

/** Library glyph; an active tool gains the accent, a stronger outline and a corner dot, plus its spoken state. */
@Composable
private fun ToolbarGlyph(@DrawableRes icon: Int, active: Boolean) {
    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
        ChunksGlyph(icon, 26.dp, if (active) ColourRole.ACCENT.color else ChunksColors.Text)
        if (active) Box(Modifier.align(Alignment.TopEnd).size(7.dp).background(ChunksColors.Pink, CircleShape))
    }
}

@Composable
private fun toolbarBorder(active: Boolean) = BorderStroke(if (active) 2.dp else 1.dp,
    if (active) ColourRole.ACCENT.color else ChunksColors.Outline)
