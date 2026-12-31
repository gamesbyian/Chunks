package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.l10n.tr

/** Explicit read only; no preview, native flush or file read is launched on composition. */
@Composable
internal fun LocalFileInspectionPanel(
    infoHash: String,
    engineProvider: () -> LocalDetailsPort?,
    copyOwner: DetailCopyOwner?,
    expected: UnifiedTransferObservation?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var review by remember(infoHash) { mutableStateOf<LocalFileInspection.Review?>(null) }
    var expanded by remember(infoHash) { mutableStateOf(false) }
    var selected by remember(infoHash) { mutableStateOf<LocalTransferFile?>(null) }
    var outcome by remember(infoHash) { mutableStateOf<LocalFileInspection.Outcome?>(null) }
    var notice by remember(infoHash) { mutableStateOf<String?>(null) }
    var supplied by remember(infoHash) { mutableStateOf("") }
    var includeLegacy by remember(infoHash) { mutableStateOf(false) }
    var comparisonAlgorithm by remember(infoHash) { mutableStateOf(LocalChecksumComparison.Algorithm.SHA256) }
    var page by remember(infoHash) { mutableStateOf(0) }
    var manifestMenu by remember(infoHash) { mutableStateOf(false) }
    var manifestAlgorithm by remember(infoHash) { mutableStateOf(LocalChecksumComparison.Algorithm.SHA256) }
    var manifest by remember(infoHash) { mutableStateOf<LocalChecksumManifest.Plan?>(null) }
    var manifestOutcome by remember(infoHash) { mutableStateOf<LocalChecksumManifest.Outcome?>(null) }
    var manifestPage by remember(infoHash) { mutableStateOf(0) }
    var manifestReading by remember(infoHash) { mutableStateOf(false) }
    var task by remember(infoHash) { mutableStateOf<Job?>(null) }
    val progressFlow = remember(infoHash) { MutableStateFlow(0L) }
    val progress by progressFlow.collectAsState()
    val busy = task != null
    fun runRead(action: suspend () -> Unit) {
        if (task != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
            } catch (cancel: CancellationException) {
                outcome = null
                notice = tr("local_file_inspection_panel.inspection_cancelled_no_checksum_was_accepted",
                    "Inspection cancelled. No checksum was accepted.")
                throw cancel
            } catch (_: Exception) {
                notice = tr("local_file_inspection_panel.independent_inspection_could_not_be_completed",
                    "Independent inspection could not be completed.")
            } finally {
                task = null
                manifestReading = false
            }
        }
        task = job
        job.start()
    }

    fun loadReview() {
        expanded = true
        review = null
        page = 0
        selected = null
        outcome = null
        supplied = ""
        notice = null
        manifest = null
        manifestOutcome = null
        runRead {
            review = withContext(Dispatchers.IO) { engineProvider()?.checksumReview(infoHash)?.takeIf { it.matchesOwner(expected) } }
            if (review == null)
                notice = tr("local_file_inspection_panel.no_eligible_files_could_be_reviewed_this",
                    "No eligible files could be reviewed. This version supports completed wanted files of a complete local transfer, " +
                    "up to 64 GiB each.")
        }
    }

    val manifestContract = remember {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val manifestPicker = rememberLauncherForActivityResult(manifestContract) { uri ->
        val shown = review
        if (uri?.scheme == "content" && shown != null && !busy) {
            val algorithm = manifestAlgorithm
            notice = null
            selected = null
            outcome = null
            manifest = null
            manifestOutcome = null
            manifestPage = 0
            runRead {
                val result = LocalChecksumManifestDocument.review(context, uri, algorithm, shown.files)
                when (result) {
                    is LocalChecksumManifest.ReviewResult.Ready -> manifest = result.plan
                    is LocalChecksumManifest.ReviewResult.Refused -> notice = result.reason
                }
            }
        } else if (uri != null && shown != null) {
            notice = tr("local_file_inspection_panel.choose_a_checksum_document_from_the_android",
                "Choose a checksum document from the Android file picker.")
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = {
                if (expanded) {
                    expanded = false
                    review = null
                    selected = null
                    outcome = null
                    supplied = ""
                    notice = null
                    manifest = null
                    manifestOutcome = null
                } else loadReview()
            },
            enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) { Text(if (expanded) tr("local_file_inspection_panel.hide_checksum_inspection", "Hide checksum inspection") else tr("local_file_inspection_panel.inspect_checksums", "Inspect checksums…")) }
        if (!expanded) return@Column
        Text(tr("local_file_inspection_panel.independent_sha_256_and_byte_size_reads",
            "Independent SHA-256 and byte size. Reads the selected Local file twice. This does not recheck torrent pieces."),
            style = MaterialTheme.typography.bodySmall)
        notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val shown = review
        if (shown != null) {
            Box {
                OutlinedButton(onClick = { manifestMenu = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_browse_file, tr("local_file_inspection_panel.choose_checksum_manifest",
                        "Choose checksum manifest…")) }
                DropdownMenu(expanded = manifestMenu, onDismissRequest = { manifestMenu = false }) {
                    LocalChecksumComparison.Algorithm.entries.forEach { algorithm ->
                        DropdownMenuItem(text = { Text(manifestFormat(algorithm)) }, onClick = {
                            manifestMenu = false
                            manifestAlgorithm = algorithm
                            try {
                                manifestPicker.launch(arrayOf("*/*"))
                            } catch (_: ActivityNotFoundException) {
                                notice = tr("local_file_inspection_panel.the_android_file_picker_is_unavailable",
                                    "The Android file picker is unavailable.")
                            }
                        })
                    }
                }
            }
            ChecksumSidecarChoices(shown.files, !busy) { file ->
                notice = null
                selected = null
                outcome = null
                manifest = null
                manifestOutcome = null
                manifestPage = 0
                runRead {
                    val result = withContext(Dispatchers.IO) {
                        val worker = currentCoroutineContext()[Job]
                        engineProvider()?.checksumSidecar(shown, file) { worker?.isActive != true }
                    }
                    when (result) {
                        is LocalChecksumManifest.ReviewResult.Ready -> manifest = result.plan
                        is LocalChecksumManifest.ReviewResult.Refused -> notice = result.reason
                        null -> notice = tr("local_file_inspection_panel.the_local_client_is_unavailable",
                            "The local client is unavailable.")
                    }
                }
            }
            manifest?.let { plan ->
                val checked = manifestOutcome
                val shownPage = manifestPage
                ChecksumManifestReview(plan, checked, shownPage, { manifestPage = it }, busy, copyOwner,
                    copyAllowed = {
                        expanded && task == null && review === shown && manifest === plan &&
                            manifestOutcome === checked && manifestPage == shownPage
                    }) {
                    selected = null
                    outcome = null
                    notice = null
                    manifestOutcome = null
                    manifestReading = true
                    manifestPage = 0
                    progressFlow.value = 0
                    runRead {
                        val result = withContext(Dispatchers.IO) {
                            val worker = currentCoroutineContext()[Job]
                            engineProvider()?.inspectChecksumManifest(shown, plan,
                                cancelled = { worker?.isActive != true }, onProgress = { progressFlow.value = it })
                                ?: LocalChecksumManifest.Outcome.Refused(tr("local_file_inspection_panel.the_local_client_is_unavailable",
                                    "The local client is unavailable."))
                        }
                        manifestOutcome = result
                    }
                }
            }
            OutlinedButton(onClick = { includeLegacy = !includeLegacy }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics { stateDescription = if (includeLegacy) tr("common.on", "On") else tr("common.off", "Off") }) {
                Text(tr("local_file_inspection_panel.include_legacy_checksums_on",
                    "Include legacy checksums: {includeLegacy, select, yes {On} other {Off}}",
                    includeLegacy))
            }
            Text(tr("local_file_inspection_panel.sha_1_and_md5_are_weak_crc",
                "SHA-1 and MD5 are weak; CRC-32 is non-cryptographic. Optional legacy checksums are for comparison with older " +
                "supplied values, not security proof."),
                style = MaterialTheme.typography.bodySmall)
            val pageSize = 8
            val lastPage = (shown.files.size - 1) / pageSize
            Text(tr("local_file_inspection_panel.files_of",
                "Files {page}–{minOf} of {filesCount}",
                (page * pageSize + 1), minOf((page + 1) * pageSize, shown.files.size), shown.files.size))
            shown.files.drop(page * pageSize).take(pageSize).forEach { file ->
                OutlinedButton(
                    onClick = {
                        selected = file
                        outcome = null
                        supplied = ""
                        comparisonAlgorithm = LocalChecksumComparison.Algorithm.SHA256
                        val requestedLegacy = includeLegacy
                        notice = null
                        progressFlow.value = 0
                        runRead {
                            val result = withContext(Dispatchers.IO) {
                                val worker = currentCoroutineContext()[Job]
                                val port = engineProvider()
                                port?.inspectChecksum(shown, file,
                                    cancelled = { worker?.isActive != true },
                                    includeLegacy = requestedLegacy,
                                    onProgress = { progressFlow.value = it })
                                    ?: LocalFileInspection.Outcome.Refused(tr("local_file_inspection_panel.the_local_client_is_unavailable",
                                        "The local client is unavailable."))
                            }
                            outcome = result
                        }
                    }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text(tr("local_file_inspection_panel.inspect_bytes", "Inspect {path} ({sizeBytes} bytes)", file.path, file.sizeBytes)) }
            }
            if (lastPage > 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { page-- }, enabled = !busy && page > 0,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.previous_files", "Previous files")) }
                    OutlinedButton(onClick = { page++ }, enabled = !busy && page < lastPage,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.next_files", "Next files")) }
                }
            }
            OutlinedButton(onClick = ::loadReview, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_file_inspection_panel.refresh_file_review",
                    "Refresh file review")) }
        }
        if (busy) {
            val file = selected
            Text(when {
                manifestReading -> tr("local_file_inspection_panel.read_of_planned_bytes_two_passes",
                    "Read {progress} of {totalBytes} planned bytes (two passes)…",
                    progress, (manifest?.totalBytes ?: 0) * 2)
                file != null -> tr("local_file_inspection_panel.reading_of_bytes_two_passes",
                    "Reading {progress} of {sizeBytes} bytes (two passes)…",
                    progress, file.sizeBytes * 2)
                else -> tr("local_file_inspection_panel.preparing_checksum_review", "Preparing checksum review…")
            })
            OutlinedButton(onClick = { task?.cancel() },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.cancel_inspection", "Cancel inspection")) }
        }
        when (val result = outcome) {
            is LocalFileInspection.Outcome.Refused -> SelectableDetailText(copyOwner, result.reason) {
                Text(result.reason, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            is LocalFileInspection.Outcome.Observed -> {
                Text(tr("local_file_inspection_panel.two_matching_reads_of_bytes",
                    "Two matching reads of {path} ({sizeBytes} bytes).",
                    result.file.path, result.file.sizeBytes),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                val checksums = mapOf(LocalChecksumComparison.Algorithm.SHA256 to result.sha256) + result.legacy
                checksums.forEach { (algorithm, digest) ->
                    SelectableDetailText(copyOwner, algorithm to digest) { Text(algorithm.label + ": " + digest) }
                }
                if (shown != null && result.file.sizeBytes in 1L..MAX_DAV_UPLOAD_BYTES.toLong()) {
                    InspectDocumentCopy(shown, result, engineProvider, !busy, ::runRead,
                        currentResult = { outcome === result && review === shown && shown.matchesOwner(expected) },
                        progress = { progressFlow.value = it })
                }
                if (checksums.size > 1) {
                    checksums.keys.forEach { algorithm ->
                        OutlinedButton(onClick = { comparisonAlgorithm = algorithm; supplied = "" },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .semantics { stateDescription = if (comparisonAlgorithm == algorithm) tr("common.selected", "Selected") else tr("local_file_inspection_panel.not_selected",
                                    "Not selected") }) {
                            Text(tr("local_file_inspection_panel.compare", "Compare {algorithmLabel}", algorithm.label))
                        }
                    }
                }
                val algorithm = comparisonAlgorithm.takeIf { it in checksums }
                    ?: LocalChecksumComparison.Algorithm.SHA256
                CopyDetailValue(copyOwner, tr("local_file_inspection_panel.copy_checksum",
                    "Copy {algorithmLabel} checksum",
                    algorithm.label), requireNotNull(checksums[algorithm]))
                OutlinedTextField(value = supplied, onValueChange = { supplied = it.take(LocalChecksumComparison.MAX_INPUT + 1) },
                    label = { Text(tr("local_file_inspection_panel.compare_supplied", "Compare supplied {algorithmLabel}", algorithm.label)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Text(tr("local_file_inspection_panel.paste_a_digest_or_one_checksum_file",
                    "Paste a digest or one checksum-file row naming this exact relative path: {path}",
                    result.file.path),
                    style = MaterialTheme.typography.bodySmall)
                when (LocalChecksumComparison.compare(algorithm, requireNotNull(checksums[algorithm]), supplied, result.file.path)) {
                    LocalChecksumComparison.State.NONE -> Unit
                    LocalChecksumComparison.State.INVALID -> Text(tr("local_file_inspection_panel.enter_hexadecimal_characters_or_one_supported_checksum",
                        "Enter {digits} hexadecimal characters or one supported checksum-file row.",
                        algorithm.digits))
                    LocalChecksumComparison.State.WRONG_FILE -> Text(tr("local_file_inspection_panel.this_checksum_row_does_not_name_the",
                        "This checksum row does not name the exact reviewed file."))
                    LocalChecksumComparison.State.MATCHES -> Text(tr("local_file_inspection_panel.matches_supplied_checksum_its_origin_is_not",
                        "Matches supplied checksum. Its origin is not verified."))
                    LocalChecksumComparison.State.DIFFERS -> Text(tr("local_file_inspection_panel.does_not_match_supplied_checksum_no_files",
                        "Does not match supplied checksum. No files were changed."))
                }
                if (result.isPicture) PicturePreviewImage(result.picture, result.file.path)
                result.textPreview?.let { preview ->
                    Text(if (result.previewTruncated) tr("local_file_inspection_panel.utf_8_text_preview_first_64_kib",
                        "UTF-8 text preview (first 64 KiB; truncated)")
                        else tr("local_file_inspection_panel.utf_8_text_preview", "UTF-8 text preview"), style = MaterialTheme.typography.titleSmall)
                    SelectableDetailText(copyOwner, preview) {
                        Text(preview, style = MaterialTheme.typography.bodySmall)
                    }
                    CopyDetailValue(copyOwner, tr("common.copy_text_preview", "Copy text preview"), preview)
                }
            }
            null -> Unit
        }
    }
}

/** Checksum files that came with this transfer. */
@Composable
private fun ChecksumSidecarChoices(files: List<LocalTransferFile>, enabled: Boolean, choose: (LocalTransferFile) -> Unit) {
    val sidecars = remember(files) { files.filter { ChecksumSidecar.readable(it.path, it.sizeBytes) }.take(8) }
    sidecars.forEach { file ->
        OutlinedButton({ choose(file) }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled) {
            Text(tr("local_file_inspection_panel.check_files_with", "Check files with {path}…", file.path))
        }
    }
}

private fun manifestFormat(algorithm: LocalChecksumComparison.Algorithm) =
    (if (algorithm == LocalChecksumComparison.Algorithm.CRC32) "SFV / " else "GNU ") + algorithm.label

@Composable
private fun ChecksumManifestReview(plan: LocalChecksumManifest.Plan, outcome: LocalChecksumManifest.Outcome?,
    page: Int, setPage: (Int) -> Unit, busy: Boolean, copyOwner: DetailCopyOwner?, copyAllowed: () -> Boolean,
    compare: () -> Unit) {
    val compared = (outcome as? LocalChecksumManifest.Outcome.Compared)?.rows
    val heading = tr("local_file_inspection_panel.rows_exact_eligible_files",
        "{manifestFormat} · {entriesCount} rows · {eligibleCount} exact eligible files",
        manifestFormat(plan.algorithm), plan.entries.size, plan.eligibleCount)
    val conclusion = when (outcome) {
        is LocalChecksumManifest.Outcome.Refused -> outcome.reason
        is LocalChecksumManifest.Outcome.Compared -> {
            val counts = outcome.rows.groupingBy { it.status }.eachCount()
            tr("local_file_inspection_panel.matched_differed_had_no_eligible_file_could",
                "{counts} matched, {counts2} differed, {counts3} had no eligible file, {counts4} could not be read.",
                counts[LocalChecksumManifest.Status.MATCH] ?: 0, counts[LocalChecksumManifest.Status.DIFFERENT] ?: 0, counts[LocalChecksumManifest.Status.UNLISTED] ?: 0, counts[LocalChecksumManifest.Status.UNREADABLE] ?: 0)
        }
        null -> null
    }
    val attribution = tr("local_file_inspection_panel.anyone_could_have_written_the_manifest_a",
        "Anyone could have written the manifest. A match neither verifies its origin nor checks BitTorrent pieces.")
    val pageSize = 8
    val start = page * pageSize
    val end = minOf(start + pageSize, plan.entries.size)
    val pageLabel = tr("local_file_inspection_panel.manifest_rows_of",
        "Manifest rows {start}–{end} of {entriesCount}",
        start + 1, end, plan.entries.size)
    val rows = (start until end).map { index ->
        val entry = plan.entries[index]
        val label = compared?.get(index)?.status?.label
            ?: if (entry.file != null) tr("local_file_inspection_panel.ready_to_compare", "Ready to compare") else LocalChecksumManifest.Status.UNLISTED.label
        "${entry.row.path} — $label"
    }
    val displayedRows: @Composable () -> Unit = {
        Column {
            Text(heading)
            conclusion?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            Text(attribution, style = MaterialTheme.typography.bodySmall)
            Text(pageLabel)
            rows.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
    if (copyOwner == null) displayedRows() else {
        val report = (listOfNotNull(heading, conclusion, attribution, pageLabel) + rows).joinToString("\n")
        val clipboard = rememberInformationClipboard(copyOwner.generation to report, sensitive = true) {
            copyOwner.current() && copyAllowed()
        }
        SelectableInformation(clipboard, displayedRows)
        OutlinedButton(onClick = { clipboard.copy(report) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("local_file_inspection_panel.copy_displayed_manifest_rows", "Copy displayed manifest rows"))
        }
    }
    if (plan.entries.size > pageSize) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { setPage(page - 1) }, enabled = page > 0,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("local_file_inspection_panel.previous_rows",
                    "Previous rows")) }
            OutlinedButton(onClick = { setPage(page + 1) }, enabled = end < plan.entries.size,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("local_file_inspection_panel.next_rows", "Next rows")) }
        }
    }
    if (plan.totalBytes > LocalPinnedPayloadRead.MAX_BYTES)
        Text(tr("local_file_inspection_panel.the_eligible_files_exceed_64_gib_in",
            "The eligible files exceed 64 GiB in total. Choose a smaller manifest."))
    if (plan.canRead && compared == null) {
        OutlinedButton(onClick = compare, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("local_file_inspection_panel.compare_manifest_files",
                "Compare {eligibleCount} manifest files",
                plan.eligibleCount)) }
        Text(tr("local_file_inspection_panel.bytes_of_eligible_files_read_twice",
            "{totalBytes} bytes of eligible files, read twice.",
            plan.totalBytes), style = MaterialTheme.typography.bodySmall)
    }
}

internal fun LocalFileInspection.Outcome.Observed.compareDocument(fresh: LocalFileInspection.Outcome, digest: String): String? {
    if (fresh !is LocalFileInspection.Outcome.Observed || fresh.file != file || fresh.sha256 != sha256) return null
    return if (sha256 == digest) tr("local_file_inspection_panel.document_and_local_sha_256_match_for",
        "Document and Local SHA-256 match for {path}. The two locations may refer to the same file.",
        file.path)
    else tr("local_file_inspection_panel.document_and_local_sha_256_differ_for",
        "Document and Local SHA-256 differ for {path}. No files changed.",
        file.path)
}

@Composable
private fun InspectDocumentCopy(
    shown: LocalFileInspection.Review, result: LocalFileInspection.Outcome.Observed,
    engineProvider: () -> LocalDetailsPort?, enabled: Boolean, runRead: (suspend () -> Unit) -> Unit,
    currentResult: () -> Boolean, progress: (Long) -> Unit
) {
    val context = LocalContext.current.applicationContext
    var notice by remember(result) { mutableStateOf<String?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val privacy = TransferPrivacyPolicyStore.revision
    fun current() = currentResult() &&
        privacy == TransferPrivacyPolicyStore.revision && lifecycle.currentState == Lifecycle.State.RESUMED
    ComparisonDocumentPicker(result, enabled, ::current,
        tr("local_file_inspection_panel.read_the_chosen_document_once_bytes_and",
            "Read the chosen document once ({sizeBytes} bytes) and inspect {path} again.",
            result.file.sizeBytes, result.file.path),
        tr("local_file_inspection_panel.compare_document_with_local", "Compare document with Local")) { uri ->
        val foreground = TransferPrivacyRuntime.lifecycleRevision
        val revision = LocalMutationFence.revision.snapshot()
        progress(0)
        notice = null
        runRead {
            val worker = currentCoroutineContext()[Job]
            fun active() = worker?.isActive == true && current() &&
                foreground == TransferPrivacyRuntime.lifecycleRevision && LocalMutationFence.revision.isCurrent(revision)
            val report = withContext(Dispatchers.IO) {
                val port = engineProvider()
                if (!active() || port == null || port.checksumReview(shown.infoHash) != shown) return@withContext null
                val digest = LocalChecksumManifestDocument.deliveryDigest(context, uri, result.file.sizeBytes, ::active)
                if (!active() || digest == null) return@withContext null
                val fresh = port.inspectChecksum(shown, result.file, { !active() }, false, progress)
                if (!active() || engineProvider()?.checksumReview(shown.infoHash) != shown) null
                else result.compareDocument(fresh, digest)
            }
            if (active()) notice = report ?: tr("local_file_inspection_panel.could_not_confirm_both_reads_at_the",
                "Could not confirm both reads at the reviewed size. Check access and try again.")
        }
    }
    notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
