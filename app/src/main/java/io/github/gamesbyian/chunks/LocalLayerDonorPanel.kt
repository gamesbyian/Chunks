package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalDefinitionBinding
import io.github.gamesbyian.chunks.engine.LocalPeerLayers
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalLayerDonorPanel(
    engine: LocalTorrentEngine, row: LocalTransferStatus, enabled: Boolean,
    busy: (Boolean) -> Unit, confirmed: (LocalDefinitionBinding) -> Unit
) {
    val scope = rememberCoroutineScope()
    val touch = Modifier.heightIn(min = 48.dp)
    var expanded by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    var files by remember { mutableStateOf(emptyList<LocalStoppedSwarmReview.Sample>()) }
    var selected by remember { mutableStateOf(emptyList<LocalStoppedSwarmReview.Sample>()) }
    OutlinedButton(enabled = enabled, modifier = touch, onClick = {
        expanded = !expanded
        files = emptyList()
        selected = emptyList()
        input = ""
        problem = ""
    }) { Text(if (expanded) "Close Local source selection" else "Use files from a stopped Local transfer") }
    if (!expanded) return
    Text("Enter one public source’s full hash. Finding files checks names, sizes and native piece records only. " +
        "Rebuilding reads the chosen files on this device. Both transfers stay stopped.")
    OutlinedTextField(input, { value ->
        input = value.takeIf { it.length <= 110 && !it.contains('?') }.orEmpty()
        files = emptyList()
        selected = emptyList()
        problem = ""
    }, enabled = enabled, singleLine = true, label = { Text("Full v1 or v2 source hash") })
    val digest = LocalStoppedSwarmReview.sourceInput(input)?.takeIf { LocalStoppedSwarmReview.sourceTopics(it) != null }
    OutlinedButton(enabled = enabled && digest != null, modifier = touch, onClick = {
        if (digest != null && enabled) {
            busy(true)
            files = emptyList()
            problem = ""
            selected = emptyList()
            scope.launch {
                try {
                    files = withContext(Dispatchers.IO) {
                        LocalStoppedSwarmReview.layerSources(engine, row, digest) {
                            isActive && LocalEngineHolder.current() === engine
                        }
                    }
                    if (files.isEmpty()) problem = "No independent complete file of a matching size was found."
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { problem = "Could not verify this source." }
                finally { busy(false) }
            }
        }
    }) { Text("Find complete Local files") }
    if (problem.isNotEmpty()) Text(problem)
    if (files.isEmpty()) return
    val job = files.first().job
    Text("${job.key.storedIdentity()}\n${job.place}")
    val total = selected.sumOf { it.job.readSize }
    for (file in files) {
        val included = file in selected
        OutlinedButton(enabled = enabled && (included || total + file.job.readSize <= LocalPeerLayers.LIMIT),
            modifier = touch, onClick = {
                selected = if (included) selected - file else selected + file
                problem = ""
            }) {
            Text((if (included) "Exclude " else "Include ") + file.file.path + " · ${file.job.readSize} bytes")
        }
    }
    if (selected.isEmpty()) return
    OutlinedButton(enabled = enabled, modifier = touch, onClick = {
        val chosen = selected
        busy(true)
        problem = ""
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    LocalStoppedSwarmReview.rebuildLayers(engine, row, chosen) {
                        isActive && LocalEngineHolder.current() === engine
                    }
                }
                if (result != null && LocalEngineHolder.current() === engine) confirmed(result)
                else problem = "Could not verify every required layer against both jobs. Nothing was saved."
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { problem = "Could not read the selected files. Nothing was saved." }
            finally { busy(false) }
        }
    }) { Text("Read $total bytes and rebuild definition") }
}
