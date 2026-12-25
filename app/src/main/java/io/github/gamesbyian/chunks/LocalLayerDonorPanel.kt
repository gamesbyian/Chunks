package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalPendingDefinition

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
    documents: List<android.net.Uri>, authorized: () -> Boolean,
    busy: (Boolean) -> Unit, confirmed: (LocalDefinitionBinding) -> Unit
) {
    val scope = rememberCoroutineScope()
    val touch = Modifier.heightIn(min = 48.dp)
    val resolver = androidx.compose.ui.platform.LocalContext.current.applicationContext.contentResolver
    val allowed by rememberUpdatedState(authorized)
    LocalLayerSourcePicker(engine, row, enabled, busy) { chosen, total, problem ->
        val extra = if (documents.isEmpty()) "" else " and ${documents.size} selected documents"
        OutlinedButton(enabled = enabled && chosen.size + documents.size <= LocalPeerLayers.MAX_COPIES,
            modifier = touch, onClick = {
            if (!allowed()) return@OutlinedButton
            busy(true)
            problem("")
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        if (!allowed()) return@withContext null
                        val copies = if (documents.isEmpty()) emptyList()
                            else resolver.readLayerCopies(documents, chosen) ?: return@withContext null
                        LocalStoppedSwarmReview.rebuildLayers(engine, row, chosen, copies) {
                            isActive && allowed() && LocalEngineHolder.current() === engine
                        }
                    }
                    if (result != null && allowed() && LocalEngineHolder.current() === engine) confirmed(result)
                    else problem("Could not verify every required layer against the selected transfers. Nothing was saved.")
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { problem("Could not read the selected files. Nothing was saved.") }
                finally { busy(false) }
            }
        }) { Text("Read $total bytes$extra and rebuild definition") }
    }
}

@Composable
internal fun LocalLayerSourcePicker(
    engine: LocalTorrentEngine, row: LocalTransferStatus?, enabled: Boolean, busy: (Boolean) -> Unit,
    pending: LocalPendingDefinition.Target? = null,
    action: @Composable (List<LocalStoppedSwarmReview.Sample>, Long, (String) -> Unit) -> Unit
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
    }) { Text(if (expanded) "Close Local source selection" else "Use files from stopped Local transfers") }
    if (!expanded) return
    Text("Enter one public source hash at a time. Finding files checks names, sizes and native piece records only. " +
        "Selected files stay on the list when you search another source. Rebuilding reads up to 32 selected files (64 GiB total). All transfers stay stopped.")
    Text("For a missing file, select partial copies from different stopped transfers. Chunks groups equal-size partial files by their v2 file roots or matching v1 piece hashes and combines their pieces in memory. Their verified pieces must cover the whole file and agree with every source. Nothing is written to them.")
    OutlinedTextField(input, { value ->
        input = value.takeIf { it.length <= 110 && !it.contains('?') }.orEmpty()
        files = emptyList()
        problem = ""
    }, enabled = enabled, singleLine = true, label = { Text("Full v1 or v2 source hash") })
    val digest = LocalStoppedSwarmReview.sourceInput(input)?.takeIf { LocalStoppedSwarmReview.sourceTopics(it) != null }
    OutlinedButton(enabled = enabled && digest != null, modifier = touch, onClick = {
        if (digest != null && enabled) {
            busy(true)
            files = emptyList()
            problem = ""
            scope.launch {
                try {
                    files = withContext(Dispatchers.IO) {
                        LocalStoppedSwarmReview.layerSources(engine, row, digest, pending) {
                            isActive && LocalEngineHolder.current() === engine
                        }
                    }
                    if (files.isEmpty()) problem = "No independent file with verified pieces of a matching size was found."
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { problem = "Could not verify this source." }
                finally { busy(false) }
            }
        }
    }) { Text("Find Local files with verified pieces") }
    if (problem.isNotEmpty()) Text(problem)
    val total = selected.sumOf { it.job.readSize }
    files.firstOrNull()?.job?.let { job -> Text("${job.key.storedIdentity()}\n${job.place}") }
    for (file in files) {
        val included = selected.any {
            it.physical.dev == file.physical.dev && it.physical.inode == file.physical.inode
        }
        OutlinedButton(enabled = enabled && !included && selected.size < LocalPeerLayers.MAX_COPIES &&
            total + file.job.readSize <= LocalPeerLayers.LIMIT, modifier = touch, onClick = {
                selected = selected + file
                problem = ""
            }) {
            Text((if (included) "Already selected · " else "Include ") + file.file.path + " · ${file.file.doneBytes} of ${file.job.readSize} bytes verified")
        }
    }
    if (selected.isNotEmpty()) {
        Text("Selected files · ${selected.size} of ${LocalPeerLayers.MAX_COPIES}")
        for (file in selected) {
            Text("${file.job.key.storedIdentity()}\n${file.job.place}")
            OutlinedButton(enabled = enabled, modifier = touch, onClick = {
                selected = selected - file
                problem = ""
            }) { Text("Exclude ${file.file.path} · ${file.job.readSize} bytes") }
        }
    }
    if (selected.isEmpty()) return
    val partial = selected.filter { sample -> sample.have.any { !it } }
    if (LocalStoppedSwarmReview.partialGroups(partial) == null) {
        Text("Choose each partial file from at least two different transfers. For several files of the same size, choose sources with matching v2 file roots or the same v1 piece size and hashes.")
        return
    }
    action(selected, total) { problem = it }
}
