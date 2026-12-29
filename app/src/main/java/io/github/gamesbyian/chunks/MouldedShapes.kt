package io.github.gamesbyian.chunks

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import kotlin.random.Random

/**
 * The approved "Soft asymmetry" shapes: docs/design/ROOT-HEADERS-AND-CONTROL-GEOMETRY.md. Blocks and tracks are drawn in
 * the units of its 116 by 65 reference. A seed gives one control its own slight irregularity, always the same one.
 */
internal object MouldedShapes {
    const val BLOCK_WIDTH = 50f
    const val BLOCK_HEIGHT = 54f
    const val LIP = 4f
    /** How far a track's ends stay behind the block, so none of a track or its outline shows beyond a block at its end. */
    const val TRACK_INSET = 8f
    private const val TRACK_HEIGHT = 41f

    /** A corner point, with how far along the side before and the side after it its curve reaches. */
    class Corner(val x: Float, val y: Float, val before: Float, val after: Float)

    // Clockwise from the top left, taken from the reference paths.
    private val block = listOf(Corner(3f, 3f, 9f, 7f), Corner(50f, 6f, 7f, 11f), Corner(47f, 53f, 10f, 10f), Corner(1f, 52f, 11f, 11f))

    private fun track(width: Float) = listOf(Corner(1f, 2f, 10f, 9f), Corner(width, 0f, 11f, 12f),
        Corner(width - 2f, TRACK_HEIGHT, 11f, 11f), Corner(0f, TRACK_HEIGHT - 2f, 11f, 11f))

    private fun Random.near(range: Float) = (nextFloat() * 2 - 1) * range

    private fun own(corners: List<Corner>, seed: Int): List<Corner> {
        val random = Random(seed)
        return corners.map {
            val curve = 0.75f + random.nextFloat() * 0.6f
            Corner(it.x + random.near(1.2f), it.y + random.near(1.4f), it.before * curve, it.after * curve)
        }
    }

    private fun draw(corners: List<Corner>, seed: Int, crown: Offset?): Path = outline(own(corners, seed), crown)

    /** Four corners, clockwise from the top left, joined by straight sides. */
    fun outline(corners: List<Corner>, crown: Offset? = null): Path = Path().apply {
        corners.forEachIndexed { index, corner ->
            val at = Offset(corner.x, corner.y)
            // Along the sides themselves, so every side stays straight up to its corner.
            fun towards(other: Corner, reach: Float) = at + (Offset(other.x, other.y) - at).let {
                it * (reach / it.getDistance().coerceAtLeast(0.001f)).coerceAtMost(0.5f) }
            val start = towards(corners[(index + 3) % 4], corner.before)
            val end = towards(corners[(index + 1) % 4], corner.after)
            if (index == 0) moveTo(start.x, start.y)
            else if (index == 1 && crown != null) quadraticTo(crown.x, crown.y, start.x, start.y) // the block's slightly domed top
            else lineTo(start.x, start.y)
            quadraticTo(at.x, at.y, end.x, end.y)
        }
        close()
    }

    /** Round, for a single choice: every curve runs to the middle of its sides, and the corners differ only slightly. */
    fun round(seed: Int, size: Size): Path {
        val random = Random(seed)
        fun inward() = random.nextFloat() * size.minDimension * 0.05f
        val half = size.minDimension
        return outline(listOf(Corner(inward(), inward(), half, half), Corner(size.width - inward(), inward(), half, half),
            Corner(size.width - inward(), size.height - inward(), half, half), Corner(inward(), size.height - inward(), half, half)))
    }

    /** The raised block of a switch or slider. */
    fun block(seed: Int): Path = draw(block, seed, Offset(28f, 2f))

    /**
     * How far down a switch's block stands for its lit face to be level with the middle of its track, whose top is at
     * [trackTop]. Every block and track leans in its own way, so both middles come from their own corners.
     */
    fun levelTop(seed: Int, trackTop: Float): Float = trackTop + middle(own(track(0f), trackSeed(seed))) - middle(own(block, seed))

    private fun middle(corners: List<Corner>) = corners.sumOf { it.y.toDouble() }.toFloat() / corners.size
    private fun trackSeed(seed: Int) = seed xor 0x5bd1e995

