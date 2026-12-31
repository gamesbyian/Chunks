package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.MouldedShapes.Corner
import kotlin.random.Random

/**
 * Transfer progress as the chunks that Chunks saw arrive (docs/TRANSFER-PROGRESS-CHUNKS.md): [chunkEnds] from
 * [TransferProgressChunks], each a different width, and one still growing. Without a history the fill is one plain chunk.
 * The rest of the track is empty and unmarked. Fill always ends exactly at [progress], measured at half height.
 * [shape] is the transfer's own lasting outline (see [ProgressBarShape]).
 *
 * Pass [fresh] = false for a last-known value: it keeps its exact extent in a subdued colour.
 * Callers show no bar at all when progress is unknown.
 */
@Composable
internal fun ChunkedProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    tone: ChunksTone = ChunksTone.ACTIVE,
    activeColor: Color = tone.progress.color,
    fresh: Boolean = true,
    height: Dp = ChunksProgressStyle.Height,
    chunkEnds: List<Int> = emptyList(),
    shape: Int = 0
) {
    val value = safeProgressFraction(progress)
    val fill = if (fresh) activeColor else lerp(activeColor, ChunksColors.ProgressSlot, .4f)
    val track = ChunksColors.ProgressTrack
    val slot = ChunksColors.ProgressSlot
    val edge = ChunksColors.ProgressEdge
    val drawnValue by rememberUpdatedState(value)
    val drawnEnds by rememberUpdatedState(chunkEnds)
    val drawing = remember(shape, fill, track, slot, edge) {
        Modifier.drawWithCache {
            val style = ChunksProgressStyle
            val line = style.EdgeWidth.toPx()
            val inset = style.Enclosure.toPx() * size.height / style.Height.toPx()
            val gap = style.Gap.toPx()
            if (size.width <= inset * 4 || size.height <= inset * 2) {
                return@drawWithCache onDrawBehind {}
            }
            val bar = ProgressBarShape(shape, size.width, size.height, inset)
            val enclosurePath = MouldedShapes.outline(bar.enclosure)
            val edgePath = MouldedShapes.outline(bar.within(line / 2))
            val edgeStroke = Stroke(line)
            val slotPath = MouldedShapes.outline(bar.slot)
            val chunks by derivedStateOf {
                val current = drawnValue
                if (current <= 0f) emptyList()
                else bar.chunks(current, ProgressChunks.seams(drawnEnds, (current.toDouble() * 1_000_000).toInt()), gap)
                    .map { MouldedShapes.outline(it) }
            }
            onDrawBehind {
                drawPath(enclosurePath, track)
                drawPath(edgePath, edge, style = edgeStroke)
                drawPath(slotPath, slot)
                val filled = chunks
                if (filled.isNotEmpty()) clipPath(slotPath) {
                    filled.forEach { drawPath(it, fill) }
                }
            }
        }
    }
    Spacer(modifier.fillMaxWidth().height(height).semantics(mergeDescendants = true) {
        progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
    }.then(drawing))
}

/**
 * The outlines of one bar in pixels. [seed] alone decides its character, so a transfer keeps the same outline at every
 * size, on every device and in every session, and progress never changes the enclosure. Every outline is four corners,
 * clockwise from the top left.
 *
 * Both ends of the enclosure are settled from the start. The first chunk always fits the left one, and whichever chunk
 * reaches 100% fits the right one, so a bar that is one complete chunk fits both.
 */
internal class ProgressBarShape(private val seed: Int, width: Float, height: Float, inset: Float) {
    /** The casing. Its ends lean and curve by their own amounts; its long sides are very slightly out of level. */
    val enclosure: List<Corner>
    /** The space inside the casing, the same distance from it all round. */
    val slot: List<Corner>

    init {
        val random = Random(seed)
        fun lean(most: Float) = (random.nextFloat() * 2 - 1) * most * height
        val left = lean(ChunksProgressStyle.EndLean)
        val right = lean(ChunksProgressStyle.EndLean)
        val top = lean(ChunksProgressStyle.SideLean)
        val bottom = lean(ChunksProgressStyle.SideLean)
        fun curve() = height * ChunksProgressStyle.OuterCorner * (0.8f + random.nextFloat() * 0.45f)
        fun corner(x: Float, y: Float) = curve().let { Corner(x, y, it, it) }
        // One corner of each side touches the bar's bounds; the other stands back by the lean.
        enclosure = listOf(corner(maxOf(left, 0f), maxOf(top, 0f)), corner(width - maxOf(right, 0f), maxOf(-top, 0f)),
            corner(width - maxOf(-right, 0f), height - maxOf(bottom, 0f)), corner(maxOf(-left, 0f), height - maxOf(-bottom, 0f)))
        slot = within(inset)
    }

