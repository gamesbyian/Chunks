package io.github.gamesbyian.chunks

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp

/**
 * A transfer card stands closer to the screen's edges and to its neighbours than other content: half of [ScreenInset]
 * at each side, and half of the list's [listGap] to what follows. Only the card moves; the list's other items keep the
 * common inset, and a card's own padding is unchanged.
 */
internal fun Modifier.transferCardSpacing(listGap: Dp): Modifier = layout { measurable, constraints ->
    val bleed = (ScreenInset / 2).roundToPx()
    val wide = if (constraints.hasBoundedWidth) Constraints(constraints.maxWidth + bleed * 2,
        constraints.maxWidth + bleed * 2, constraints.minHeight, constraints.maxHeight) else constraints
    val card = measurable.measure(wide)
    val width = if (constraints.hasBoundedWidth) constraints.maxWidth else card.width
    layout(width, (card.height - (listGap / 2).roundToPx()).coerceAtLeast(0)) {
        card.place(if (constraints.hasBoundedWidth) -bleed else 0, 0)
    }
}
