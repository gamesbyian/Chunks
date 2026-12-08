package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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

/** Presentation of reviewed typed-client paths. The caller suspends priority controls while active. */
@Composable
internal fun protocolFileTextMode(owner: DetailCopyOwner?, files: List<ClientFile>, enabled: Boolean): Boolean {
    if (owner == null || !enabled || files.isEmpty() || files.size > 12_000) return false
    var selecting by remember(owner.generation, files) { mutableStateOf(false) }
    var requestedPage by remember(owner.generation, files) { mutableIntStateOf(0) }
    BackHandler(enabled = selecting) { selecting = false }
    OutlinedButton(onClick = { selecting = !selecting },
        modifier = Modifier.heightIn(min = 48.dp).semantics {
            stateDescription = if (selecting) "Selecting file text" else "File list"
        }) { Text(if (selecting) "Done selecting text" else "Select text") }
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
                    Text("File ${file.index + 1} · ${file.sizeBytes} bytes · " + file.priority.name.lowercase(),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            OutlinedButton(onClick = { clipboard.copy(file.path) },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Copy full file path") }
        }
    }
    return selecting
}
