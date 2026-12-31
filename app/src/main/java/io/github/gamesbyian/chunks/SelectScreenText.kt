package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.gamesbyian.chunks.l10n.tr

/**
 * C1 Select text for any screen or dialog. It lists the text the window has
 * already composed, so it can never show more than the person is looking at:
 * nothing is fetched, a locked screen contributes only its lock text, and
 * editable and password fields are left out. The review is modal, so no row,
 * selection, drag or button underneath can act while text is being selected.
 */
internal data class ScreenTextItem(val nodeId: Int, val text: String, val copied: String = text)

/** Marks the part of the window that one Select text action covers. */
internal val SelectTextRegion = SemanticsPropertyKey<Boolean>("ChunksSelectTextRegion")
internal var SemanticsPropertyReceiver.selectTextRegion by SelectTextRegion

internal const val SELECT_TEXT_ACTION = "select-screen-text"
internal const val SELECT_TEXT_REVIEW = "select-screen-text-review"

/** Visible information under [root] in layout order. Button labels, editors and secrets are not information. */
internal fun screenTextItems(root: SemanticsNode): List<ScreenTextItem> {
    val items = ArrayList<ScreenTextItem>()

    fun collect(node: SemanticsNode) {
        val config = node.config
        if (config.getOrNull(SemanticsProperties.Password) != null ||
            config.getOrNull(SemanticsProperties.EditableText) != null ||
            config.getOrNull(SemanticsProperties.HideFromAccessibility) != null ||
            config.getOrNull(SemanticsProperties.TestTag) == SELECT_TEXT_ACTION) return
        val start = items.size
        for (text in config.getOrNull(SemanticsProperties.Text).orEmpty()) {
            if (text.text.isNotBlank()) items.add(ScreenTextItem(node.id, text.text))
        }
        node.children.forEach(::collect)
        // A lone label names an action. A button holding several texts is a row of information.
        if (config.getOrNull(SemanticsProperties.Role) == Role.Button && items.size - start <= 1) {
            if (items.size != start) items.removeAt(start)
            return
        }
        for (value in config.getOrNull(ExactValues).orEmpty()) {
            items.add(ScreenTextItem(node.id, "Exact · $value", value.value))
        }
    }

    collect(root)
    return items
}

private fun selectTextRegionOf(node: SemanticsNode): SemanticsNode? =
    if (node.config.getOrNull(SelectTextRegion) == true) node
    else node.children.firstNotNullOfOrNull(::selectTextRegionOf)

/** The "Select text" action and its review. It reads the marked region, or the whole window of a dialog. */
@Composable
internal fun SelectTextAction(modifier: Modifier = Modifier) {
    val view = LocalView.current
    var open by remember(view) { mutableStateOf<List<ScreenTextItem>?>(null) }

    fun read(): List<ScreenTextItem> {
        val root = (view as? RootForTest)?.semanticsOwner?.unmergedRootSemanticsNode ?: return emptyList()
        return screenTextItems(selectTextRegionOf(root) ?: root)
    }

    TextButton(
        onClick = { open = read() },
        modifier = modifier.heightIn(min = 48.dp).testTag(SELECT_TEXT_ACTION)
    ) { Text(tr("common.select_text", "Select text"), style = MaterialTheme.typography.labelMedium) }

    open?.let { items ->
        ScreenTextReview(items, stillShown = { wanted ->
            // Compose can reuse a node when its text changes or its scope becomes locked.
            read().toHashSet().containsAll(wanted)
        }, onDone = { open = null })
    }
}

@Composable
private fun ScreenTextReview(
    items: List<ScreenTextItem>,
    stillShown: (List<ScreenTextItem>) -> Boolean,
    onDone: () -> Unit
) {
    var stale by remember(items) { mutableStateOf(false) }
    // Leaving the app discards the snapshot; nothing is kept for a later return.
    LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { onDone() }
    val clipboard = rememberInformationClipboard(items, sensitive = true) { true }
    // Compose's selection clipboard receives the selected text without its source node IDs.
    // Authorize that route against the complete review; explicit buttons know their own sources.
    fun authorize(wanted: List<ScreenTextItem>): Boolean = stillShown(wanted).also { if (!it) stale = true }
    val selectionClipboard = rememberInformationClipboard(items, sensitive = true) { authorize(items) }

    fun copy(wanted: List<ScreenTextItem>) {
        if (!authorize(wanted)) return
        clipboard.copy(wanted.singleOrNull()?.copied ?: wanted.joinToString("\n") { it.text })
    }

    AlertDialog(
        onDismissRequest = onDone,
        modifier = Modifier.testTag(SELECT_TEXT_REVIEW),
        title = { Text(tr("common.select_text", "Select text"), Modifier.semantics { heading() }) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (items.isEmpty()) Text(tr("select_screen_text.there_is_no_text_to_select_here", "There is no text to select here."))
                if (stale) Text(tr("select_screen_text.this_screen_has_changed_close_and_choose",
                    "This screen has changed. Close and choose Select text again."),
                    color = MaterialTheme.colorScheme.error)
                SelectableInformation(selectionClipboard) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items.forEach { item ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f).padding(end = 4.dp)) { Text(item.text) }
                                androidx.compose.foundation.text.selection.DisableSelection {
                                    TextButton(
                                        onClick = { copy(listOf(item)) },
                                        modifier = Modifier.heightIn(min = 48.dp).semantics {
                                            contentDescription = tr("select_screen_text.copy", "Copy {itemText}", item.text.take(80))
                                        }
                                    ) { Text(tr("common.copy", "Copy")) }
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text(tr("common.done", "Done")) } },
        dismissButton = {
            if (items.isNotEmpty()) TextButton(onClick = { copy(items) }) { Text(tr("select_screen_text.copy_all", "Copy all")) }
        }
    )
}
