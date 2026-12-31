package io.github.gamesbyian.chunks

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The space beside the content of every main screen, shared by cards, Options categories and the footer's buttons. */
internal val ScreenInset: Dp = 16.dp

/** One outline for every screen and size of the app, so the canvas never changes between destinations. */
private val CanvasShape = MouldedShape("scrolling-canvas", ChunksMoulds.Canvas)

/**
 * The scrolling ground of a screen as one large chunk. [above] and [below] are the surfaces it stands between: their
 * colours cover its corners and the slivers over its two slightly angled edges, and what scrolls passes behind them. It
 * only draws, so size, scrolling, touch and reachability stay those of the content.
 */
internal fun Modifier.chunkCanvas(
    ground: Color = ChunksColors.Canvas, above: Color = ChunksColors.Background, below: Color = ChunksColors.Surface
): Modifier = drawWithCache {
    val chunk = MouldedShapes.outline(CanvasShape.corners(size, this))
    val middle = size.height / 2
    fun mask(top: Float, bottom: Float) = Path().apply {
        op(Path().apply { addRect(Rect(0f, top, size.width, bottom)) }, chunk, PathOperation.Difference)
    }
    val usable = size.minDimension > 0f && size != Size.Unspecified
    val upper = if (usable) mask(0f, middle) else Path()
    val lower = if (usable) mask(middle, size.height) else Path()
    onDrawWithContent {
        drawRect(ground)
        drawContent()
        drawPath(upper, above)
        drawPath(lower, below)
    }
}
