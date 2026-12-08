package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units

internal data class CopyTextValue(val label: String, val text: String)

/** Scope this to reviewed, already displayed information in the current route. */
@Composable
internal fun TextCopyScope(
    enabled: Boolean,
    generation: Any?,
    sensitive: Boolean,
    isAuthorized: () -> Boolean = { true },
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val authorized by rememberUpdatedState(isAuthorized)
    val lease = if (enabled) {
        remember(context, generation, sensitive) { TextCopyLease(context, sensitive) { authorized() } }
    } else null
    if (lease != null) DisposableEffect(lease) {
        onDispose { lease.revoke() }
    }
    CompositionLocalProvider(LocalTextCopyLease provides lease, content = content)
}

internal val LocalTextCopyLease = staticCompositionLocalOf<TextCopyLease?> { null }

internal class TextCopyLease(
    private val context: Context,
    private val sensitive: Boolean,
    private val isAuthorized: () -> Boolean
) {
    private var active = true

    fun revoke() {
        active = false
    }

    fun copy(value: String): Boolean {
        if (!active || !isAuthorized()) return false
        val label = if (sensitive) "Chunks transfer information" else "Chunks text"
        val clip = ClipData.newPlainText(label, value)
        if (sensitive) {
            // Compatible with ClipDescription.EXTRA_IS_SENSITIVE on API 33+.
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        try {
            val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
            clipboard.setPrimaryClip(clip)
        } catch (_: RuntimeException) {
            Toast.makeText(context, "Could not copy text", Toast.LENGTH_SHORT).show()
            return false
        }
        // Android 13+ confirms the write itself, including when its preview is hidden.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
        return true
    }
}

/** Only the chosen static text enters this container. Editable and consent-gated fields stay outside. */
@Composable
internal fun SelectableInfoText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    values: List<CopyTextValue> = emptyList()
) {
    val lease = LocalTextCopyLease.current
    val actions = if (lease == null || values.isEmpty()) Modifier else Modifier.semantics {
        customActions = values.map { value ->
            CustomAccessibilityAction(value.label) { lease.copy(value.text) }
        }
    }
    if (lease == null) {
        Text(text, style = style, modifier = modifier, color = color)
    } else {
        // Discard an old native selection when either its source or rendered value changes.
        key(lease, text) {
            val platform = LocalClipboard.current
            val clipboard = remember(platform, lease) {
                object : Clipboard by platform {
                    override suspend fun getClipEntry(): ClipEntry? = null

                    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                        val clip = clipEntry?.clipData ?: return
                        if (clip.itemCount == 1) clip.getItemAt(0).text?.let { lease.copy(it.toString()) }
                    }
                }
            }
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                SelectionContainer(modifier = modifier) {
                    Text(text, style = style, modifier = actions, color = color)
                }
            }
        }
    }
}

@Composable
internal fun CopyTextButton(value: CopyTextValue, modifier: Modifier = Modifier) {
    val lease = LocalTextCopyLease.current ?: return
    OutlinedButton(onClick = { lease.copy(value.text) }, modifier = modifier.heightIn(min = 48.dp)) {
        Text(value.label)
    }
}

@Composable
internal fun CopyTextMenu(label: String, values: List<CopyTextValue>, modifier: Modifier = Modifier) {
    val lease = LocalTextCopyLease.current ?: return
    if (values.isEmpty()) return
    var open by remember(lease, values) { mutableStateOf(false) }
    Box(modifier) {
        TextButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            values.forEach { value ->
                DropdownMenuItem(text = { Text(value.label) }, onClick = {
                    open = false
                    lease.copy(value.text)
                })
            }
        }
    }
}

/** The caller keeps navigation and scrolling, and swaps interactive rows for selectable information. */
@Composable
internal fun fileTextSelectionMode(
    generation: Any?,
    enabled: Boolean = true
): Boolean {
    val lease = LocalTextCopyLease.current.takeIf { enabled }
    var selecting by remember(lease, generation) { mutableStateOf(false) }
    if (lease != null) {
        BackHandler(enabled = selecting) { selecting = false }
        TextButton(
            onClick = { selecting = !selecting },
            modifier = Modifier.heightIn(min = 48.dp).semantics {
                stateDescription = if (selecting) "Selecting file text" else "File text selection off"
            }
        ) { Text(if (selecting) "Done selecting file text" else "Select text") }
    }
    return lease != null && selecting
}

@Composable
internal fun SelectableFileFacts(path: String, sizeBytes: Long, status: String) {
    val displayedSize = Units.bytes(sizeBytes)
    val values = listOf(
        CopyTextValue("Copy file name", path.substringAfterLast('/')),
        CopyTextValue("Copy full file path", path),
        CopyTextValue("Copy displayed size", displayedSize),
        CopyTextValue("Copy exact size in bytes", sizeBytes.toString())
    )
    SelectableInfoText(path, MaterialTheme.typography.bodyMedium, values = values.take(2))
    SelectableInfoText("$displayedSize · $status", MaterialTheme.typography.bodySmall)
    CopyTextMenu("Copy file details", values)
}
