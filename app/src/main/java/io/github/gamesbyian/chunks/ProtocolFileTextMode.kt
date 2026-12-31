package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.l10n.tr

/** Presentation of reviewed typed-client paths. The caller suspends priority controls while active. */
@Composable
internal fun protocolFileTextMode(owner: DetailCopyOwner?, files: List<ClientFile>, enabled: Boolean): Boolean {
    if (owner == null || !enabled || files.isEmpty() || files.size > 12_000) return false
    var selecting by remember(owner.generation, files) { mutableStateOf(false) }
    var requestedPage by remember(owner.generation, files) { mutableIntStateOf(0) }
    PartBackHandler(enabled = selecting) { selecting = false }
    OutlinedButton(onClick = { selecting = !selecting },
        modifier = Modifier.heightIn(min = 48.dp).semantics {
            stateDescription = if (selecting) tr("common.selecting_file_text", "Selecting file text") else tr("common.file_list", "File list")
        }) { Text(if (selecting) tr("common.done_selecting_text", "Done selecting text") else tr("common.select_text", "Select text")) }
    if (selecting) {
        val page = FilePages.select(files.size, requestedPage)
        val ordered = remember(files) { files.sortedBy { it.index } }
        RemoteFilePagerControls(page, files.size,
            onPrevious = { requestedPage = page.number - 1 }, onNext = { requestedPage = page.number + 1 })
        for (index in page.firstIndex until page.endExclusive) {
            val file = ordered[index]
            val clipboard = rememberInformationClipboard(Triple(owner.generation, page.number, file), sensitive = true) {
                selecting && owner.current()
            }
            SelectableInformation(clipboard) {
                Column {
                    Text(file.path, style = MaterialTheme.typography.bodySmall)
                    Text(tr("protocol_file_text_mode.file_bytes",
                        "File {index} · {sizeBytes} bytes · {priorityName}",
                        file.index + 1, file.sizeBytes, file.priority.name.lowercase()),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            OutlinedButton(onClick = { clipboard.copy(file.path) },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.copy_full_file_path", "Copy full file path")) }
        }
    }
    return selecting
}
