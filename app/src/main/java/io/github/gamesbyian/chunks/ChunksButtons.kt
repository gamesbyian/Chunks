package io.github.gamesbyian.chunks

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * Every button has its own slightly irregular outline (see [MouldedShape]). [content] marks the button in the
 * source, so it keeps that outline whatever its label or state. A shared wrapper whose content is one lambda for many
 * buttons passes a shape with its own name instead.
 */
private fun buttonShape(content: Any): Shape = MouldedShape(ContentUse.of(content), ChunksMoulds.Button)

/** Primary action. Same parameters and behaviour as Material's button, in the Chunks shape. */
@Composable
internal fun Button(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shape: Shape? = null,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    contentPadding: PaddingValues = LocalButtonPadding.current, content: @Composable RowScope.() -> Unit
) = androidx.compose.material3.Button(onClick, modifier, enabled, shape ?: buttonShape(content), colors,
    contentPadding = contentPadding) { Centred(content) }

/** Quiet filled tile for secondary actions: a tint of the text colour, so it sits on any surface. */
@Composable
private fun secondaryButtonColors() = ButtonDefaults.outlinedButtonColors(
    containerColor = ChunksColors.Text.copy(alpha = .1f), contentColor = ChunksColors.Text,
    disabledContainerColor = ChunksColors.Text.copy(alpha = .04f))

/**
 * Secondary action: the design sheet's dark tile (Edit, Share) rather than an outline. Callers that
 * pass their own [colors] keep Material's outline.
 */
@Composable
internal fun OutlinedButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shape: Shape? = null,
    colors: ButtonColors = secondaryButtonColors(),
    border: BorderStroke? = if (colors == secondaryButtonColors()) null else ButtonDefaults.outlinedButtonBorder(enabled),
    contentPadding: PaddingValues = LocalButtonPadding.current, content: @Composable RowScope.() -> Unit
) = androidx.compose.material3.OutlinedButton(onClick, modifier, enabled, shape ?: buttonShape(content), colors, border = border,
    contentPadding = contentPadding) { Centred(content) }

/** A label that wraps in a narrow button or at large text stays centred. */
@Composable
private fun RowScope.Centred(content: @Composable RowScope.() -> Unit) = androidx.compose.material3.ProvideTextStyle(
    androidx.compose.ui.text.TextStyle(textAlign = androidx.compose.ui.text.style.TextAlign.Center)) { content() }

/** Tonal action in the Chunks shape. */
@Composable
internal fun FilledTonalButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shape: Shape? = null,
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(),
    contentPadding: PaddingValues = LocalButtonPadding.current, content: @Composable RowScope.() -> Unit
) = androidx.compose.material3.FilledTonalButton(onClick, modifier, enabled, shape ?: buttonShape(content), colors,
    contentPadding = contentPadding) { Centred(content) }

/** For a glyph and label in a half-width button. */
internal val CompactButtonPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)

/** A button's own padding, unless it names another. Smaller in a [ResponsiveActionGroup], which shares a row out. */
internal val LocalButtonPadding = compositionLocalOf { ButtonDefaults.ContentPadding }

/** Button content with a library glyph in the button's own ink. The words still carry the meaning. */
@Composable
internal fun GlyphLabel(@DrawableRes icon: Int, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ChunksGlyph(icon, 20.dp.withText())
        Text(label, modifier = Modifier.weight(1f, fill = false))
    }
}
