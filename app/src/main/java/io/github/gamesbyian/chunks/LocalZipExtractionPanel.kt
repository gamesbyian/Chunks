package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.ZipExtractionResult
import io.github.gamesbyian.chunks.model.ZipExtractionStatus
import io.github.gamesbyian.chunks.model.LEGACY_ZIP_PARTIAL_PREFIX
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** Everything the user must see before approving a write. */
internal data class LocalZipExtractionPlan(
    val archiveLabel: String,
    val destinationLabel: String,
    val folderName: String,
    val outputBytes: Long,
    val fileCount: Int,
    val freeBytes: Long?,
    /** A library copy of a finished transfer rather than a ZIP extraction. */
    val copy: Boolean = false
)

/** First qualified platform adapter only; generic ZIP/SAF tree writes remain disabled. */
@Composable
internal fun LocalZipExtractionPanel(
    sourceUri: Uri,
    review: LocalZipReview,
    onResult: ((LocalSingleZipMediaStoreExport.Result) -> Unit)? = null,
    onMultiResult: ((LocalMultiZipMediaStoreExport.Result) -> Unit)? = null
) {
    if (review.verification == null) return
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var running by remember(sourceUri, review) { mutableStateOf(false) }
    var outcome by remember(sourceUri, review) {
        mutableStateOf<LocalSingleZipMediaStoreExport.Result?>(null)
    }
    val eligible = LocalSingleZipMediaStoreExport.eligible(review)
    val multiEligible = LocalMultiZipMediaStoreExport.eligible(review)
    var multiOutcome by remember(sourceUri, review) {
        mutableStateOf<LocalMultiZipMediaStoreExport.Result?>(null)
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Extract", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() })
            if (!eligible && !multiEligible) {
                Text("Up to ${LocalMultiZipMediaStoreExport.MAX_FILES} verified files, 1 GiB in total, can be saved from a ZIP here. To check a ZIP inside this ZIP, use Inspect nested ZIPs in the review.")
            } else if (multiEligible) {
                Text("Save this ZIP's ${review.inventory?.fileCount} verified files as NEW documents in Downloads/Chunks Exports. They share one folder there, and each gets a unique name. If a later file fails, earlier verified files stay and the uncertain one must be reviewed. The original ZIP is kept and nothing is replaced.")
                ZipCopyNames(review)
                Button(
                    onClick = {
                        running = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                try { LocalMultiZipMediaStoreExport.extractNew(context, sourceUri) }
                                catch (_: Exception) {
                                    LocalMultiZipMediaStoreExport.Result(
                                        LocalMultiZipMediaStoreExport.State.NEEDS_ATTENTION,
                                        "The batch result is uncertain. Check Downloads and saved operation records. No automatic cleanup was attempted.")
                                }
                            }
                            multiOutcome = result
                            onMultiResult?.invoke(result)
                            running = false
                        }
                    },
                    enabled = !running && multiOutcome == null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { GlyphLabel(R.drawable.chunks_glyph_archive, if (running) "Checking ZIP and saving…" else "Extract new files to Downloads") }
                multiOutcome?.let { result ->
                    Text(result.message + " Verified files: " + result.published.size +
                        ". Not confirmed: " + result.remaining + ".",
                        color = if (result.state == LocalMultiZipMediaStoreExport.State.EXPORTED)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    result.published.take(NAMES_SHOWN).forEach {
                        Text("Created: " + it.publishedName,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (result.published.size > NAMES_SHOWN) Text("${result.published.size - NAMES_SHOWN} more created. See the Downloads export receipts in Options.")
                }
            } else {
                Text("Save this ZIP's single file as a NEW document in Downloads/Chunks Exports. Chunks gives it a unique name, keeps the original ZIP, and never replaces an existing file.")
                ZipCopyNames(review)
                Button(
                    onClick = {
                        running = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                try { LocalSingleZipMediaStoreExport.extractNew(context, sourceUri) }
                                catch (_: Exception) {
                                    LocalSingleZipMediaStoreExport.Result(
                                        LocalSingleZipMediaStoreExport.State.NEEDS_ATTENTION,
                                        "Could not confirm the export. No automatic retry or cleanup was attempted.")
                                }
                            }
                            outcome = result
                            onResult?.invoke(result)
                            running = false
                        }
                    },
                    enabled = !running && outcome == null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { GlyphLabel(R.drawable.chunks_glyph_archive, if (running) "Extracting and verifying…" else "Extract new file to Downloads") }
                outcome?.let { result ->
                    Text(result.message + (result.publishedName?.let { " Name: " + it } ?: ""),
                        color = if (result.state == LocalSingleZipMediaStoreExport.State.EXPORTED)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
    }
}

private const val NAMES_SHOWN = 20

/** Files whose name in Downloads differs from their path in the ZIP. The unique suffix is added when they are saved. */
@Composable
private fun ZipCopyNames(review: LocalZipReview) {
    val changed = remember(review) {
        val names = review.inventory?.names.orEmpty()
        val folders = names.mapNotNull { it.substringBeforeLast('/', "").ifEmpty { null } }.toSet()
        LocalDownloadsCopyNames.planPaths(names.filter { it !in folders }).filter { (path, name) -> path != name }.toList()
    }
    changed.take(NAMES_SHOWN).forEach { (path, name) -> Text("$path → $name", style = MaterialTheme.typography.bodySmall) }
    if (changed.size > NAMES_SHOWN) Text("${changed.size - NAMES_SHOWN} more change names in the same way.")
}

@Composable
internal fun LocalZipExtractionConfirm(
    plan: LocalZipExtractionPlan,
    onConfirm: (acknowledgedUnknownSpace: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var acknowledged by remember(plan) { mutableStateOf(false) }
    val reserve = maxOf(16L * 1024 * 1024, plan.outputBytes / 20)
    val enoughSpace = plan.freeBytes?.let { it - minOf(it, reserve) >= plan.outputBytes }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (plan.copy) "Review copy" else "Review extraction", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() })
            Text((if (plan.copy) "Transfer: " else "Archive: ") + plan.archiveLabel)
            Text("Into: " + plan.destinationLabel)
            Text("New folder: " + plan.folderName +
                " (a numbered name such as \"" + plan.folderName + " (2)\" is used if that name is taken)")
            Text("Writes " + plan.fileCount + " files, " + Units.bytes(plan.outputBytes) + ".")
            when (enoughSpace) {
                true -> Text("Free space: " + Units.bytes(requireNotNull(plan.freeBytes)) + ".")
                false -> Text("Not enough free space: " + Units.bytes(requireNotNull(plan.freeBytes)) +
                    " available, including a safety reserve. Choose another folder or free up space.",
                    color = MaterialTheme.colorScheme.error)
                null -> Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = acknowledged, role = Role.Checkbox,
                            onValueChange = { acknowledged = it }),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox("LocalZipExtractionPanel.1", checked = acknowledged, onCheckedChange = null)
                    Text("This folder can't report free space. " + (if (plan.copy) "Copy" else "Extract") +
                        " anyway; Chunks stops and removes partial files if writing fails.",
                        modifier = Modifier.padding(start = 8.dp))
                }
            }
            Text("Existing files and folders are not opened, merged or replaced. " + if (plan.copy)
                "The downloaded originals stay where they are and keep seeding." else "The ZIP itself is not changed or deleted.",
                style = MaterialTheme.typography.bodySmall)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                Button(onClick = { onConfirm(enoughSpace == null && acknowledged) },
                    enabled = enoughSpace == true || enoughSpace == null && acknowledged,
                    modifier = place) {
                    GlyphLabel(if (plan.copy) R.drawable.chunks_glyph_copy else R.drawable.chunks_glyph_archive, if (plan.copy) "Copy to new folder" else "Extract to new folder")
                }
                OutlinedButton(onClick = onDismiss, modifier = place) {
                    GlyphLabel(R.drawable.chunks_glyph_folder, "Choose a different folder")
                }
            }
        }
    }
}

