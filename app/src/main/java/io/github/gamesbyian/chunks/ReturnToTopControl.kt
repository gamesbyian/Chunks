package io.github.gamesbyian.chunks

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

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

/** On narrow screens and at large text the control takes a strip of its own instead of floating over a card. */
@Composable
internal fun returnToTopDocked(): Boolean =
    LocalConfiguration.current.screenWidthDp < 380 || LocalDensity.current.fontScale >= 1.5f

/** Leaves that strip free beneath the list, only while the control shows. Read in layout, so it never recomposes the list. */
internal fun Modifier.returnToTopStrip(docked: Boolean, visible: State<Boolean>): Modifier = if (!docked) this else
    layout { measurable, constraints ->
        val height = (constraints.maxHeight - if (visible.value) 56.dp.roundToPx() else 0).coerceAtLeast(0)
        val list = measurable.measure(constraints.copy(minHeight = minOf(constraints.minHeight, height), maxHeight = height))
        // Fill the original space: a smaller result would be centred, splitting the strip in two.
        layout(list.width, constraints.maxHeight) { list.place(0, 0) }
    }

internal fun Modifier.returnToTopMargin(docked: Boolean): Modifier =
    padding(end = 16.dp, bottom = if (docked) 4.dp else 16.dp)

/** The overlay and the docked strip use the same derived visibility. */
@Composable
internal fun rememberReturnToTop(
    state: LazyListState, hasTransfers: Boolean, viewport: IntState? = null
): State<Boolean> = remember(state, hasTransfers, viewport) {
    derivedStateOf(structuralEqualityPolicy()) {
        ReturnToTopPolicy.remote(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset,
            viewport?.intValue ?: state.layoutInfo.viewportSize.height, hasTransfers)
    }
}

@Composable
internal fun rememberReturnToTop(state: ScrollState, hasTransfers: Boolean, viewportHeightPx: Int): State<Boolean> =
    remember(state, hasTransfers, viewportHeightPx) {
        derivedStateOf(structuralEqualityPolicy()) {
            ReturnToTopPolicy.local(state.value, state.maxValue, viewportHeightPx, hasTransfers)
        }
    }

internal suspend fun LazyListState.returnToTop(context: Context) {
    if (ReturnToTopPolicy.animationsEnabled(context)) animateScrollToItem(0) else scrollToItem(0)
}

internal suspend fun ScrollState.returnToTop(context: Context) {
    if (ReturnToTopPolicy.animationsEnabled(context)) animateScrollTo(0) else scrollTo(0)
}

/** Shared high-contrast, explicitly labelled and 48dp-minimum scroll action. */
@Composable
internal fun ReturnToTopControl(
    visible: State<Boolean>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!visible.value) return
    BoxWithConstraints(modifier) {
        // A large floating text button can cover the middle of the transfer
        // row below it. At narrow widths and enlarged text, keep its accessible
        // name while making the visible footprint compact and unambiguous.
        val compact = maxWidth < 380.dp || LocalDensity.current.fontScale >= 1.5f
        Button(
            onClick = onClick,
            modifier = Modifier.heightIn(min = 48.dp)
                .semantics { contentDescription = "Back to top" },
            colors = ButtonDefaults.buttonColors(
                containerColor = ChunksColors.Cyan,
                contentColor = ChunksColors.OnAccent
            )
        ) {
            if (compact) ChunksGlyph(R.drawable.chunks_glyph_rate_up, 24.dp)
            else GlyphLabel(R.drawable.chunks_glyph_rate_up, "Back to top")
        }
    }
}
