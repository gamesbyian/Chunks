package io.github.gamesbyian.chunks

import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * C1: long-press selects any shown text where it stands. A tap, a swipe and a scroll do what they did before,
 * because selection starts only from a long press on the text itself, and that press never also taps a row or
 * button. Copies go through [InformationClipboard]; editors inside keep the system clipboard, so paste works.
 * With a screen reader's touch exploration on, one container would read as a single block, so it is left out:
 * the Select text action covers the same text there.
 */
internal class ProseSelection(val state: SelectionState, val clipboard: InformationClipboard) {
    val active: Boolean get() = state.selectedTexts.isNotEmpty()
    fun copy() {
        if (clipboard.copy(state.selectedTexts.joinToString("\n") { it.text })) state.clear()
    }
}

@Composable
internal fun rememberProseSelection(): ProseSelection {
    val clipboard = rememberInformationClipboard(Unit, sensitive = true) { true }
    return remember(clipboard) { ProseSelection(SelectionState(), clipboard) }
}

@Composable
internal fun ProseSelectionArea(selection: ProseSelection, content: @Composable () -> Unit) {
    val current by rememberUpdatedState(content)
    // Turning a screen reader on or off must not reset what the screen remembers.
    val stable = remember { movableContentOf { current() } }
    if (touchExploration()) { stable(); return }
    val editors = LocalClipboard.current
    val taps = LocalViewConfiguration.current
    val longPressOnly = remember(taps) { LongPressSelection(taps) }
    CompositionLocalProvider(LocalClipboard provides selection.clipboard) {
        SelectionContainer(state = selection.state,
            modifier = Modifier.onFocusChanged { longPressOnly.editing = it.hasFocus && !it.isFocused }) {
            CompositionLocalProvider(LocalClipboard provides editors, LocalViewConfiguration provides longPressOnly) { stable() }
        }
    }
}

/**
 * Compose also selects a word on a double tap, and then the second tap never reaches the button under the text: two
 * quick taps on Back or + acted once. No two taps count as a double tap here, except while a text field is edited.
 */
private class LongPressSelection(private val base: ViewConfiguration) : ViewConfiguration by base {
    var editing = false
    override val doubleTapTimeoutMillis: Long get() = if (editing) base.doubleTapTimeoutMillis else 0
}

@Composable
private fun touchExploration(): Boolean {
    val manager = LocalContext.current.getSystemService(AccessibilityManager::class.java) ?: return false
    var on by remember(manager) { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { on = it }
        manager.addTouchExplorationStateChangeListener(listener)
        on = manager.isTouchExplorationEnabled
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return on
}

/** The whole app window: selectable text, with a reachable copy button while something is selected. */
@Composable
internal fun InPlaceTextSelection(content: @Composable () -> Unit) {
    val selection = rememberProseSelection()
    Box {
        ProseSelectionArea(selection, content)
        if (selection.active) Button(onClick = selection::copy, modifier = Modifier.align(Alignment.BottomCenter).safeDrawingPadding()
            .padding(bottom = 72.dp).heightIn(min = 48.dp).testTag(COPY_SELECTED_TEXT)) { Text(tr("common.copy_selected_text",
                "Copy selected text")) }
    }
}

/** The same button for a dialog's own button row. */
@Composable
internal fun CopySelectedText(selection: ProseSelection) {
    if (selection.active) TextButton(onClick = selection::copy,
        modifier = Modifier.heightIn(min = 48.dp).testTag(COPY_SELECTED_TEXT)) { Text(tr("common.copy_selected_text", "Copy selected text")) }
}

internal const val COPY_SELECTED_TEXT = "chunks.copy_selected_text"
