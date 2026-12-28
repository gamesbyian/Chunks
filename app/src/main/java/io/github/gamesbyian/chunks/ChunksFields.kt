package io.github.gamesbyian.chunks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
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
    val shape = remember(identity) { MouldedShape(identity, ChunksMoulds.Check) }
    val fill = MaterialTheme.colorScheme.primary
    val mark = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.surface
    val edge = MaterialTheme.colorScheme.onSurfaceVariant
    val off = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED)
    Canvas(modifier.then(act).padding(2.dp).requiredSize(ChoiceSize)) {
        if (checked) {
            drawPath(outline(shape), if (enabled) fill else off)
            val tick = Path().apply {
                moveTo(size.width * .25f, size.height * .53f)
                lineTo(size.width * .43f, size.height * .71f)
                lineTo(size.width * .76f, size.height * .32f)
            }
            drawPath(tick, mark, style = Stroke(2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        } else inset(1.dp.toPx()) { drawPath(outline(shape), if (enabled) edge else off, style = Stroke(2.dp.toPx())) }
    }
}

/** The one radio button: always round, with a dot when chosen. [identity] as for [Checkbox]. */
@Composable
internal fun RadioButton(identity: String, selected: Boolean, onClick: (() -> Unit)?, modifier: Modifier = Modifier,
                         enabled: Boolean = true) {
    val act = if (onClick == null) Modifier else Modifier.minimumInteractiveComponentSize().selectable(selected,
        remember { MutableInteractionSource() }, choiceRipple(), enabled, Role.RadioButton, onClick)
    val shape = remember(identity) { MouldedShapes.seed(identity) }
    val ink = if (!enabled) MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED)
        else if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier.then(act).padding(2.dp).requiredSize(ChoiceSize)) {
        inset(1.dp.toPx()) { drawPath(MouldedShapes.round(shape, size), ink, style = Stroke(2.dp.toPx())) }
        if (selected) inset(size.width * .27f) { drawPath(MouldedShapes.round(shape xor 0x2f, size), ink) }
    }
}

private val ChoiceSize = 20.dp
private const val DISABLED = .38f

@Composable
private fun choiceRipple() = ripple(bounded = false, radius = 20.dp)

private fun DrawScope.outline(shape: MouldedShape): Path = MouldedShapes.outline(shape.corners(Size(size.width, size.height), this))
