package io.github.gamesbyian.chunks

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.random.Random

/** How far a button's outline may differ from an even rounded rectangle. The only place to tune it. */
internal object ChunksButtonMould {
    /** Nominal corner of an ordinary button, and of the larger action tiles and footer tabs. */
    val Corner = 14.dp
    val TileCorner = 16.dp
    /** A corner's curve reaches this much of the nominal corner along each side. Even the tightest stays soft. */
    const val TightestCurve = .85f
    const val WidestCurve = 1.6f
    /** The two sides of one corner may differ by up to this share. */
    const val CornerSkew = .14f
    /** A corner point sits up to this far inside its bounds, which gives the sides their slight angle. */
    val Lean = 2.4.dp
    /** No corner point moves by more than this share of the button's shorter side, so small buttons stay even. */
    const val LargestLean = .05f
}

/**
 * The outline of one button, from the same family as the switches, sliders, progress bars and piece maps: four soft
 * corners joined by straight sides, always inside the button's own bounds, so layout and touch targets are unchanged.
 * [seed] alone decides its character. It must name what the button is for and never its state.
 */
internal data class MouldedButtonShape(val seed: Int, val corner: Dp = ChunksButtonMould.Corner) : Shape {
    constructor(identity: String, corner: Dp = ChunksButtonMould.Corner) : this(MouldedShapes.seed(identity), corner)

    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Generic(MouldedShapes.outline(corners(size, density)))

    /** Clockwise from the top left, in pixels. */
    fun corners(size: Size, density: Density): List<MouldedShapes.Corner> = with(ChunksButtonMould) {
        val random = Random(seed)
        val lean = with(density) { minOf(Lean.toPx(), size.minDimension * LargestLean) }
        val curve = with(density) { corner.toPx() }
        listOf(Offset(0f, 0f), Offset(1f, 0f), Offset(1f, 1f), Offset(0f, 1f)).map { at ->
            val inX = random.nextFloat() * lean
            val inY = random.nextFloat() * lean
            val reach = curve * (TightestCurve + random.nextFloat() * (WidestCurve - TightestCurve))
            val skew = (random.nextFloat() * 2 - 1) * CornerSkew
            MouldedShapes.Corner(if (at.x == 0f) inX else size.width - inX, if (at.y == 0f) inY else size.height - inY,
                reach * (1 + skew), reach * (1 - skew))
        }
    }
}
