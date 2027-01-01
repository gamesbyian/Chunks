package io.github.gamesbyian.chunks.media.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksGlyph
import io.github.gamesbyian.chunks.ChunksMoulds
import io.github.gamesbyian.chunks.MouldedShape
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.ReturnToTopPolicy
import io.github.gamesbyian.chunks.l10n.tr
import kotlinx.coroutines.delay

private const val SHOWN_MILLIS = 3_000L

/** Which picture is offering Edit artwork, so that a touch anywhere else takes the offer away. */
internal class ArtworkRevealArea {
    var bounds = Rect.Zero
    var hide: (() -> Unit)? = null
}

internal val LocalArtworkRevealArea = staticCompositionLocalOf<ArtworkRevealArea?> { null }

/** Watches touches without taking them: one outside the revealed picture hides its button. */
internal fun Modifier.dismissesArtworkReveal(area: ArtworkRevealArea): Modifier = composed {
    val origin = remember { arrayOf(Offset.Zero) }
    onGloballyPositioned { origin[0] = it.positionInRoot() }.pointerInput(area) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!area.bounds.contains(origin[0] + down.position)) area.hide?.invoke()
        }
    }
}

/**
 * A picture in Details whose tap offers Edit artwork over its upper corner for a few seconds. The tap changes nothing
 * and the button takes no room; [edit] opens what the permanent Artwork button opens.
 */
@Composable
internal fun ArtworkEditReveal(identity: Any?, edit: () -> Unit, labelled: Boolean, modifier: Modifier = Modifier,
                               picture: @Composable () -> Unit) {
    // Taps since the button was last hidden. Another picture or transfer starts again from hidden.
    var taps by remember(identity) { mutableIntStateOf(0) }
    val context = LocalContext.current
    val accessibility = LocalAccessibilityManager.current
    val area = LocalArtworkRevealArea.current
    LaunchedEffect(identity, taps) {
        if (taps > 0) {
            delay(maxOf(SHOWN_MILLIS, accessibility?.calculateRecommendedTimeoutMillis(SHOWN_MILLIS, containsIcons = true,
                containsText = labelled, containsControls = true) ?: 0L))
            taps = 0
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { taps = 0 }
    val hide = remember(identity) { { taps = 0 } }
    DisposableEffect(area, hide) { onDispose { if (area?.hide === hide) area.hide = null } }
    val reveal = tr("artwork_edit_reveal.show_edit_artwork", "Show Edit artwork")
    Box(modifier.onGloballyPositioned { if (taps > 0) area?.bounds = it.boundsInRoot() }
        .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = reveal) {
            area?.hide?.takeIf { it !== hide }?.invoke()
            area?.hide = hide
            taps++
        }, propagateMinConstraints = true) {
        picture()
        Box(Modifier.matchParentSize()) {
            AnimatedVisibility(taps > 0, Modifier.align(Alignment.TopEnd), enter = EnterTransition.None,
                exit = if (ReturnToTopPolicy.animationsEnabled(context)) fadeOut(tween(300)) else ExitTransition.None) {
                val name = tr("artwork_edit_reveal.edit_artwork", "Edit artwork")
                val shape = remember { MouldedShape("edit-artwork", ChunksMoulds.Button) }
                Row(Modifier.padding(4.dp).sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(shape)
                    .background(ChunksColors.Surface).clickable(role = Role.Button) { taps = 0; edit() }
                    .testTag("artwork-edit-reveal").semantics(mergeDescendants = true) { contentDescription = name }
                    .padding(horizontal = if (labelled) 12.dp else 0.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically) {
                    ChunksGlyph(R.drawable.chunks_glyph_rename, 22.dp)
                    if (labelled) Text(name, style = MaterialTheme.typography.labelLarge, color = ChunksColors.Text)
                }
            }
        }
    }
}