    /** The enclosure moved inward by [distance] on every side, with its curves tightened to stay parallel. */
    fun within(distance: Float): List<Corner> = enclosure.mapIndexed { index, corner ->
        val at = Offset(corner.x, corner.y)
        fun side(other: Corner) = (Offset(other.x, other.y) - at).let { it / it.getDistance() }
        val before = side(enclosure[(index + 3) % 4])
        val after = side(enclosure[(index + 1) % 4])
        val moved = at + (before + after) * (distance / kotlin.math.abs(before.x * after.y - before.y * after.x))
        val curve = maxOf(corner.before - distance, distance / 2)
        Corner(moved.x, moved.y, curve, curve)
    }

    /**
     * The filled chunks up to [value], divided at [seams] (millionths). Each keeps the character it got from the place
     * it began, however far it grows. Half of each [gap] comes from either side, so a seam marks its exact place.
     */
    fun chunks(value: Float, seams: List<Int>, gap: Float): List<List<Corner>> {
        val (topLeft, topRight, bottomRight, bottomLeft) = slot
        val start = (topLeft.x + bottomLeft.x) / 2
        val length = (topRight.x + bottomRight.x) / 2 - start
        val height = (bottomLeft.y + bottomRight.y - topLeft.y - topRight.y) / 2
        fun top(x: Float) = topLeft.y + (topRight.y - topLeft.y) * (x - topLeft.x) / (topRight.x - topLeft.x)
        fun bottom(x: Float) = bottomLeft.y + (bottomRight.y - bottomLeft.y) * (x - bottomLeft.x) / (bottomRight.x - bottomLeft.x)
        val endLean = topRight.x - bottomRight.x
        val complete = value >= 1f
        // Nearly complete is still visibly incomplete.
        val filled = if (complete) length else (length * value).coerceAtMost(length - gap)
        var from = 0f
        // How far the top of the previous edge stands right of its bottom. Both sides of a seam share it.
        var lean = topLeft.x - bottomLeft.x
        val result = ArrayList<List<Corner>>(seams.size + 1)
        for (index in 0..seams.size) {
            val last = index == seams.size
            val to = if (last) filled else seams[index] / 1_000_000f * length
            val random = Random(seed xor (if (index == 0) 0 else seams[index - 1]) * -0x61c88647)
            fun inward() = random.nextFloat() * ChunksProgressStyle.ChunkLean * height
            fun curve() = height * ChunksProgressStyle.ChunkCorner * (0.75f + random.nextFloat() * 0.5f)
            val own = (random.nextFloat() * 2 - 1) * ChunksProgressStyle.ChunkLean * height
            val heights = FloatArray(4) { inward() }
            val curves = FloatArray(4) { curve() }
            val a = start + if (index == 0) from else from + gap / 2
            val b = start + if (last) to else to - gap / 2
            if (b > a) {
                // A sliver follows the edge before it, and the end of the bar guides an edge that is almost there.
                val after = if (to > length - gap * 2.5f) endLean else lean + (own - lean) * ((b - a) / height * 2).coerceAtMost(1f)
                fun corner(x: Float, isTop: Boolean, at: Int) = Corner(x,
                    if (isTop) top(x) + heights[at] else bottom(x) - heights[at], curves[at], curves[at])
                val first = index == 0
                val end = last && complete
                result += listOf(if (first) topLeft else corner(a + lean / 2, true, 0),
                    if (end) topRight else corner(b + after / 2, true, 1),
                    if (end) bottomRight else corner(b - after / 2, false, 2),
                    if (first) bottomLeft else corner(a - lean / 2, false, 3))
                lean = after
            }
            from = to
        }
        return result
    }
}

/**
 * Every visual proportion of the bar, in one place for owner-directed tuning. Corners are
 * fractions of the bar or chunk height. Switches, sliders and the piece map have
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
    /** Reach of the casing's corner curves, before each corner's own variation. */
    const val OuterCorner = .44f
    /** Most that an end of the casing leans, top against bottom. */
    const val EndLean = .09f
    /** Most that a long side of the casing is out of level over its whole length. */
    const val SideLean = .05f
    /** Chunks are much calmer than the casing: nearly straight sides and modest soft corners. */
    const val ChunkCorner = .24f
    const val ChunkLean = .045f
}


internal fun safeProgressFraction(value: Float): Float =
    if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
