package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

/** Less room than this, counted at ordinary text size, is too narrow for two long labels. */
private val LongLabelRow = 220.dp

/**
 * Shared compact action layout. The caller still owns each action and its
 * enabled state. Keep two buttons across on narrow locals or enlarged text,
 * and three across where there is room. Further buttons wrap to another row
 * rather than becoming an unnecessarily tall one-button-per-row stack. Long
 * labels (two across) do stack once half a row would break their words.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ResponsiveActionGroup(
    modifier: Modifier = Modifier,
    /** 2 for actions whose labels are long (for example an environment name). */
    maxColumns: Int = 3,
    /** False for a confirmation that keeps its two choices beside each other at any width. */
    stackNarrow: Boolean = true,
    content: @Composable (Modifier) -> Unit
) {
    require(maxColumns in 2..3)
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = if (stackNarrow && maxColumns == 2 && maxWidth / fontScale < LongLabelRow) 1
            else minOf(maxColumns, if (maxWidth < 380.dp || fontScale >= 1.5f) 2 else 3)
        val gap = 8.dp
        // Whole pixels, with the cells rounded down and the gap rounded up, which is how FlowRow counts it. One
        // pixel more at some width and pixel density drops the last button onto a line of its own.
        val buttonWidth = with(LocalDensity.current) {
            ((maxWidth.roundToPx() - ceil(gap.toPx()).toInt() * (columns - 1)) / columns).toDp()
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(gap),
            maxItemsInEachRow = columns
        ) {
            CompositionLocalProvider(LocalButtonPadding provides CompactButtonPadding) {
                content(Modifier.width(buttonWidth).heightIn(min = 48.dp).fillMaxRowHeight())
            }
        }
    }
}

/** Keep file actions full-width when stacked. Compact controls may keep their own width in the row. */
@Composable
internal fun RemoteFileActionGroup(
    equalWidths: Boolean,
    stackSpacing: Dp = 8.dp,
    content: @Composable (Modifier) -> Unit
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 380.dp || fontScale >= 1.5f) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(stackSpacing)) {
                content(Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                content(if (equalWidths) Modifier.weight(1f) else Modifier)
            }
        }
    }
}
