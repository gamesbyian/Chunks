package io.github.gamesbyian.chunks

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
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
    private class Corner(val x: Float, val y: Float, val before: Float, val after: Float)

    // Clockwise from the top left, taken from the reference paths.
    private val block = listOf(Corner(3f, 3f, 9f, 7f), Corner(50f, 6f, 7f, 11f), Corner(47f, 53f, 10f, 10f), Corner(1f, 52f, 11f, 11f))

    private fun track(width: Float) = listOf(Corner(1f, 2f, 10f, 9f), Corner(width, 0f, 11f, 12f),
        Corner(width - 2f, TRACK_HEIGHT, 11f, 11f), Corner(0f, TRACK_HEIGHT - 2f, 11f, 11f))

    private fun Random.near(range: Float) = (nextFloat() * 2 - 1) * range

    private fun draw(corners: List<Corner>, seed: Int, crown: Offset?): Path {
        val random = Random(seed)
        val own = corners.map {
            val curve = 0.75f + random.nextFloat() * 0.6f
            Corner(it.x + random.near(1.2f), it.y + random.near(1.4f), it.before * curve, it.after * curve)
        }
        return Path().apply {
            own.forEachIndexed { index, corner ->
                val at = Offset(corner.x, corner.y)
                // Along the sides themselves, so every side stays straight up to its corner.
                fun towards(other: Corner, reach: Float) = at + (Offset(other.x, other.y) - at).let { it * (reach / it.getDistance()) }
                val start = towards(own[(index + 3) % 4], corner.before)
                val end = towards(own[(index + 1) % 4], corner.after)
                if (index == 0) moveTo(start.x, start.y)
                else if (index == 1 && crown != null) quadraticTo(crown.x, crown.y, start.x, start.y) // the block's slightly domed top
                else lineTo(start.x, start.y)
                quadraticTo(at.x, at.y, end.x, end.y)
            }
            close()
        }
    }

    /** The raised block of a switch or slider. */
    fun block(seed: Int): Path = draw(block, seed, Offset(28f, 2f))

    /** The low track below it, from [TRACK_INSET] to [end], in the same units and at its own height. */
    fun track(seed: Int, end: Float): Path = draw(track(end - TRACK_INSET), seed xor 0x5bd1e995, null)
        .apply { translate(Offset(TRACK_INSET, 0f)) }

    /** A block with its shallow lower lip, whose top left is the current origin. */
    fun DrawScope.drawBlock(shape: Path, colour: Color) {
        translate(top = LIP) { drawPath(shape, androidx.compose.ui.graphics.lerp(colour, Color.Black, 0.4f)) }
        drawPath(shape, colour)
    }

    /** Piece-map tiles of one size: straight sides, softly rounded corners and a fixed number of variants. */
    class Tiles(private val size: Size) {
        private val shapes = arrayOfNulls<Path>(VARIANTS)

        /** The shape for a piece or a group of pieces, by its first piece's number only. */
        fun shape(piece: Int): Path {
            val variant = Math.floorMod(piece * -0x61c88647 ushr 16, VARIANTS)
            return shapes[variant] ?: tile(variant, size).also { shapes[variant] = it }
        }

        fun DrawScope.drawTile(piece: Int, at: Offset, ground: Color, vararg shares: Pair<Color, Float>) = translate(at.x, at.y) {
            val shape = shape(piece)
            drawPath(shape, ground)
            if (shares.any { it.second > 0f }) clipPath(shape) {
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
        return Path().apply {
            points.forEachIndexed { index, corner ->
                // From a fifth to two fifths of the shorter side, so part of every side stays straight.
                val curve = short * (0.22f + random.nextFloat() * 0.18f)
                fun towards(other: Offset) = corner + (other - corner).let { it * (curve / it.getDistance()) }
                val start = towards(points[(index + 3) % 4])
                val end = towards(points[(index + 1) % 4])
                if (index == 0) moveTo(start.x, start.y) else lineTo(start.x, start.y)
                quadraticTo(corner.x, corner.y, end.x, end.y)
            }
            close()
        }
    }
}
