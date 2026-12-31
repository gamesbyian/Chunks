package io.github.gamesbyian.chunks

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

// The reference drawing's units: docs/design/ROOT-HEADERS-AND-CONTROL-GEOMETRY.md.
internal const val ROCKER_WIDTH = 116f
internal const val ROCKER_HEIGHT = 65f
internal const val ROCKER_ON = 63f
internal const val ROCKER_TRACK_TOP = 13f

/**
 * The one switch for on/off choices owned by the app: a raised block on a low track. Off is always left and on is right,
 * also in right-to-left layouts, so the position tells the state without colour. With a null [onCheckedChange] the row
 * around it carries the switch role, the label and the touch target. [identity] names the option, never a device, an account
 * or the state. It gives the switch its own slightly irregular shape, the same one on every device.
 */
@Composable
internal fun ChunksSwitch(
    identity: String, checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier,
    enabled: Boolean = true, accent: Color = ColourRole.CONTROL_THUMB.color
) {
    val seed = MouldedShapes.seed(identity)
    val track = remember(seed) { MouldedShapes.track(seed, ROCKER_WIDTH - MouldedShapes.TRACK_INSET) }
    val thumb = remember(seed) { MouldedShapes.block(seed) }
    val top = remember(seed) { MouldedShapes.levelTop(seed, ROCKER_TRACK_TOP) }
    val on by animateFloatAsState(if (checked) 1f else 0f, label = tr("chunks_switch.switch", "switch"))
    val act = if (onCheckedChange == null) Modifier else Modifier.minimumInteractiveComponentSize()
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
    val ground = ChunksColors.Muted
    val edge = ChunksColors.ProgressEdge
    val off = ChunksColors.TextSecondary
    Canvas(modifier.then(act).size(58.dp, 32.5.dp).alpha(if (enabled) 1f else 0.45f)) {
        val unit = minOf(size.width / ROCKER_WIDTH, size.height / ROCKER_HEIGHT)
        val block = lerp(off, accent, on)
        translate((size.width - ROCKER_WIDTH * unit) / 2, (size.height - ROCKER_HEIGHT * unit) / 2) {
            scale(unit, Offset.Zero) {
                translate(top = ROCKER_TRACK_TOP) {
                    drawPath(track, ground)
                    drawPath(track, edge, style = Stroke(1.5f))
                }
                translate(ROCKER_ON * on, top) { with(MouldedShapes) { drawBlock(thumb, block) } }
            }
        }
    }
}

/**
 * The one slider for values owned by the app, with the switch's block and track. Material's slider keeps the range
 * semantics, steps, dragging, tapping and keyboard; only what it draws differs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChunksSlider(
    identity: String, value: Float, onValueChange: (Float) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f, steps: Int = 0, accent: Color = ColourRole.CONTROL_THUMB.color
) {
    val seed = MouldedShapes.seed(identity)
    val thumb = remember(seed) { MouldedShapes.block(seed) }
    val ground = ChunksColors.Muted
    val filled = filledTrack(ground)
    val edge = ChunksColors.ProgressEdge
    val span = valueRange.endInclusive - valueRange.start
    val share = if (span > 0f) ((value - valueRange.start) / span).coerceIn(0f, 1f) else 0f
    val drawnShare by rememberUpdatedState(share)
    // Material ends the track under the middle of the block. Cache its shape at the measured size.
    val trackDrawing = remember(seed, ground, filled, edge) {
        Modifier.drawWithCache {
            val unit = size.height / SLIDER_TRACK_UNITS
            val shape = MouldedShapes.track(seed, size.width / unit + MouldedShapes.TRACK_INSET)
                .apply { translate(Offset(-MouldedShapes.TRACK_INSET, 0f)) }
            val reversed = layoutDirection == LayoutDirection.Rtl
            val stroke = Stroke(1.5f)
            onDrawBehind {
                val done = size.width * drawnShare
                scale(unit, Offset.Zero) { drawPath(shape, ground) }
                clipRect(if (reversed) size.width - done else 0f, -size.height, if (reversed) size.width else done, size.height * 2) {
                    scale(unit, Offset.Zero) { drawPath(shape, filled) }
                }
                scale(unit, Offset.Zero) { drawPath(shape, edge, style = stroke) }
            }
        }
    }
    Slider(value, onValueChange, modifier.alpha(if (enabled) 1f else 0.45f), enabled, valueRange = valueRange, steps = steps,
        thumb = {
            // As tall as a touch target, because the slider can be dragged only where this and the track are.
            Canvas(Modifier.size(SLIDER_BLOCK, 48.dp)) {
                val unit = size.width / MouldedShapes.BLOCK_WIDTH
                translate(top = (size.height - MouldedShapes.BLOCK_HEIGHT * unit) / 2) {
                    scale(unit, Offset.Zero) { with(MouldedShapes) { drawBlock(thumb, accent) } }
                }
            }
        },
        track = { Spacer(Modifier.fillMaxWidth().height(SLIDER_TRACK).then(trackDrawing)) })
}

/** The part of a slider's track up to its value: the same neutral, slightly darker. A dark neutral needs a larger step to show. */
internal fun filledTrack(ground: Color) = lerp(ground, Color.Black, if (ground.luminance() > 0.5f) 0.12f else 0.28f)

private val SLIDER_BLOCK = 26.dp
private val SLIDER_TRACK = 14.dp
private const val SLIDER_TRACK_UNITS = 43f
