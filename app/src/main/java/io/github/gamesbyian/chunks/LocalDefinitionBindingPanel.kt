package io.github.gamesbyian.chunks

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalDefinitionBinding
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalPeerLayers
import io.github.gamesbyian.chunks.rpc.readAtMost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalDefinitionBindingPanel(row: LocalTransferStatus, onConfirm: (LocalDefinitionBinding) -> Unit) {
    val engine = LocalEngineHolder.current() ?: return
    key(engine, row.infoHash, row.nativeReviewToken, row.savePath) {
        val resolver = LocalContext.current.applicationContext.contentResolver
        val scope = rememberCoroutineScope()
        var choosing by remember { mutableStateOf(false) }
        var payload by remember { mutableStateOf(false) }
        var reading by remember { mutableStateOf(false) }
        var review by remember { mutableStateOf<LocalDefinitionBinding?>(null) }
        var problem by remember { mutableStateOf("") }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (!choosing) return@rememberLauncherForActivityResult
            choosing = false
            if (uri == null) return@rememberLauncherForActivityResult
            reading = true
            scope.launch {
                try {
                    review = withContext(Dispatchers.IO) {
                        if (payload) {
                            if (uri.scheme != "content") return@withContext null
                            val bytes = resolver.openInputStream(uri)?.use { it.readAtMost(LocalPeerLayers.LIMIT + 1) }
                                ?: return@withContext null
                            LocalDefinitionBinding.fromPayload(engine, row, bytes)
                        } else LocalDefinitionBinding.review(engine, row, SharedTorrentDocument.readLocal(resolver, uri).bytes)
                    }
                    if (review == null) problem = "Could not confirm this public definition, piece layers and saved stopped state. Nothing was saved."
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    problem = "Could not read the selected file. Nothing was saved."
                } finally {
                    reading = false
                }
            }
        }
        val touch = Modifier.heightIn(min = 48.dp)
        val checked = review
        if (checked == null) {
            Text("Full identity unavailable. Check a matching public .torrent for this stopped transfer.")
            if (problem.isNotEmpty()) Text(problem)
            fun choose(checkPayload: Boolean) {
                if (choosing || reading) return
                payload = checkPayload
                choosing = true
                problem = ""
                try {
                    picker.launch(arrayOf("*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    choosing = false
                    problem = "No document picker available."
                }
            }
            OutlinedButton(enabled = !choosing && !reading, modifier = touch, onClick = { choose(false) }) {
                Text(if (reading) "Checking definition…" else "Check torrent definition")
            }
            Text("For a single file up to 8 MiB, check your own copy to rebuild missing piece layers. " +
                "Chunks checks the file locally. It does not import, share or change the file.")
            OutlinedButton(enabled = !choosing && !reading, modifier = touch, onClick = { choose(true) }) {
                Text("Rebuild definition from a matching file")
            }
        } else {
            Text("Local · ${row.name}\n${row.savePath}")
            checked.identity.v1?.let { Text("v1 · $it") }
            Text("v2 · ${checked.identity.v2}\nDefinition SHA-256 · ${checked.sha256}")
            if (payload) Text("Save the rebuilt definition without tracker or web seed addresses. " +
                "The current trackers and files stay unchanged. The transfer stays stopped with no downloaded pieces.")
            else Text("Save the complete definition with this transfer. It may include private tracker or web seed links " +
                "that can travel with an exported definition. This keeps the current trackers and files unchanged and leaves the transfer stopped.")
            OutlinedButton(modifier = touch, onClick = {
                review = null
                onConfirm(checked)
            }) { Text("Save verified definition") }
            OutlinedButton(modifier = touch, onClick = { review = null }) { Text("Cancel") }
        }
    }
}
