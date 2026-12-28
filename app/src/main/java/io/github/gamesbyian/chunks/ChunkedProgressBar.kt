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
 * Transfer progress as the chunks that Chunks saw arrive (docs/TRANSFER-PROGRESS-CHUNKS.md): [chunkEnds] from
 * [TransferProgressChunks], each a different width, and one still growing. Without a history the fill is one plain chunk.
 * The rest of the track is empty and unmarked. Fill always ends exactly at [progress].
 *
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
    height: Dp = ChunksProgressStyle.Height,
    chunkEnds: List<Int> = emptyList()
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
        val width = size.width - inset * 2
        val chunkHeight = size.height - inset * 2
        if (width <= 0f || chunkHeight <= 0f) return@Canvas
        // The ends of the bar follow the track's curve; corners between chunks stay soft but tighter.
        val end = CornerRadius(chunkHeight * style.EndCorner)
        val inner = CornerRadius(chunkHeight * style.InnerCorner)
        val whole = Path().apply { addRoundRect(RoundRect(inset, inset, inset + width, inset + chunkHeight, end)) }
        drawPath(whole, slot)
        if (value <= 0f) return@Canvas
        // Nearly complete is still visibly incomplete.
        val filled = if (value >= 1f) width else (width * value).coerceAtMost(width - gap)
        val seams = ProgressChunks.seams(chunkEnds, (value.toDouble() * 1_000_000).toInt())
        clipPath(whole) {
            val shape = Path()
            var left = 0f
            (seams.map { it / 1_000_000f * width } + filled).forEachIndexed { index, right ->
                // Half of each seam comes from either side, so it marks the exact place without moving the fill.
                val from = if (index == 0) 0f else left + gap / 2
                val to = if (index == seams.size) right else right - gap / 2
                if (to > from) {
                    val start = if (index == 0) end else inner
                    shape.rewind()
                    shape.addRoundRect(RoundRect(inset + from, inset, inset + to, inset + chunkHeight,
                        topLeftCornerRadius = start, topRightCornerRadius = inner,
                        bottomRightCornerRadius = inner, bottomLeftCornerRadius = start))
                    drawPath(shape, fill)
                }
                left = right
            }
        }
    }
}

/**
 * Every visual proportion of the bar, in one place for owner-directed tuning. Corners are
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
}

/**
 * Fill for a tone on the dark [ChunksColors.ProgressSlot]. The neutral inactive outline is too
 * faint to show how much is complete, so waiting/unknown bars use the secondary text grey.
 */
internal val ChunksTone.progressFill: Color
    get() = if (this == ChunksTone.INACTIVE) ChunksColors.TextSecondary else color

internal fun safeProgressFraction(value: Float): Float =
    if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
