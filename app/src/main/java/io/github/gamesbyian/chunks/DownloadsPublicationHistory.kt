package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.LocalPrivacyControls
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object DownloadsPublicationHistory {
    private val receiptName = Regex("[0-9a-f]{32}\\.log")
    private const val MAX_SCANNED = 256
    private const val MAX_DISPLAYED = 12

    data class Row(val operationId: String, val recorded: OwnedMediaStorePublicationJournal.Evidence?)
    data class Inventory(val rows: List<Row>, val limited: Boolean)

    fun recent(context: Context): Inventory? {
        return try {
            val root = OwnedMediaStorePublicationJournal.journalRoot(context)
            if (!Files.exists(root, NOFOLLOW_LINKS)) return Inventory(emptyList(), false)
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return null
            val candidates = Files.newDirectoryStream(root).use { entries ->
                entries.asSequence().take(MAX_SCANNED + 1).toList()
            }
            val byModified = candidates.take(MAX_SCANNED).filter {
                receiptName.matches(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS)
            }.map { path -> path to modified(path) }
                .sortedWith(compareByDescending<Pair<Path, Long>> { it.second }.thenBy { it.first.fileName })
            val rows = byModified.take(MAX_DISPLAYED).map { (path, _) ->
                val id = path.fileName.toString().removeSuffix(".log")
                Row(id, OwnedMediaStorePublicationJournal.readEvidence(context, id))
            }
            Inventory(rows, candidates.size > MAX_SCANNED || byModified.size > MAX_DISPLAYED)
        } catch (_: IOException) {
            null
        } catch (_: DirectoryIteratorException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun checkedText(row: Row, checked: OwnedMediaStorePublicationJournal.Assessment): String? {
        val evidence = row.recorded ?: return null
        if (row.operationId != checked.operationId || evidence.operationId != row.operationId) return null
        return listOf("Downloads export receipt", "Operation ID: ${row.operationId}",
            "Recorded name: ${evidence.requestedName}", "Recorded size: ${evidence.expectedSize} bytes",
            "Recorded SHA-256: ${evidence.expectedSha256}", "Current check: " + statusText(checked.verdict))
            .joinToString("\n")
    }

    fun statusText(verdict: OwnedMediaStorePublicationJournal.Verdict): String = when (verdict) {
        OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED ->
            "The published Downloads file matches the verified bytes."
        OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PENDING ->
            "The verified file is still pending in Downloads."
        OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION ->
            "The current Downloads file could not be confirmed."
    }

    private fun modified(path: Path): Long = try {
        Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis()
    } catch (_: IOException) {
        Long.MIN_VALUE
    }
}

@Composable
internal fun DownloadsPublicationHistoryPanel(modifier: Modifier = Modifier) {
    // This section is hosted by the exact Local transfer privacy gate.
    if (LocalPrivacyControls.current == null) return
    val context = LocalContext.current.applicationContext
    val revision = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    fun canShow() = revision == TransferPrivacyPolicyStore.revision &&
        lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
        visibility == TransferPrivacyRuntime.visibilityRevision &&
        TransferPrivacyRuntime.session.mayView(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    val scope = rememberCoroutineScope()
    var open by remember(revision, lifecycle, visibility) { mutableStateOf(false) }
    var inventory by remember(revision, lifecycle, visibility) { mutableStateOf<DownloadsPublicationHistory.Inventory?>(null) }
    var checked by remember(revision, lifecycle, visibility) { mutableStateOf<OwnedMediaStorePublicationJournal.Assessment?>(null) }
    var verifying by remember(revision, lifecycle, visibility) { mutableStateOf(false) }
    var loaded by remember(revision, lifecycle, visibility) { mutableStateOf(false) }
    LaunchedEffect(open, revision, lifecycle, visibility) {
        if (open && canShow()) {
            loaded = false
            val result = withContext(Dispatchers.IO) { DownloadsPublicationHistory.recent(context) }
            if (canShow()) {
                inventory = result
                loaded = true
            }
        }
    }
    if (!canShow()) return

    OutlinedButton(onClick = {
        open = !open
        inventory = null
        checked = null
        loaded = false
    }, enabled = !verifying, modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (open) "Hide Downloads export receipts" else "Review Downloads export receipts")
    }
    if (!open) return
    val available = inventory
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            !loaded -> Text("Reading saved Downloads export receipts…")
            available == null -> Text("The saved Downloads export receipts are unavailable.")
            available.rows.isEmpty() -> Text("No Downloads export receipts were found.")
            else -> {
                if (available.limited) Text("Showing up to 12 receipts from the bounded local history.")
                available.rows.forEach { row ->
                    val evidence = row.recorded
                    val owner = DetailCopyOwner(listOf(row, revision, lifecycle, visibility)) { open && canShow() && inventory === available }
                    SelectableDetailText(owner, row) {
                        Text(evidence?.let { it.requestedName + " · ${it.expectedSize} bytes" }
                            ?: "Unrecognized export receipt")
                    }
                    CopyDetailValue(owner, "Copy export operation ID", row.operationId)
                    OutlinedButton(onClick = {
                        if (!owner.current() || verifying) return@OutlinedButton
                        verifying = true
                        checked = null
                        scope.launch {
                            try {
                                val status = withContext(Dispatchers.IO) {
                                    OwnedMediaStorePublicationJournal.assess(context, row.operationId)
                                }
                                if (owner.current()) checked = status
                            } finally {
                                verifying = false
                            }
                        }
                    }, enabled = !verifying, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Check export " + (evidence?.requestedName ?: row.operationId))
                    }
                    val status = checked?.takeIf { it.operationId == row.operationId }
                    if (status != null) {
                        val receipt = DownloadsPublicationHistory.checkedText(row, status)
                        val checkedOwner = DetailCopyOwner(owner.generation to status) {
                            owner.current() && checked === status
                        }
                        if (receipt == null) {
                            Text(DownloadsPublicationHistory.statusText(status.verdict),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        } else {
                            SelectableDetailText(checkedOwner, receipt) {
                                Text(receipt.substringBeforeLast('\n'), style = MaterialTheme.typography.bodySmall)
                                Text(DownloadsPublicationHistory.statusText(status.verdict),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            }
                            CopyDetailValue(checkedOwner, "Copy checked export receipt", receipt)
                        }
                    }
                }
            }
        }
    }
}
