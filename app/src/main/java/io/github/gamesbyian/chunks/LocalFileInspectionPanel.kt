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
import androidx.compose.material3.OutlinedTextField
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
                notice = "Inspection cancelled. No checksum was accepted."
                throw cancel
            } catch (_: Exception) {
                notice = "Independent inspection could not be completed."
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
                notice = "No eligible files could be reviewed. This version supports completed wanted files of a complete local transfer, up to 64 GiB each."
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
            notice = "Choose a checksum document from the Android file picker."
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
        ) { Text(if (expanded) "Hide checksum inspection" else "Inspect checksums…") }
        if (!expanded) return@Column
        Text("Independent SHA-256 and byte size. Reads the selected Local file twice. This does not recheck torrent pieces.",
            style = MaterialTheme.typography.bodySmall)
        notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val shown = review
        if (shown != null) {
            Box {
                OutlinedButton(onClick = { manifestMenu = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_browse_file, "Choose checksum manifest…") }
                DropdownMenu(expanded = manifestMenu, onDismissRequest = { manifestMenu = false }) {
                    LocalChecksumComparison.Algorithm.entries.forEach { algorithm ->
                        DropdownMenuItem(text = { Text(manifestFormat(algorithm)) }, onClick = {
                            manifestMenu = false
                            manifestAlgorithm = algorithm
                            try {
                                manifestPicker.launch(arrayOf("*/*"))
                            } catch (_: ActivityNotFoundException) {
                                notice = "The Android file picker is unavailable."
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
                        null -> notice = "The local client is unavailable."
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
                                ?: LocalChecksumManifest.Outcome.Refused("The local client is unavailable.")
                        }
                        manifestOutcome = result
                    }
                }
            }
            OutlinedButton(onClick = { includeLegacy = !includeLegacy }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics { stateDescription = if (includeLegacy) "On" else "Off" }) {
                Text("Include legacy checksums: " + if (includeLegacy) "On" else "Off")
            }
            Text("SHA-1 and MD5 are weak; CRC-32 is non-cryptographic. Optional legacy checksums are for comparison with older supplied values, not security proof.",
                style = MaterialTheme.typography.bodySmall)
            val pageSize = 8
            val lastPage = (shown.files.size - 1) / pageSize
            Text("Files " + (page * pageSize + 1) + "–" +
                minOf((page + 1) * pageSize, shown.files.size) + " of " + shown.files.size)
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
                                    ?: LocalFileInspection.Outcome.Refused("The local client is unavailable.")
                            }
                            outcome = result
                        }
                    }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text("Inspect " + file.path + " (" + file.sizeBytes + " bytes)") }
            }
            if (lastPage > 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { page-- }, enabled = !busy && page > 0,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Previous files") }
                    OutlinedButton(onClick = { page++ }, enabled = !busy && page < lastPage,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Next files") }
                }
            }
            OutlinedButton(onClick = ::loadReview, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh file review") }
        }
        if (busy) {
            val file = selected
            Text(when {
                manifestReading -> "Read $progress of ${(manifest?.totalBytes ?: 0) * 2} planned bytes (two passes)…"
                file != null -> "Reading $progress of ${file.sizeBytes * 2} bytes (two passes)…"
                else -> "Preparing checksum review…"
            })
            OutlinedButton(onClick = { task?.cancel() },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Cancel inspection") }
        }
        when (val result = outcome) {
            is LocalFileInspection.Outcome.Refused -> SelectableDetailText(copyOwner, result.reason) {
                Text(result.reason, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            is LocalFileInspection.Outcome.Observed -> {
                Text("Two matching reads of " + result.file.path + " (" + result.file.sizeBytes + " bytes).",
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
                                .semantics { stateDescription = if (comparisonAlgorithm == algorithm) "Selected" else "Not selected" }) {
                            Text("Compare " + algorithm.label)
                        }
                    }
                }
                val algorithm = comparisonAlgorithm.takeIf { it in checksums }
                    ?: LocalChecksumComparison.Algorithm.SHA256
                CopyDetailValue(copyOwner, "Copy ${algorithm.label} checksum", requireNotNull(checksums[algorithm]))
                OutlinedTextField(value = supplied, onValueChange = { supplied = it.take(LocalChecksumComparison.MAX_INPUT + 1) },
                    label = { Text("Compare supplied " + algorithm.label) },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Paste a digest or one checksum-file row naming this exact relative path: " + result.file.path,
                    style = MaterialTheme.typography.bodySmall)
                when (LocalChecksumComparison.compare(algorithm, requireNotNull(checksums[algorithm]), supplied, result.file.path)) {
                    LocalChecksumComparison.State.NONE -> Unit
                    LocalChecksumComparison.State.INVALID -> Text("Enter " + algorithm.digits + " hexadecimal characters or one supported checksum-file row.")
                    LocalChecksumComparison.State.WRONG_FILE -> Text("This checksum row does not name the exact reviewed file.")
                    LocalChecksumComparison.State.MATCHES -> Text("Matches supplied checksum. Its origin is not verified.")
                    LocalChecksumComparison.State.DIFFERS -> Text("Does not match supplied checksum. No files were changed.")
                }
                if (result.isPicture) PicturePreviewImage(result.picture, result.file.path)
                result.textPreview?.let { preview ->
                    Text(if (result.previewTruncated) "UTF-8 text preview (first 64 KiB; truncated)"
                        else "UTF-8 text preview", style = MaterialTheme.typography.titleSmall)
                    SelectableDetailText(copyOwner, preview) {
                        Text(preview, style = MaterialTheme.typography.bodySmall)
                    }
                    CopyDetailValue(copyOwner, "Copy text preview", preview)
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
            Text("Check files with ${file.path}…")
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
    val heading = "${manifestFormat(plan.algorithm)} · ${plan.entries.size} rows · ${plan.eligibleCount} exact eligible files"
    val conclusion = when (outcome) {
        is LocalChecksumManifest.Outcome.Refused -> outcome.reason
        is LocalChecksumManifest.Outcome.Compared -> {
            val counts = outcome.rows.groupingBy { it.status }.eachCount()
            "${counts[LocalChecksumManifest.Status.MATCH] ?: 0} matched, " +
                "${counts[LocalChecksumManifest.Status.DIFFERENT] ?: 0} differed, " +
                "${counts[LocalChecksumManifest.Status.UNLISTED] ?: 0} had no eligible file, " +
                "${counts[LocalChecksumManifest.Status.UNREADABLE] ?: 0} could not be read."
        }
        null -> null
    }
    val attribution = "Anyone could have written the manifest. A match neither verifies its origin nor checks BitTorrent pieces."
    val pageSize = 8
    val start = page * pageSize
    val end = minOf(start + pageSize, plan.entries.size)
    val pageLabel = "Manifest rows ${start + 1}–$end of ${plan.entries.size}"
    val rows = (start until end).map { index ->
        val entry = plan.entries[index]
        val label = compared?.get(index)?.status?.label
            ?: if (entry.file != null) "Ready to compare" else LocalChecksumManifest.Status.UNLISTED.label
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
            Text("Copy displayed manifest rows")
        }
    }
    if (plan.entries.size > pageSize) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { setPage(page - 1) }, enabled = page > 0,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Previous rows") }
            OutlinedButton(onClick = { setPage(page + 1) }, enabled = end < plan.entries.size,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Next rows") }
        }
    }
    if (plan.totalBytes > LocalPinnedPayloadRead.MAX_BYTES)
        Text("The eligible files exceed 64 GiB in total. Choose a smaller manifest.")
    if (plan.canRead && compared == null) {
        OutlinedButton(onClick = compare, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Compare ${plan.eligibleCount} manifest files") }
        Text("${plan.totalBytes} bytes of eligible files, read twice.", style = MaterialTheme.typography.bodySmall)
    }
}

internal fun LocalFileInspection.Outcome.Observed.compareDocument(fresh: LocalFileInspection.Outcome, digest: String): String? {
    if (fresh !is LocalFileInspection.Outcome.Observed || fresh.file != file || fresh.sha256 != sha256) return null
    return if (sha256 == digest) "Document and Local SHA-256 match for ${file.path}. The two locations may refer to the same file."
    else "Document and Local SHA-256 differ for ${file.path}. No files changed."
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
        "Read the chosen document once (${result.file.sizeBytes} bytes) and inspect ${result.file.path} again.",
        "Compare document with Local") { uri ->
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
            if (active()) notice = report ?: "Could not confirm both reads at the reviewed size. Check access and try again."
        }
    }
    notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
