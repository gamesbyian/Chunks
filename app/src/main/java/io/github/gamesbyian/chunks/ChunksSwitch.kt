package io.github.gamesbyian.chunks

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

// The approved "Soft asymmetry" rocker, in its own 116 by 65 units: docs/design/ROOT-HEADERS-AND-CONTROL-GEOMETRY.md.
internal const val ROCKER_WIDTH = 116f
internal const val ROCKER_HEIGHT = 65f
private const val THUMB_ON = 63f
private const val THUMB_TOP = 3f
private const val LIP = 4f

private fun shape(data: String): Path = PathParser().parsePathString(data).toPath()
private val track by lazy {
    shape("M10 14 L104 13 Q115 13 115 25 L113 43 Q113 54 102 54 L11 53 Q0 52 0 41 L1 25 Q1 15 10 14Z")
}
private val thumb by lazy {
    shape("M10 1 Q28 -1 43 4 Q50 6 50 17 L48 43 Q47 53 37 54 L12 52 Q1 52 1 41 L3 12 Q3 3 10 1 Z")
}

/**
 * The one switch for on/off choices owned by the app: a raised block on a low track. Off is always left and on is right,
 * also in right-to-left layouts, so the position tells the state without colour. With a null [onCheckedChange] the row
 * around it carries the switch role, the label and the touch target.
 */
@Composable
internal fun ChunksSwitch(
    checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier,
    enabled: Boolean = true, accent: Color = ChunksColors.PurpleLight
) {
    val on by animateFloatAsState(if (checked) 1f else 0f, label = "switch")
    val act = if (onCheckedChange == null) Modifier else Modifier.minimumInteractiveComponentSize()
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
    val ground = ChunksColors.Trough
    val edge = ChunksColors.ProgressEdge
    val off = ChunksColors.TextSecondary
    Canvas(modifier.then(act).size(58.dp, 32.5.dp).alpha(if (enabled) 1f else 0.45f)) {
        val unit = minOf(size.width / ROCKER_WIDTH, size.height / ROCKER_HEIGHT)
        val block = lerp(off, accent, on)
        translate((size.width - ROCKER_WIDTH * unit) / 2, (size.height - ROCKER_HEIGHT * unit) / 2) {
            scale(unit, Offset.Zero) {
                drawPath(track, lerp(ground, accent, 0.3f * on))
                drawPath(track, edge, style = Stroke(1.5f))
                translate(THUMB_ON * on, THUMB_TOP) {
                    translate(top = LIP) { drawPath(thumb, lerp(block, Color.Black, 0.4f)) }
                    drawPath(thumb, block)
                }
            }
        }
    }
}
