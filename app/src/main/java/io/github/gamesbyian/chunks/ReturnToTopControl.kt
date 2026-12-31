package io.github.gamesbyian.chunks

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Pure visibility rules: never changes the queue, filter, selection, server or engine.
 * Do not show on empty lists or when the list has not moved about a viewport.
 */
internal object ReturnToTopPolicy {
    fun remote(
        firstVisibleIndex: Int,
        firstVisibleOffsetPx: Int,
        viewportHeightPx: Int,
        hasTransfers: Boolean
    ): Boolean = hasTransfers && viewportHeightPx > 0 &&
        (firstVisibleIndex >= 2 || firstVisibleOffsetPx >= viewportHeightPx)

    fun local(
        scrollPx: Int,
        maxScrollPx: Int,
        viewportHeightPx: Int,
        hasTransfers: Boolean
    ): Boolean = hasTransfers && viewportHeightPx > 0 &&
        maxScrollPx >= viewportHeightPx && scrollPx >= viewportHeightPx * 3 / 4

    /** Respect the Android animator-duration setting (including animation disabled). */
    fun animationsEnabled(context: Context): Boolean =
        try {
            Settings.Global.getFloat(context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
        } catch (_: Exception) {
            false // Unknown system setting: the instant jump is the safe option.
        }
}

/** How long the control stays after the last movement of the list. */
internal const val RETURN_TO_TOP_LINGER_MS = 2_000L

/**
 * True while [far] from the top and the list is moving, by finger, fling or animation, and for
 * [RETURN_TO_TOP_LINGER_MS] after it last moved. A list that only changes its rows has not moved.
 */
@Composable
private fun rememberRecentlyScrolled(state: ScrollableState, far: State<Boolean>): State<Boolean> {
    val recent = remember(state) { mutableStateOf(false) }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress }.collectLatest { moving ->
            if (moving) recent.value = true
            else if (recent.value) {
                delay(RETURN_TO_TOP_LINGER_MS)
                recent.value = false
            }
        }
    }
    return remember(state, far) { derivedStateOf(structuralEqualityPolicy()) { far.value && recent.value } }
}

@Composable
internal fun rememberReturnToTop(
    state: LazyListState, hasTransfers: Boolean, viewport: IntState? = null
): State<Boolean> = rememberRecentlyScrolled(state, remember(state, hasTransfers, viewport) {
    derivedStateOf(structuralEqualityPolicy()) {
        ReturnToTopPolicy.remote(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset,
            viewport?.intValue ?: state.layoutInfo.viewportSize.height, hasTransfers)
    }
})

@Composable
internal fun rememberReturnToTop(state: ScrollState, hasTransfers: Boolean, viewportHeightPx: Int): State<Boolean> =
    rememberRecentlyScrolled(state, remember(state, hasTransfers, viewportHeightPx) {
        derivedStateOf(structuralEqualityPolicy()) {
            ReturnToTopPolicy.local(state.value, state.maxValue, viewportHeightPx, hasTransfers)
        }
    })

internal suspend fun LazyListState.returnToTop(context: Context) {
    if (ReturnToTopPolicy.animationsEnabled(context)) animateScrollToItem(0) else scrollToItem(0)
}

internal suspend fun ScrollState.returnToTop(context: Context) {
    if (ReturnToTopPolicy.animationsEnabled(context)) animateScrollTo(0) else scrollTo(0)
}

private val ReturnShape = MouldedButtonShape("return-to-top", 12.dp)

/**
 * A small chunk that floats over the end of the list. It takes no room, so nothing moves when it comes and goes, and it
 * takes no touch outside itself. Tapping the footer's current destination also returns to the top.
 */
@Composable
internal fun ReturnToTopControl(
    visible: State<Boolean>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(visible.value, modifier.padding(end = ScreenInset, bottom = 12.dp), enter = fadeIn(tween(60)), exit = fadeOut(tween(260))) {
        Box(Modifier.size(48.dp).clip(ReturnShape).background(RETURN_CYAN)
            .clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = tr("return_to_top_control.back_to_top",
                "Back to top") },
            contentAlignment = Alignment.Center) {
            ChunksGlyph(R.drawable.chunks_glyph_rate_up, 28.dp, Color.Black)
        }
    }
}

/** The bright cyan with a black arrow in both themes. */
private val RETURN_CYAN = FooterDestination.TRANSFERS.colour
