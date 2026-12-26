package io.github.gamesbyian.chunks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Reference-style segmented progress (docs/TRANSFER-PROGRESS-CHUNKS.md): a dark track holding a few
 * large, evenly spaced soft chunks. The chunks divide one known completion fraction for display.
 * They are not torrent pieces, files, time slices or speeds, and no history is needed or kept.
 *
 * Completed chunks are filled, the current chunk fills in proportion and later chunks stay neutral.
 * Pass [fresh] = false for a last-known value: it keeps its exact extent in a subdued colour.
 * Callers show no bar at all when progress is unknown.
 */
@Composable
internal fun ChunkedProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    tone: ChunksTone = ChunksTone.ACTIVE,
    activeColor: Color = tone.progressFill,
    fresh: Boolean = true,
    height: Dp = ChunksProgressStyle.Height
) {
    val value = safeProgressFraction(progress)
    val fill = if (fresh) activeColor else lerp(activeColor, ChunksColors.ProgressSlot, .4f)
    val track = ChunksColors.ProgressTrack
    val slot = ChunksColors.ProgressSlot
    val edge = ChunksColors.ProgressEdge
    Canvas(
        modifier.fillMaxWidth().height(height).semantics(mergeDescendants = true) {
            progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
        }
    ) {
        val style = ChunksProgressStyle
        val line = style.EdgeWidth.toPx()
        val outer = CornerRadius(size.height * style.OuterCorner)
        drawRoundRect(track, cornerRadius = outer)
        drawRoundRect(edge, Offset(line / 2, line / 2), Size(size.width - line, size.height - line),
            outer, Stroke(line))
        val inset = style.Enclosure.toPx() * size.height / style.Height.toPx()
        val gap = style.Gap.toPx()
        val chunkHeight = size.height - inset * 2
        val count = progressSlotCount(size.width / density)
        val chunkWidth = (size.width - inset * 2 - gap * (count - 1)) / count
        if (chunkWidth <= 0f || chunkHeight <= 0f) return@Canvas
        // End chunks follow the track's curve; inner corners stay soft but tighter.
        val end = CornerRadius(chunkHeight * style.EndCorner)
        val inner = CornerRadius(chunkHeight * style.InnerCorner)
        val shape = Path()
        repeat(count) { index ->
            val left = inset + index * (chunkWidth + gap)
            val start = if (index == 0) end else inner
            val finish = if (index == count - 1) end else inner
            shape.rewind()
            shape.addRoundRect(RoundRect(left, inset, left + chunkWidth, inset + chunkHeight,
                topLeftCornerRadius = start, topRightCornerRadius = finish,
                bottomRightCornerRadius = finish, bottomLeftCornerRadius = start))
            drawPath(shape, slot)
            val filled = progressSlotFill(value, index, count)
            if (filled >= 1f) drawPath(shape, fill)
            else if (filled > 0f) clipPath(shape) {
                // Nearly complete is still visibly incomplete.
                drawRect(fill, Offset(left, inset),
                    Size((chunkWidth * filled).coerceAtMost(chunkWidth - gap), chunkHeight))
            }
        }
    }
}

/**
 * Every visual proportion of the segmented bar, in one place for owner-directed tuning. Corners are
 * fractions of the bar (outer) or chunk (inner) height. Switches, sliders and the piece map have
 * their own specifications and do not read these values.
 */
internal object ChunksProgressStyle {
    /** Cards. */
    val Height: Dp = 20.dp
    /** The single large bar at the top of Details. */
    val DetailHeight: Dp = 28.dp
    /** Dark casing around the chunks at [Height]; it thickens in proportion on taller bars. */
    val Enclosure: Dp = 3.5.dp
    /** Thin seam between chunks. */
    val Gap: Dp = 1.5.dp
    /** Hairline that keeps the casing's full length visible on dark cards. */
    val EdgeWidth: Dp = .75.dp
    const val OuterCorner = .36f
    const val EndCorner = .34f
    const val InnerCorner = .1f
    /** Most chunks in one bar, and the narrowest each may be before a bar uses fewer. */
    const val MaxChunks = 7
    const val MinChunks = 4
    const val MinChunkWidthDp = 24f
}

/** Seven chunks at ordinary card widths; fewer when narrow so each stays substantial. */
internal fun progressSlotCount(widthDp: Float): Int = (widthDp / ChunksProgressStyle.MinChunkWidthDp).toInt()
    .coerceIn(ChunksProgressStyle.MinChunks, ChunksProgressStyle.MaxChunks)

/** Exact share of one chunk covered by [value]; only a whole share counts as a filled chunk. */
internal fun progressSlotFill(value: Float, index: Int, count: Int): Float {
    require(count > 0 && index in 0 until count)
    if (value >= 1f) return 1f
    val share = (safeProgressFraction(value).toDouble() * count - index).coerceIn(0.0, 1.0).toFloat()
    // Floating-point rounding must not complete the bar early.
    return if (index == count - 1) share.coerceAtMost(.999f) else share
}

/**
 * Fill for a tone on the dark [ChunksColors.ProgressSlot]. The neutral inactive outline is too
 * faint to show how much is complete, so waiting/unknown bars use the secondary text grey.
 */
internal val ChunksTone.progressFill: Color
    get() = if (this == ChunksTone.INACTIVE) ChunksColors.TextSecondary else color

internal fun safeProgressFraction(value: Float): Float =
    if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
