package io.github.gamesbyian.chunks

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/** The words that say what a field is for mark it in the source, so it keeps its outline in every state. */
private fun fieldShape(label: Any?, placeholder: Any?, supporting: Any?) =
    MouldedShape(ContentUse.of(label ?: placeholder ?: supporting), ChunksMoulds.Field)

/** Material's outlined text field with every behaviour of its own, in the field's slightly irregular outline. */
@Composable
internal fun OutlinedTextField(
    value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    readOnly: Boolean = false, textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null, placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null, trailingIcon: @Composable (() -> Unit)? = null,
    prefix: @Composable (() -> Unit)? = null, suffix: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null, isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default, keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false, maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE, minLines: Int = 1,
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors()
) = androidx.compose.material3.OutlinedTextField(value, onValueChange, modifier, enabled, readOnly, textStyle, label, placeholder,
    leadingIcon, trailingIcon, prefix, suffix, supportingText, isError, visualTransformation, keyboardOptions, keyboardActions,
    singleLine, maxLines, minLines, shape = fieldShape(label, placeholder, supportingText), colors = colors)

@Composable
internal fun OutlinedTextField(
    value: TextFieldValue, onValueChange: (TextFieldValue) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    readOnly: Boolean = false, textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null, placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null, trailingIcon: @Composable (() -> Unit)? = null,
    prefix: @Composable (() -> Unit)? = null, suffix: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null, isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default, keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false, maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE, minLines: Int = 1,
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors()
) = androidx.compose.material3.OutlinedTextField(value, onValueChange, modifier, enabled, readOnly, textStyle, label, placeholder,
    leadingIcon, trailingIcon, prefix, suffix, supportingText, isError, visualTransformation, keyboardOptions, keyboardActions,
    singleLine, maxLines, minLines, shape = fieldShape(label, placeholder, supportingText), colors = colors)

/**
 * The one checkbox: square, with a clear tick. [identity] names the choice and never its state, and gives the box its
 * own slightly irregular outline. With a null [onCheckedChange] the row around it carries the role and the touch target.
 */
@Composable
internal fun Checkbox(identity: String, checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier,
                      enabled: Boolean = true) {
    val act = if (onCheckedChange == null) Modifier else Modifier.minimumInteractiveComponentSize().toggleable(checked,
        remember { MutableInteractionSource() }, choiceRipple(), enabled, Role.Checkbox, onCheckedChange)
    val active by rememberUpdatedState(checked)
    val fill by rememberUpdatedState(if (enabled) ColourRole.CONTROL_CHOICE.color
        else MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED))
    val mark by rememberUpdatedState(if (enabled) ChunksColors.OnAccent else MaterialTheme.colorScheme.surface)
    val edge by rememberUpdatedState(if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
        else MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED))
    val drawing = remember(identity) {
        val shape = MouldedShape(identity, ChunksMoulds.Check)
        Modifier.drawWithCache {
            val margin = 1.dp.toPx()
            val inside = Size(size.width - 2 * margin, size.height - 2 * margin)
            val face = MouldedShapes.outline(shape.corners(size, this))
            val frame = MouldedShapes.outline(shape.corners(inside, this)).apply { translate(Offset(margin, margin)) }
            val tick = Path().apply {
                moveTo(size.width * .25f, size.height * .53f)
                lineTo(size.width * .43f, size.height * .71f)
                lineTo(size.width * .76f, size.height * .32f)
            }
            val tickStroke = Stroke(2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val frameStroke = Stroke(2.dp.toPx())
            onDrawBehind {
                if (active) {
                    drawPath(face, fill)
                    drawPath(tick, mark, style = tickStroke)
                } else drawPath(frame, edge, style = frameStroke)
            }
        }
    }
    Spacer(modifier.then(act).padding(2.dp).requiredSize(ChoiceSize).then(drawing))
}

/** The one radio button: always round, with a dot when chosen. [identity] as for [Checkbox]. */
@Composable
internal fun RadioButton(identity: String, selected: Boolean, onClick: (() -> Unit)?, modifier: Modifier = Modifier,
                         enabled: Boolean = true) {
    val act = if (onClick == null) Modifier else Modifier.minimumInteractiveComponentSize().selectable(selected,
        remember { MutableInteractionSource() }, choiceRipple(), enabled, Role.RadioButton, onClick)
    val active by rememberUpdatedState(selected)
    val ink by rememberUpdatedState(if (!enabled) MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED)
        else if (selected) ColourRole.CONTROL_CHOICE.color else MaterialTheme.colorScheme.onSurfaceVariant)
    val drawing = remember(identity) {
        val seed = MouldedShapes.seed(identity)
        Modifier.drawWithCache {
            fun roundInset(seed: Int, margin: Float) =
                MouldedShapes.round(seed, Size(size.width - 2 * margin, size.height - 2 * margin))
                    .apply { translate(Offset(margin, margin)) }
            val frame = roundInset(seed, 1.dp.toPx())
            val dot = roundInset(seed xor 0x2f, size.width * .27f)
            val stroke = Stroke(2.dp.toPx())
            onDrawBehind {
                drawPath(frame, ink, style = stroke)
                if (active) drawPath(dot, ink)
            }
        }
    }
    Spacer(modifier.then(act).padding(2.dp).requiredSize(ChoiceSize).then(drawing))
}

private val ChoiceSize = 20.dp
private const val DISABLED = .38f

@Composable
private fun choiceRipple() = ripple(bounded = false, radius = 20.dp)
