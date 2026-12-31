package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.RemoteFile
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Presentation of one exact server file and its priority control.
 * On a narrow or large-text screen the action occupies its own row so the
 * full file path, size and priority remain legible. This component never
 * initiates a remote mutation; the owning pager keeps all capability gates.
 */
@Composable
internal fun RemoteFilePageRow(
    index: Int,
    file: RemoteFile,
    priorityLabel: String,
    expanded: Boolean,
    actionEnabled: Boolean,
    onToggle: () -> Unit
) {
    val fileFacts = "${index + 1}. ${file.path} · ${Units.bytes(file.sizeBytes)} · $priorityLabel"
    // The file's own name leads; its folder, size and priority stay beside it.
    val styledFacts = androidx.compose.ui.text.buildAnnotatedString {
        append(fileFacts)
        val end = "${index + 1}. ${file.path}".length
        addStyle(androidx.compose.ui.text.SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold),
            end - file.path.substringAfterLast('/').length, end)
    }
    val fontScale = LocalDensity.current.fontScale
    // This list does not say which files are finished. That is read when one is used.
    val listed = ListedFile(index, file.path, file.sizeBytes, null)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 300.dp || fontScale >= 1.5f
        if (stacked) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FileTypeMark(file.path)
                    Text(styledFacts, modifier = Modifier.weight(1f)
                        .exactValues { bytes(tr("common.size", "Size"), file.sizeBytes) }, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RemoteFilePriorityToggle(index, file, expanded, actionEnabled, onToggle, modifier = Modifier.weight(1f))
                    FileActionsButton(listed)
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FileTypeMark(file.path)
                var cut by remember(fileFacts, expanded) { mutableStateOf(false) }
                Column(Modifier.weight(1f)) { Text(styledFacts, style = MaterialTheme.typography.bodySmall,
                    onTextLayout = { cut = it.hasVisualOverflow },
                    // The condensed row stays compact; expanding the exact file
                    // reveals its complete path without truncation. Speak the
                    // complete identity even when only three lines fit visually.
                    modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), file.sizeBytes) }.semantics {
                        contentDescription = fileFacts
                    },
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis)
                    // A long path never hides the size and priority the rows are compared by. Already spoken above.
                    if (cut) Text("${Units.bytes(file.sizeBytes)} · $priorityLabel", Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.bodySmall)
                }
                RemoteFilePriorityToggle(index, file, expanded, actionEnabled, onToggle)
                FileActionsButton(listed)
            }
        }
    }
}

/** Decorative file-type picture; the row's words carry the full identity. */
@Composable
internal fun FileTypeMark(path: String) = androidx.compose.foundation.Image(
    androidx.compose.ui.res.painterResource(fileTypeIcon(path)), contentDescription = null, modifier = Modifier.size(28.dp))

@Composable
private fun RemoteFilePriorityToggle(
    index: Int,
    file: RemoteFile,
    expanded: Boolean,
    actionEnabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val actionName = if (expanded) tr("remote_file_page_row.close_priority_options", "Close priority options") else tr("remote_file_page_row.change_priority", "Change priority")
    OutlinedButton(onClick = onToggle, enabled = actionEnabled,
        modifier = modifier.heightIn(min = 48.dp).semantics {
            contentDescription = tr("remote_file_page_row.for_file",
                "{actionName} for file {index}: {path}",
                actionName, index + 1, file.path)
            stateDescription = when {
                !actionEnabled -> tr("remote_file_page_row.unavailable_until_the_current_client_view_permits",
                    "Unavailable until the current client view permits priority changes")
                expanded -> tr("common.expanded", "Expanded")
                else -> tr("common.collapsed", "Collapsed")
            }
        }, contentPadding = CompactButtonPadding) {
        Text(if (expanded) tr("common.close", "Close") else tr("common.priority", "Priority"))
    }
}
