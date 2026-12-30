package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.atomic.AtomicBoolean

internal fun inspectNestedLocalZip(context: Context, uri: Uri, expectedSha256: String): LocalNestedZipReview.Report? =
    LocalZipDocumentInspector.stage(context, uri, LocalNestedZipReview.MAX_ROOT_BYTES, captureDigest = true).use { stage ->
        val view = stage.file ?: return@use null
        if (stage.sha256 != expectedSha256) return@use null
        LocalNestedZipReview.inspect(view, context.cacheDir)
    }

@Composable
internal fun LocalNestedZipReviewPanel(uri: Uri, expectedSha256: String) = key(uri, expectedSha256) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<LocalNestedZipReview.Report?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val action = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(
        onClick = {
            val pending = active
            if (pending != null) {
                pending.cancel()
                status = "Nested ZIP review cancelled."
            } else {
                status = "Checking nested ZIPs…"
                result = null
                active = scope.launch {
                    try {
                        val observed = runInterruptible(Dispatchers.IO) {
                            inspectNestedLocalZip(context, uri, expectedSha256)
                        }
                        result = observed
                        status = when {
                            observed == null -> "Choose and review the ZIP again to confirm its bytes."
                            observed.complete -> "Nested ZIP integrity review complete."
                            else -> "Nested ZIP integrity could only be checked in part."
                        }
                    } finally {
                        active = null
                    }
                }
            }
        },
        enabled = !saving,
        modifier = action
    ) { Text(if (active == null) "Inspect nested ZIPs" else "Cancel nested ZIP review") }
    status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    result?.let { report ->
        val currentReview = { result === report && active == null }
        val clipboard = rememberInformationClipboard(report, sensitive = true, authorized = currentReview)
        SelectableInformation(clipboard) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Keep the original archive for seeding or later extraction.",
                    style = MaterialTheme.typography.bodySmall)
                report.levels.forEach { level ->
                    val name = if (level.path.isEmpty()) "Outer ZIP" else level.path.joinToString(" › ")
                    Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    level.memberCount?.let { Text("$it files") }
                    level.declaredBytes?.let { Text("Declared size " + Units.bytes(it)) }
                    level.streamedBytes?.let { Text("Verified expanded bytes " + Units.bytes(it)) }
                    level.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        ArchivePathCopy(report.levels.mapNotNull { it.path.lastOrNull() }.distinct(), "Copy path in parent ZIP…",
            "chunks.nested-zip.copy-member", clipboard, currentReview)
        if (report.choices.isNotEmpty()) key(report) {
            var choosing by remember { mutableStateOf(false) }
            var selected by remember { mutableStateOf<LocalNestedZipReview.FileChoice?>(null) }
            var outputName by remember { mutableStateOf("") }
            var saved by remember { mutableStateOf<String?>(null) }
            var batchOpen by remember { mutableStateOf(false) }
            var batchCancellation by remember { mutableStateOf<AtomicBoolean?>(null) }
            var batchStopping by remember { mutableStateOf(false) }
            if (!batchOpen) {
                OutlinedButton(onClick = { choosing = !choosing }, enabled = !saving && selected == null,
                    modifier = action) { Text(if (choosing) "Hide nested files" else "Choose a verified nested file") }
            }
            if (report.choices.size >= 2 && selected == null && !choosing) {
                if (batchOpen) {
                    LocalNestedZipSetPicker(report, saving, currentReview, onClose = { batchOpen = false }) save@ { selection, done ->
                        if (saving || !batchOpen || !currentReview()) return@save
                        val stop = AtomicBoolean()
                        batchCancellation = stop
                        batchStopping = false
                        saving = true
                        scope.launch {
                            try {
                                val outcome = runInterruptible(Dispatchers.IO) {
                                    LocalNestedZipPublication.saveSelection(context, uri, expectedSha256, selection) {
                                        stop.get() || Thread.currentThread().isInterrupted
                                    }
                                }
                                done(outcome)
                            } finally {
                                batchCancellation = null
                                batchStopping = false
                                saving = false
                            }
                        }
                    }
                    val stop = batchCancellation
                    if (stop != null) {
                        Text(if (batchStopping) "Stopping the save…" else "Saving reviewed files…",
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        OutlinedButton(onClick = { stop.set(true); batchStopping = true }, enabled = !batchStopping,
                            modifier = action) { Text("Stop saving files") }
                    }
                } else {
                    OutlinedButton(onClick = { batchOpen = true; saved = null }, enabled = !saving,
                        modifier = action) { Text("Choose several verified nested files") }
                }
            }
            if (choosing) report.choices.forEachIndexed { index, choice ->
                OutlinedButton(onClick = {
                    selected = choice
                    outputName = LocalNestedZipPublication.defaultOutputName(choice.name).orEmpty()
                    choosing = false
                    saved = null
                },
                    modifier = action.testTag("chunks.nested-zip.save-member.$index")) {
                    Column {
                        Text(choice.name)
                        choice.archives.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            selected?.let { choice ->
                Text("Save one new file in Downloads/Chunks Exports. The original ZIP is kept.")
                SelectableInformation(clipboard) {
                    Text(choice.archives.joinToString(" › ") + " › " + choice.name)
                    Text(Units.bytes(choice.bytes))
                }
                val nameValid = LocalNestedZipPublication.validOutputName(choice.name, outputName)
                if (!LocalSingleZipMediaStoreExport.supports(choice.name)) {
                    OutlinedTextField(outputName, { outputName = it.take(170) }, singleLine = true,
                        enabled = !saving, isError = !nameValid,
                        label = { Text("Downloads file name") },
                        supportingText = {
                            Text("Start with an ASCII letter or number and keep the original extension. Spaces and . _ ( ) - are allowed.")
                        }, modifier = Modifier.fillMaxWidth())
                }
                ResponsiveActionGroup(maxColumns = 2) { modifier ->
                    Button(enabled = !saving && nameValid && currentReview(), modifier = modifier, onClick = {
                        if (!saving && currentReview() && nameValid) {
                            val reviewedOutput = outputName
                            saving = true
                            scope.launch {
                                try {
                                    saved = runInterruptible(Dispatchers.IO) {
                                        LocalNestedZipPublication.save(context, uri, expectedSha256, choice, reviewedOutput) {
                                            Thread.currentThread().isInterrupted
                                        }
                                    }
                                    selected = null
                                } finally {
                                    saving = false
                                }
                            }
                        }
                    }) { Text("Save nested file to Downloads") }
                    OutlinedButton(enabled = !saving, onClick = { selected = null }, modifier = modifier) {
                        Text("Cancel")
                    }
                }
            }
            saved?.let { message ->
                SelectableInformation(clipboard) {
                    Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
    }
}

@Composable
private fun LocalNestedZipSetPicker(
    report: LocalNestedZipReview.Report,
    saving: Boolean,
    currentReview: () -> Boolean,
    onClose: () -> Unit,
    onSave: (List<LocalNestedZipPublication.SelectedOutput>, (LocalNestedZipPublication.BatchResult) -> Unit) -> Unit
) {
    var selected by remember { mutableStateOf(mapOf<LocalNestedZipReview.FileChoice, String>()) }
    var reviewing by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<LocalNestedZipPublication.BatchResult?>(null) }
    val action = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val selection = selected.map { (file, name) -> LocalNestedZipPublication.SelectedOutput(file, name) }
    val bytes = selection.sumOf { it.source.bytes }
    val fits = selection.size in 2..LocalNestedZipReview.MAX_SELECTED && bytes <= report.selectionBudget
    val valid = LocalNestedZipPublication.validSelection(selection, report.selectionBudget)
    val visibleReport = { currentReview() && reviewing }
    val clipboard = rememberInformationClipboard(report, sensitive = true, authorized = visibleReport)

    if (reviewing) {
        Text("Save ${selection.size} new files in Downloads/Chunks Exports. The original ZIP is kept.")
        selection.forEachIndexed { index, output ->
            val choice = output.source
            SelectableInformation(clipboard) {
                Column {
                    Text(choice.archives.joinToString(" › ") + " › " + choice.name)
                    Text(Units.bytes(choice.bytes))
                }
            }
            val nameValid = LocalNestedZipPublication.validOutputName(choice.name, output.name) &&
                selection.count { it.name.equals(output.name, ignoreCase = true) } == 1
            OutlinedTextField(output.name, { selected = selected + (choice to it.take(170)) }, singleLine = true,
                enabled = !saving, isError = !nameValid,
                supportingText = { if (!nameValid) Text("Use a distinct Downloads name and keep the original extension.") },
                label = { Text("Downloads file name ${index + 1}") }, modifier = Modifier.fillMaxWidth())
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            Button(enabled = !saving && valid && visibleReport(), modifier = place, onClick = {
                if (!saving && valid && visibleReport()) onSave(selection) { result ->
                    outcome = result
                    reviewing = false
                    selected = emptyMap()
                }
            }) { Text("Save reviewed nested files to Downloads") }
            OutlinedButton(onClick = { reviewing = false }, enabled = !saving, modifier = place) {
                Text("Back to nested files")
            }
        }
    } else {
        outcome?.let { result ->
            val lines = buildList {
                add(result.message)
                result.receipts.forEach { receipt ->
                    add(receipt.publishedName)
                    add("Verified size · ${receipt.sizeBytes} bytes")
                    add("SHA-256 · ${receipt.sha256}")
                }
            }
            val receiptClipboard = rememberInformationClipboard(result, sensitive = true,
                authorized = { currentReview() && outcome === result && !reviewing && !saving })
            SelectableInformation(receiptClipboard) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(lines.first(), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    lines.drop(1).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            OutlinedButton(onClick = { receiptClipboard.copy(lines.joinToString("\n")) }, modifier = action,
                enabled = !saving) { Text("Copy nested ZIP save receipt") }
        }
        Text("Choose 2 to 8 files within ${Units.bytes(report.selectionBudget)}.")
        report.choices.forEachIndexed { index, choice ->
            val checked = choice in selected
            val canCheck = checked || (selected.size < LocalNestedZipReview.MAX_SELECTED &&
                bytes + choice.bytes <= report.selectionBudget)
            Row(action.testTag("chunks.nested-zip.batch-member.$index").toggleable(checked,
                enabled = !saving && canCheck, role = Role.Checkbox, onValueChange = { choose ->
                    selected = if (choose) selected + (choice to LocalNestedZipPublication.defaultOutputName(choice.name).orEmpty())
                        else selected - choice
                    outcome = null
                }), verticalAlignment = Alignment.CenterVertically) {
                Checkbox("LocalNestedZipReviewPanel.1", checked, onCheckedChange = null, enabled = !saving && canCheck)
                Column {
                    Text(choice.name)
                    Text(choice.archives.joinToString(" › "), style = MaterialTheme.typography.bodySmall)
                    Text(Units.bytes(choice.bytes), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { reviewing = true }, enabled = fits && !saving, modifier = place) {
                Text("Review selected nested files")
            }
            OutlinedButton(onClick = onClose, enabled = !saving, modifier = place) { Text("Close file selection") }
        }
    }
}
