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
 * Search remains a real editable field; two 48dp tools replace the old stacked
 * full-width Filters and Batch controls. Only opens existing disclosure panels.
 * Neither toolbar action can run a batch operation or alter transfer authority.
 */
@Composable
internal fun TransfersInlineToolbar(
    search: String,
    onSearchChange: (String) -> Unit,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    filtersExpanded: Boolean,
    batchExpanded: Boolean,
    filtersActive: Boolean,
    onFilters: () -> Unit,
    onBatch: () -> Unit
) {
    val field: @Composable (Modifier) -> Unit = { place ->
        ClearableTransferSearchField(
            value = search,
            onValueChange = onSearchChange,
            label = "Search names or hashes",
            modifier = place,
            semanticTag = ChunksSemantics.TRANSFERS_SEARCH
        )
    }
    val buttons: @Composable () -> Unit = {
        OutlinedIconButton(
            onClick = onRefresh, enabled = !refreshing,
            border = toolbarBorder(false),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
            modifier = Modifier.size(48.dp)
                .testTag(ChunksSemantics.TRANSFERS_REFRESH)
                .semantics {
                    contentDescription = "Refresh transfers"
                    stateDescription = if (refreshing) "Refreshing" else "Ready"
                }
        ) { ToolbarGlyph(R.drawable.chunks_glyph_refresh, active = false) }
        OutlinedIconButton(
            onClick = onFilters,
            border = toolbarBorder(filtersActive || filtersExpanded),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
            modifier = Modifier.size(48.dp)
                .testTag(ChunksSemantics.TRANSFERS_FILTER_SORT)
                .semantics {
                    contentDescription = "Filters and sort"
                    stateDescription = if (filtersExpanded) "Expanded"
                        else if (filtersActive) "Collapsed; filters or sorting active"
                        else "Collapsed"
                }
        ) { ToolbarGlyph(R.drawable.chunks_glyph_filter, filtersActive || filtersExpanded) }
        OutlinedIconButton(
            onClick = onBatch,
            border = toolbarBorder(batchExpanded),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
            modifier = Modifier.size(48.dp)
                .testTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS)
                .semantics {
                    contentDescription = "Batch tools"
                    stateDescription = if (batchExpanded) "Expanded" else "Collapsed"
                }
        ) { ToolbarGlyph(R.drawable.chunks_glyph_bulk_select, batchExpanded) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // The search keeps a readable width: the three buttons take a line of their own when it is tight.
        if (maxWidth < 340.dp || LocalDensity.current.fontScale >= 1.5f) Column(Modifier.fillMaxWidth()) {
            field(Modifier.fillMaxWidth())
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
        } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            field(Modifier.weight(1f))
            // Level with the field itself, below the space its floating label takes.
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) { buttons() }
        }
    }
}

/** Library glyph; an active tool gains the accent, a stronger outline and a corner dot, plus its spoken state. */
@Composable
private fun ToolbarGlyph(@DrawableRes icon: Int, active: Boolean) {
    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
        ChunksGlyph(icon, 26.dp, if (active) ChunksColors.PurpleLight else ChunksColors.Text)
        if (active) Box(Modifier.align(Alignment.TopEnd).size(7.dp).background(ChunksColors.Pink, CircleShape))
    }
}

@Composable
private fun toolbarBorder(active: Boolean) = BorderStroke(if (active) 2.dp else 1.dp,
    if (active) ChunksColors.PurpleLight else ChunksColors.Outline)
