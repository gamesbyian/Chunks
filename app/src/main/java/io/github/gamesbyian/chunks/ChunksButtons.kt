package io.github.gamesbyian.chunks

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/** One rounded-rectangle silhouette for every text button; Material's default is a full capsule. */
internal val ChunksButtonShape: Shape = RoundedCornerShape(14.dp)

/** Primary action. Same parameters and behaviour as Material's button, in the Chunks shape. */
@Composable
internal fun Button(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shape: Shape = ChunksButtonShape,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit
) = androidx.compose.material3.Button(onClick, modifier, enabled, shape, colors,
    contentPadding = contentPadding, content = content)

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
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shape: Shape = ChunksButtonShape,
    colors: ButtonColors = secondaryButtonColors(),
    border: BorderStroke? = if (colors == secondaryButtonColors()) null else ButtonDefaults.outlinedButtonBorder(enabled),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit
) = androidx.compose.material3.OutlinedButton(onClick, modifier, enabled, shape, colors, border = border,
    contentPadding = contentPadding) {
    // A label that wraps at large text stays centred in its button.
    androidx.compose.material3.ProvideTextStyle(androidx.compose.ui.text.TextStyle(
        textAlign = androidx.compose.ui.text.style.TextAlign.Center)) { content() }
}

/** Tonal action in the Chunks shape. */
@Composable
internal fun FilledTonalButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shape: Shape = ChunksButtonShape,
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit
) = androidx.compose.material3.FilledTonalButton(onClick, modifier, enabled, shape, colors,
    contentPadding = contentPadding, content = content)

/** For a glyph and label in a half-width button. */
internal val CompactButtonPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)

/** Button content with a library glyph in the button's own ink. The words still carry the meaning. */
@Composable
internal fun GlyphLabel(@DrawableRes icon: Int, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ChunksGlyph(icon, 20.dp.withText())
        Text(label, modifier = Modifier.weight(1f, fill = false))
    }
}
