package io.github.gamesbyian.chunks

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import kotlin.random.Random

/** How far the outlines of one family may differ from an even rounded rectangle. */
internal data class FrameMould(
    /** Nominal corner. Each corner's curve reaches between [tightest] and [widest] times this far along its sides. */
    val corner: Dp,
    val tightest: Float,
    val widest: Float,
    /** The two sides of one corner may differ by up to this share. */
    val skew: Float,
    /** A corner point sits up to this far inside its bounds, sideways and up or down, which leans the sides slightly. */
    val leanX: Dp,
    val leanY: Dp,
    /** The left side is exactly vertical and lies on the bounds. Only the rounding of its two corners varies. */
    val straightLeft: Boolean = false
) {
    companion object {
        /** No corner point moves by more than this share of the shorter side, so small frames stay even. */
        const val LargestLean = .05f
    }
}

/** The one place to tune the outlines of framed things. Switches, sliders, bars and piece maps have their own owners. */
internal object ChunksMoulds {
    val Button = FrameMould(14.dp, .85f, 1.6f, .14f, 2.4.dp, 2.4.dp)
    val Tile = Button.copy(corner = 16.dp)
    /** Very restrained, with the straight left edge that the client's colour band follows. */
    val Card = FrameMould(13.dp, .6f, 1.9f, .12f, 1.2.dp, .9.dp, straightLeft = true)
    val Artwork = FrameMould(9.dp, .7f, 1.9f, .16f, 1.8.dp, 1.8.dp)
    /** Another app's icon at 40dp or less. Between a button and artwork, so a logo near a corner stays whole. */
    val App = FrameMould(10.dp, .85f, 1.4f, .12f, 1.4.dp, 1.4.dp)
    /** Corners carry the character. The long sides stay almost level. */
    val Banner = FrameMould(14.dp, .65f, 1.9f, .12f, 1.2.dp, .7.dp)
    /** The curve ends before a floating label begins. */
    val Field = FrameMould(9.dp, .7f, 1.2f, .1f, .8.dp, .6.dp)
    /** Filled or outlined text that is only read. */
    val Panel = FrameMould(13.dp, .75f, 1.6f, .12f, 1.2.dp, .8.dp)
    val Check = FrameMould(5.dp, .8f, 1.35f, .12f, .9.dp, .9.dp)
    /** The scrolling ground of a whole screen: sides on the bounds, top and bottom slightly angled. */
    val Canvas = FrameMould(11.dp, .65f, 1.5f, .24f, 0.dp, 5.dp)
    /** Low and short, so its corners and leans stay small beside the words. */
    val Badge = FrameMould(8.dp, .7f, 1.3f, .14f, 1.2.dp, 1.1.dp)
}

/**
 * The outline of one framed thing, from the same family as the switches, sliders, progress bars and piece maps: four
 * soft corners joined by straight sides, always inside its own bounds, so layout and touch targets are unchanged.
 * [seed] alone decides its character. It must name what the thing is, never its state.
 */
internal data class MouldedShape(val seed: Int, val mould: FrameMould) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Generic(MouldedShapes.outline(corners(size, density)))

    /** Clockwise from the top left, in pixels. */
    fun corners(size: Size, density: Density): List<MouldedShapes.Corner> = with(mould) {
        val random = Random(seed)
        val most = size.minDimension * FrameMould.LargestLean
        val sideways = with(density) { minOf(leanX.toPx(), most) }
        val upright = with(density) { minOf(leanY.toPx(), most) }
        val curve = with(density) { corner.toPx() }
        listOf(Offset(0f, 0f), Offset(1f, 0f), Offset(1f, 1f), Offset(0f, 1f)).map { at ->
            val inX = random.nextFloat() * sideways
            val inY = random.nextFloat() * upright
            val reach = curve * (tightest + random.nextFloat() * (widest - tightest))
            val uneven = (random.nextFloat() * 2 - 1) * skew
            MouldedShapes.Corner(if (at.x == 1f) size.width - inX else if (straightLeft) 0f else inX,
                if (at.y == 0f) inY else size.height - inY, reach * (1 + uneven), reach * (1 - uneven))
        }
    }
}

internal fun MouldedShape(identity: String, mould: FrameMould) = MouldedShape(MouldedShapes.seed(identity), mould)

/** [identity] names what the button is for and never its state. */
internal fun MouldedButtonShape(identity: String, corner: Dp = ChunksMoulds.Button.corner) =
    MouldedShape(identity, ChunksMoulds.Button.copy(corner = corner))

/**
 * One transfer's own frames. Card, artwork and banner each have their own character, all from the exact client and
 * transfer, so they are the same in every place, state and session, whatever picture they hold.
 */
internal object TransferShapes {
    fun card(key: UnifiedTransferKey?) = of(key, "card", ChunksMoulds.Card)
    fun artwork(key: String?) = MouldedShape("artwork\u0000" + key.orEmpty(), ChunksMoulds.Artwork)
    fun banner(key: String?) = MouldedShape("banner\u0000" + key.orEmpty(), ChunksMoulds.Banner)

    private fun of(key: UnifiedTransferKey?, part: String, mould: FrameMould) =
        MouldedShape(part + "\u0000" + key?.let { it.environment.value + "\u0000" + it.storedIdentity() }.orEmpty(), mould)
}

/** The same shape with square top corners on the bounds and upright sides, keeping its uneven lower corners. */
internal fun MouldedShape.flushAbove(): Shape {
    val moulded = this
    return object : Shape {
        override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
            val (_, _, right, left) = moulded.corners(size, density)
            return Outline.Generic(MouldedShapes.outline(listOf(MouldedShapes.Corner(0f, 0f, 0f, 0f),
                MouldedShapes.Corner(size.width, 0f, 0f, 0f),
                MouldedShapes.Corner(size.width, right.y, right.before, right.after),
                MouldedShapes.Corner(0f, left.y, left.before, left.after))))
        }
    }
}

/**
 * The same shape with some corners squared onto the bounds, where another piece of one filled object joins it. [start]
 * and [end] name sides in reading order.
 */
internal fun MouldedShape.joined(topStart: Boolean = false, topEnd: Boolean = false, bottom: Boolean = false): Shape {
    val moulded = this
    return object : Shape {
        override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
            val corners = moulded.corners(size, density)
            val rtl = layoutDirection == LayoutDirection.Rtl
            val square = booleanArrayOf(if (rtl) topEnd else topStart, if (rtl) topStart else topEnd, bottom, bottom)
            return Outline.Generic(MouldedShapes.outline(corners.mapIndexed { index, corner ->
                if (!square[index]) corner else MouldedShapes.Corner(if (index == 1 || index == 2) size.width else 0f,
                    if (index >= 2) size.height else 0f, 0f, 0f)
            }))
        }
    }
}