internal fun extractionMessage(result: ZipExtractionResult, copy: Boolean = false): String =
    if (copy) copyMessage(result) else when (result.status) {
        ZipExtractionStatus.EXTRACTED -> if (result.writtenFiles == 0 && result.reason != null)
            "An interrupted extraction had already finished into the folder \"" + result.folderName + "\"."
        else "Extracted " + result.writtenFiles + " files (" +
            Units.bytes(result.writtenBytes) + ") into the new folder \"" + result.folderName + "\". The ZIP was kept."
        ZipExtractionStatus.BLOCKED -> "Not extracted: " + result.reason + ". Nothing was written."
        ZipExtractionStatus.CANCELLED -> "Extraction cancelled. Partial files were removed; nothing else changed."
        ZipExtractionStatus.FAILED_ROLLED_BACK -> "Extraction failed: " + result.reason +
            ". Partial files were removed; nothing else changed."
        ZipExtractionStatus.NEEDS_ATTENTION -> "Needs attention: " + result.reason +
            ". Chunks did not change the destination during this check. Look for a folder starting with \"" +
            LEGACY_ZIP_PARTIAL_PREFIX + "\" in the destination."
    }

private fun copyMessage(result: ZipExtractionResult): String = when (result.status) {
    ZipExtractionStatus.EXTRACTED -> "Copied " + result.writtenFiles + " files (" + Units.bytes(result.writtenBytes) +
        ") into the new folder \"" + result.folderName + "\". The originals keep seeding."
    ZipExtractionStatus.BLOCKED -> "Not copied: " + result.reason + ". Nothing was written."
    ZipExtractionStatus.CANCELLED -> "Copy cancelled. Partial files were removed; nothing else changed."
    ZipExtractionStatus.FAILED_ROLLED_BACK -> "Copy failed: " + result.reason +
        ". Partial files were removed; nothing else changed."
    ZipExtractionStatus.NEEDS_ATTENTION -> "Needs attention: " + result.reason +
        ". Chunks did not change the destination during this check. Look for a folder starting with \"" +
        LEGACY_ZIP_PARTIAL_PREFIX + "\" in the destination."
}

