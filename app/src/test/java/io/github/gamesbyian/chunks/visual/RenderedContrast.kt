package io.github.gamesbyian.chunks.visual

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.captureToImage

/**
 * WCAG contrast between a rendered control's dominant colour (its background)
 * and the colour that contrasts most with it (its text or outline). Measures
 * actual pixels, so it catches a theme default that the source does not show.
 * Pass the unmerged Text node, not its button, so an outline is not mistaken
 * for the words.
 */
internal fun SemanticsNodeInteraction.renderedContrast(): Double {
    val pixels = captureToImage().toPixelMap()
    val counts = HashMap<Int, Int>()
    for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
        val c = pixels[x, y]
        if (c.alpha > 0.9f) counts.merge(argb(c), 1, Int::plus)
    }
    val background = Color(counts.maxBy { it.value }.key)
    val bgL = background.luminance().toDouble()
    // By ratio, not by difference: on a mid-tone button, a corner of the pale screen behind it differs more than black ink does.
    return counts.keys.maxOf { ink ->
        val inkL = Color(ink).luminance().toDouble()
        (maxOf(inkL, bgL) + 0.05) / (minOf(inkL, bgL) + 0.05)
    }
}

private fun argb(c: Color): Int =
    ((c.alpha * 255).toInt() shl 24) or ((c.red * 255).toInt() shl 16) or
        ((c.green * 255).toInt() shl 8) or (c.blue * 255).toInt()

/**
 * Text nodes below 4.5:1 among those fully visible and enabled right now.
 * A line cut by the viewport edge has no text pixels to measure, and a
 * disabled control (any ancestor carries Disabled) is exempt under WCAG 1.4.3.
 */
internal fun SemanticsNodeInteractionsProvider.lowContrastText(
    tag: String, rootHeightPx: Int, density: Float, minimum: Double = 4.5
): Pair<Int, List<String>> {
    val visible = contrastTextNodes(rootHeightPx, density)
    val low = visible.mapNotNull { node ->
        val selected = SemanticsMatcher("same rendered Text node") { it.id == node.id }
        val c = onNode(selected, useUnmergedTree = true).renderedContrast()
        if (c >= minimum) null
        else "$tag ${"%.2f".format(c)}:1 " +
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString().orEmpty().take(70)
    }
    return visible.size to low
}

internal fun SemanticsNodeInteractionsProvider.contrastTextNodes(rootHeightPx: Int, density: Float): List<SemanticsNode> =
    onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
        .filter { node ->
            val bounds = node.boundsInRoot
            bounds.height >= 12f * density && bounds.width >= 4f && bounds.top >= 0f && bounds.bottom <= rootHeightPx &&
                generateSequence(node) { it.parent }.none { it.config.contains(SemanticsProperties.Disabled) }
        }