    /** The low track below it, from [TRACK_INSET] to [end], in the same units and at its own height. */
    fun track(seed: Int, end: Float): Path = draw(track(end - TRACK_INSET), trackSeed(seed), null)
        .apply { translate(Offset(TRACK_INSET, 0f)) }

    /** A block with its shallow lower lip, whose top left is the current origin. */
    fun DrawScope.drawBlock(shape: Path, colour: Color) {
        translate(top = LIP) { drawPath(shape, androidx.compose.ui.graphics.lerp(colour, Color.Black, 0.4f)) }
        drawPath(shape, colour)
    }

    /** The same number for the same name on every device and in every later version. Changing it would reshape everything. */
    fun seed(identity: String): Int = identity.fold(0x811c9dc5.toInt()) { hash, letter -> (hash xor letter.code) * 0x01000193 }

    /**
     * Square cells for [count] ranges in [width]: as many columns as fit cells of about [CELL], and as many rows as that
     * needs. Cells never stretch to fill the width.
     */
    class Grid(val count: Int, width: Float, density: Float) {
        val columns = (width / (CELL * density)).toInt().coerceIn(1, maxOf(count, 1))
        val cell = minOf(width / columns, CELL * density * 1.25f)
        val height = (count + columns - 1) / columns * cell
        fun at(index: Int) = Offset(index % columns * cell, index / columns * cell)
        fun tiles(transfer: String) = Tiles(Size(cell * 0.9f, cell * 0.9f), transfer)
    }

    private const val CELL = 11f

    /** Room for a [Grid] of [count] cells across the available width. */
    fun Modifier.gridRoom(count: Int) = layout { measurable, constraints ->
        val height = kotlin.math.ceil(Grid(count, constraints.maxWidth.toFloat(), density).height).toInt()
        val room = measurable.measure(Constraints.fixed(constraints.maxWidth, height))
        layout(room.width, room.height) { room.place(0, 0) }
    }

    /**
     * Piece-map tiles of one size: straight sides, softly rounded corners and a fixed number of variants. [transfer] is the
     * transfer's info hash, which gives each transfer its own lasting arrangement of them.
     */
    class Tiles(private val size: Size, transfer: String) {
        private val own = seed(transfer.lowercase(java.util.Locale.ROOT))
        private val shapes = arrayOfNulls<Path>(VARIANTS)

        /** The shape for a piece or a group of pieces, by its first piece's number only. */
        fun shape(piece: Int): Path {
            val mixed = (piece xor own) * -0x61c88647
            val variant = Math.floorMod((mixed xor (mixed ushr 15)) * 0x2c1b3c6d ushr 16, VARIANTS)
            return shapes[variant] ?: tile(variant, size).also { shapes[variant] = it }
        }

        fun DrawScope.drawTile(piece: Int, at: Offset, ground: Color, vararg shares: Pair<Color, Float>) = translate(at.x, at.y) {
            val shape = shape(piece)
            val solid = shares.firstOrNull { it.second >= 1f }
            drawPath(shape, solid?.first ?: ground)
            if (solid == null && shares.any { it.second > 0f }) clipPath(shape) {
                var from = 0f
                for ((colour, share) in shares) {
                    if (share > 0f) drawRect(colour, Offset(from, 0f), Size(this@Tiles.size.width * share, this@Tiles.size.height))
                    from += this@Tiles.size.width * share
                }
            }
        }
    }

    const val VARIANTS = 48

    /** One tile inside its nominal bounds. Its sides lean by at most a twentieth of the shorter side. */
    fun tile(variant: Int, size: Size): Path {
        val random = Random(variant * 7919 + 17)
        val short = minOf(size.width, size.height)
        val lean = short * 0.05f
        val bounds = Rect(Offset.Zero, size)
        fun inward() = random.nextFloat() * lean
        val points = listOf(Offset(bounds.left + inward(), bounds.top + inward()), Offset(bounds.right - inward(), bounds.top + inward()),
            Offset(bounds.right - inward(), bounds.bottom - inward()), Offset(bounds.left + inward(), bounds.bottom - inward()))
        // From a fifth to two fifths of the shorter side, so part of every side stays straight.
        return outline(points.map { val curve = short * (0.22f + random.nextFloat() * 0.18f); Corner(it.x, it.y, curve, curve) })
    }
}
