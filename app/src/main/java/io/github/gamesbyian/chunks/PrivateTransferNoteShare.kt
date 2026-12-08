package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal suspend fun shareReviewedTransferNote(
    context: Context,
    scope: String,
    hash: String,
    saved: String,
    store: TransferNotesStore,
    prepare: (Context, String, ByteArray) -> OwnedDiagnosticExportProvider.PreparedExport = { ctx, name, bytes ->
        OwnedDiagnosticExportProvider.prepare(ctx, name, bytes)
    },
    handoff: (Uri) -> Unit
): Boolean = shareReviewedPrivateDocument(context, "transfer-note.txt",
    { store.reviewedShareBytes(scope, hash, saved) }, prepare, handoff)

internal suspend fun shareReviewedPrivateDocument(
    context: Context, filename: String, reviewedBytes: () -> ByteArray?,
    prepare: (Context, String, ByteArray) -> OwnedDiagnosticExportProvider.PreparedExport =
        { ctx, name, bytes -> OwnedDiagnosticExportProvider.prepare(ctx, name, bytes) },
    handoff: (Uri) -> Unit
): Boolean {
    var prepared: OwnedDiagnosticExportProvider.PreparedExport? = null
    try {
        val stillReviewed = withContext(Dispatchers.IO) {
            val bytes = reviewedBytes() ?: return@withContext false
            prepared = prepare(context, filename, bytes)
            reviewedBytes()?.contentEquals(bytes) == true
        }
        if (!stillReviewed) return false
        currentCoroutineContext().ensureActive()
        val export = requireNotNull(prepared)
        handoff(export.uri)
        export.handoff()
        return true
    } finally {
        prepared?.let { export ->
            withContext(NonCancellable + Dispatchers.IO) {
                try { export.close() } catch (_: java.io.IOException) {
                    android.util.Log.w("ChunksNoteShare", "Pending private export cleanup could not be confirmed")
                }
            }
        }
    }
}

/** The caller displays only a confirmed saved note under the exact unlocked owner. */
@Composable
internal fun PrivateTransferNoteShare(scope: String, hash: String, saved: String, store: TransferNotesStore,
    copyOwner: DetailCopyOwner?, onReload: () -> Unit) {
    val context = LocalContext.current
    val coroutine = rememberCoroutineScope()
    var allowed by remember(scope, hash) { mutableStateOf<Boolean?>(null) }
    var review by remember(scope, hash, saved) { mutableStateOf(false) }
    var working by remember(scope, hash) { mutableStateOf(false) }
    var notice by remember(scope, hash) { mutableStateOf<String?>(null) }
    var reloadNote by remember(scope, hash, saved) { mutableStateOf(false) }
    var clipboardReview by remember(scope, hash, saved, copyOwner?.generation) { mutableStateOf<Long?>(null) }
    val latestCopyOwner by rememberUpdatedState(copyOwner)

    LaunchedEffect(scope, hash) {
        try {
            allowed = withContext(Dispatchers.IO) { store.sharingAllowed(scope) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            notice = "Note sharing settings could not be read."
        }
    }

    val canShare = allowed
    if (canShare != null) {
        OutlinedButton(onClick = {
            review = false
            clipboardReview = null
            reloadNote = false
            working = true
            notice = null
            coroutine.launch {
                try {
                    val changed = withContext(Dispatchers.IO) { store.setSharingAllowed(scope, !canShare) }
                    allowed = changed && !canShare
                    if (!changed) notice = "The note sharing change could not be confirmed."
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: RuntimeException) {
                    allowed = false
                    notice = "The note sharing change could not be confirmed."
                } finally {
                    working = false
                }
            }
        }, enabled = !working, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (canShare) "Turn off note sharing for this client" else "Allow note sharing for this client")
        }
    }
    if (canShare == true && saved.isNotEmpty()) {
        val reviewed = clipboardReview
        if (reviewed != null && copyOwner != null) {
            ReviewedPrivateNoteClipboard(saved, copyOwner, reviewed, onClose = { clipboardReview = null }) {
                clipboardReview = null
                reloadNote = true
                notice = "The note or sharing permission changed. Review the saved note again."
            }
        } else if (!review) {
            OutlinedButton(onClick = { review = true; notice = null }, enabled = !working,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Review note sharing…") }
            if (copyOwner != null) OutlinedButton(onClick = {
                if (!copyOwner.current()) return@OutlinedButton
                working = true
                notice = null
                coroutine.launch {
                    try {
                        val proof = withContext(Dispatchers.IO) { store.reviewedClipboardRevision(scope, hash, saved) }
                        val latest = latestCopyOwner
                        if (proof != null && latest?.generation == copyOwner.generation && latest.current()) {
                            clipboardReview = proof
                        } else {
                            reloadNote = true
                            notice = "The note or sharing permission changed. Review the saved note again."
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        notice = "The note could not be reviewed for copying."
                    } finally { working = false }
                }
            }, enabled = !working, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Review note copying…")
            }
        } else {
            Text("Share this saved text with the app you choose.", style = MaterialTheme.typography.bodySmall)
            Text(saved)
            LocalTransferConfirmationActions(confirmLabel = "Choose app to share note", cancelLabel = "Cancel sharing",
                enabled = !working, onCancel = { review = false }, onConfirm = {
                    working = true
                    coroutine.launch {
                        try {
                            val shared = shareReviewedTransferNote(context, scope, hash, saved, store) { uri ->
                                OwnedDiagnosticShare.openChooser(context, uri, "text/plain", "transfer note")
                            }
                            if (!shared) {
                                allowed = withContext(Dispatchers.IO) { store.sharingAllowed(scope) }
                                reloadNote = true
                                notice = "The note or sharing permission changed. Review the saved note again."
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            notice = "The note could not be shared."
                        } finally {
                            working = false
                            review = false
                        }
                    }
                })
        }
    }
    notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (reloadNote) OutlinedButton(onClick = onReload, enabled = !working,
        modifier = Modifier.heightIn(min = 48.dp)) { Text("Reload saved note") }
}

@Composable
private fun ReviewedPrivateNoteClipboard(saved: String, owner: DetailCopyOwner, reviewedRevision: Long,
    onClose: () -> Unit, onRevoked: () -> Unit) {
    val revision by TransferNotesStore.exportRevision.collectAsState()
    val clipboard = rememberInformationClipboard(owner.generation to reviewedRevision, sensitive = true) {
        owner.current() && TransferNotesStore.exportRevision.value == reviewedRevision
    }
    LaunchedEffect(revision) { if (revision != reviewedRevision) onRevoked() }
    BackHandler(onBack = onClose)
    if (revision != reviewedRevision) return
    Text("Copy the saved note or select the part you need. The system clipboard can be accessed outside Chunks.",
        style = MaterialTheme.typography.bodySmall)
    SelectableInformation(clipboard) { Text(saved) }
    LocalTransferConfirmationActions(confirmLabel = "Copy full note", cancelLabel = "Done reviewing copy",
        enabled = true, onCancel = onClose, onConfirm = { clipboard.copy(saved) })
}