@Composable
internal fun LocalZipExtractionOutcome(result: ZipExtractionResult, archiveLabel: String, copy: Boolean = false) {
    val success = result.status == ZipExtractionStatus.EXTRACTED
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(archiveLabel, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(extractionMessage(result, copy),
                color = if (success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/** Reports journals left by an earlier process death; resolving them never re-extracts. */
@Composable
internal fun LocalZipInterruptedExtractions() {
    val context = LocalContext.current
    var results by remember { mutableStateOf<List<LocalZipExtraction.Reconciled>>(emptyList()) }
    var downloads by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        val state = withContext(Dispatchers.IO) {
            val legacy = try { LocalZipExtraction.reconcilePending(context) } catch (_: Exception) { emptyList() }
            val pending = try { LocalSingleZipMediaStoreExport.unfinishedPublications(context) }
                catch (_: Exception) { listOf("An earlier Downloads export could not be checked safely.") }
            val batches = try {
                io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
                    .unfinishedDescriptions(context)
            } catch (_: Exception) {
                listOf("An earlier ZIP batch record could not be checked safely.")
            }
            val libraryBatches = try {
                io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(
                    context, io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.Kind.LIBRARY)
            } catch (_: Exception) {
                listOf("An earlier library copy batch record could not be checked safely.")
            }
            legacy to (pending + batches + libraryBatches)
        }
        results = state.first
        downloads = state.second
    }
    if (results.isEmpty() && downloads.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Earlier file operations need review", style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            results.forEach { Text(extractionMessage(it.result, it.copy)) }
            downloads.distinct().forEach { Text(it) }
        }
    }
}
