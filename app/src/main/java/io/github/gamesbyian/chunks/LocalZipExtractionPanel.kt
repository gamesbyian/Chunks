package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.tr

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
            Text(tr("local_zip_extraction_panel.extract", "Extract"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() })
            if (!eligible && !multiEligible) {
                Text(tr("local_zip_extraction_panel.up_to_verified_files_1_gib_in",
                    "Up to {maxFILES} verified files, 1 GiB in total, can be saved from a ZIP here. To check a ZIP inside this ZIP, " +
                    "use Inspect nested ZIPs in the review.",
                    LocalMultiZipMediaStoreExport.MAX_FILES))
            } else if (multiEligible) {
                Text(tr("local_zip_extraction_panel.save_this_zips_verified_files_as_new",
                    "Save this ZIP's {fileCount} verified files as NEW documents in Downloads/Chunks Exports. They share one folder " +
                    "there, and each gets a unique name. If a later file fails, earlier verified files stay and the uncertain one " +
                    "must be reviewed. The original ZIP is kept and nothing is replaced.",
                    review.inventory?.fileCount))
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
                                        tr("local_zip_extraction_panel.the_batch_result_is_uncertain_check_downloads",
                                            "The batch result is uncertain. Check Downloads and saved operation records. No automatic " +
                                            "cleanup was attempted."))
                                }
                            }
                            multiOutcome = result
                            onMultiResult?.invoke(result)
                            running = false
                        }
                    },
                    enabled = !running && multiOutcome == null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { GlyphLabel(R.drawable.chunks_glyph_archive, if (running) tr("local_zip_extraction_panel.checking_zip_and_saving",
                    "Checking ZIP and saving…") else tr("local_zip_extraction_panel.extract_new_files_to_downloads",
                    "Extract new files to Downloads")) }
                multiOutcome?.let { result ->
                    Text(tr("common.verified_files_not_confirmed",
                        "{resultMessage} Verified files: {publishedCount}. Not confirmed: {remaining}.",
                        result.message, result.published.size, result.remaining),
                        color = if (result.state == LocalMultiZipMediaStoreExport.State.EXPORTED)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    result.published.take(NAMES_SHOWN).forEach {
                        Text(tr("common.created", "Created: {publishedName}", it.publishedName),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (result.published.size > NAMES_SHOWN) Text(tr("common.more_created_see_the_downloads_export_receipts",
                        "{publishedCount} more created. See the Downloads export receipts in Options.",
                        result.published.size - NAMES_SHOWN))
                }
            } else {
                Text(tr("local_zip_extraction_panel.save_this_zips_single_file_as_a",
                    "Save this ZIP's single file as a NEW document in Downloads/Chunks Exports. Chunks gives it a unique name, keeps " +
                    "the original ZIP, and never replaces an existing file."))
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
                                        tr("local_zip_extraction_panel.could_not_confirm_the_export_no_automatic",
                                            "Could not confirm the export. No automatic retry or cleanup was attempted."))
                                }
                            }
                            outcome = result
                            onResult?.invoke(result)
                            running = false
                        }
                    },
                    enabled = !running && outcome == null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { GlyphLabel(R.drawable.chunks_glyph_archive, if (running) tr("local_zip_extraction_panel.extracting_and_verifying",
                    "Extracting and verifying…") else tr("local_zip_extraction_panel.extract_new_file_to_downloads",
                    "Extract new file to Downloads")) }
                outcome?.let { result ->
                    Text(result.message + (result.publishedName?.let { tr("common.name_2", " Name: {value}", it) } ?: ""),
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
    if (changed.size > NAMES_SHOWN) Text(tr("local_zip_extraction_panel.more_change_names_in_the_same_way",
        "{changedCount} more change names in the same way.",
        changed.size - NAMES_SHOWN))
}

/** Report earlier file operations without touching their destination. */
@Composable
internal fun LocalZipInterruptedExtractions() {
    val context = LocalContext.current
    var legacyCount by remember { mutableStateOf(0) }
    var downloads by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        val state = withContext(Dispatchers.IO) {
            val legacy = try { LegacyFileOperationJournals.unresolvedCount(context) } catch (_: Exception) { 0 }
            val pending = try { LocalSingleZipMediaStoreExport.unfinishedPublications(context) }
                catch (_: Exception) { listOf(tr("local_zip_extraction_panel.an_earlier_downloads_export_could_not_be",
                    "An earlier Downloads export could not be checked safely.")) }
            val batches = try {
                io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
                    .unfinishedDescriptions(context)
            } catch (_: Exception) {
                listOf(tr("local_zip_extraction_panel.an_earlier_zip_batch_record_could_not",
                    "An earlier ZIP batch record could not be checked safely."))
            }
            val libraryBatches = try {
                io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(
                    context, io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.Kind.LIBRARY)
            } catch (_: Exception) {
                listOf(tr("local_zip_extraction_panel.an_earlier_library_copy_batch_record_could",
                    "An earlier library copy batch record could not be checked safely."))
            }
            legacy to (pending + batches + libraryBatches)
        }
        legacyCount = state.first
        downloads = state.second
    }
    if (legacyCount == 0 && downloads.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("local_zip_extraction_panel.earlier_file_operations_need_review", "Earlier file operations need review"), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            repeat(legacyCount) { Text(LegacyFileOperationJournals.notice) }
            downloads.distinct().forEach { Text(it) }
        }
    }
}
