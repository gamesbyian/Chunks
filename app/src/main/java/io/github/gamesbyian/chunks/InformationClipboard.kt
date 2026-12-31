package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.l10n.tr

/** One foreground write path for reviewed information. Never reads or clears the system clipboard. */
internal class InformationClipboard(
    private val context: Context,
    private val sensitive: Boolean,
    private val authorized: () -> Boolean
) : Clipboard {
    private var attached = true

    fun dispose() {
        attached = false
    }

    fun copy(text: CharSequence): Boolean {
        if (!attached || text.isEmpty() || !authorized()) return false
        val copied = try {
            nativeClipboard.setPrimaryClip(plainTextClip(text, sensitive))
            true
        } catch (_: RuntimeException) {
            false
        }
        if (!copied || Build.VERSION.SDK_INT < 33) {
            Toast.makeText(context, if (copied) tr("common.copied", "Copied") else tr("information_clipboard.couldnt_copy_text", "Couldn't copy text"), Toast.LENGTH_SHORT).show()
        }
        return copied
    }

    override val nativeClipboard: ClipboardManager
        get() = context.getSystemService(ClipboardManager::class.java)

    override suspend fun getClipEntry(): ClipEntry? = null

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val text = clipEntry?.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text ?: return
        copy(text)
    }

    companion object {
        fun plainTextClip(text: CharSequence, sensitive: Boolean): ClipData =
            ClipData.newPlainText(tr("information_clipboard.chunks_text", "Chunks text"), text.toString()).apply {
                if (sensitive) {
                    description.extras = PersistableBundle().apply {
                        val flag = if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE
                            else "android.content.extra.IS_SENSITIVE"
                        putBoolean(flag, true)
                    }
                }
            }
    }
}

@Composable
internal fun rememberInformationClipboard(
    generation: Any,
    sensitive: Boolean,
    authorized: () -> Boolean
): InformationClipboard {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val current = rememberUpdatedState(authorized)
    val clipboard = remember(context, lifecycle, generation, sensitive) {
        InformationClipboard(context, sensitive) {
            lifecycle.currentState == Lifecycle.State.RESUMED && current.value()
        }
    }
    DisposableEffect(clipboard) {
        onDispose { clipboard.dispose() }
    }
    return clipboard
}

/** Use only around authorized, displayable information. Editors and action controls stay outside. */
@Composable
internal fun SelectableInformation(clipboard: InformationClipboard, content: @Composable () -> Unit) {
    androidx.compose.runtime.key(clipboard) {
        // Keep selection in the open generation only, outside saved instance state.
        val selection = remember { SelectionState() }
        fun copySelection(): Boolean {
            val selected = selection.selectedTexts.joinToString("\n") { it.text }
            return clipboard.copy(selected).also { copied ->
                if (copied) selection.clear()
            }
        }
        val accessible = Modifier.filterTextContextMenuComponents { item ->
            item.key === TextContextMenuKeys.CopyKey || item.key === TextContextMenuKeys.SelectAllKey
        }.semantics {
            customActions = buildList {
                add(CustomAccessibilityAction(tr("information_clipboard.select_all_text", "Select all text")) {
                    selection.selectAll()
                    true
                })
                if (selection.selectedTexts.isNotEmpty()) {
                    add(CustomAccessibilityAction(tr("common.copy_selected_text", "Copy selected text"), ::copySelection))
                }
            }
        }
        CompositionLocalProvider(LocalClipboard provides clipboard) {
            Column {
                SelectionContainer(state = selection, modifier = accessible, content = content)
                if (selection.selectedTexts.isNotEmpty()) {
                    TextButton(onClick = { copySelection() }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("common.copy_selected_text", "Copy selected text"))
                    }
                }
            }
        }
    }
}

/**
 * C1: an informational message (error, refusal or status) that can be selected
 * and copied while it is the one displayed. The message text itself is the
 * generation: a newer message discards any selection of the older one. Messages
 * can name paths or sources, so copies carry sensitive clipboard metadata.
 */
@Composable
internal fun SelectableMessage(
    message: String,
    modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified,
    style: androidx.compose.ui.text.TextStyle = androidx.compose.material3.LocalTextStyle.current
) {
    val clipboard = rememberInformationClipboard(message, sensitive = true) { true }
    SelectableInformation(clipboard) { Text(message, modifier = modifier, color = color, style = style) }
}
