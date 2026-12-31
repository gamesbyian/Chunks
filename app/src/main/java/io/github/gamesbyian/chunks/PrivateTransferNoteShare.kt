package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.exports.shareReviewedPrivateDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal suspend fun shareReviewedTransferNote(
    context: Context,
    scope: String,
    hash: String,
    saved: String,
    store: TransferNotesStore,
    current: () -> Boolean = { true },
    prepare: (Context, String, ByteArray) -> OwnedDiagnosticExportProvider.PreparedExport = { ctx, name, bytes ->
        OwnedDiagnosticExportProvider.prepare(ctx, name, bytes)
    },
    handoff: (Uri) -> Unit
): Boolean {
    var revision: Long? = null
    return shareReviewedPrivateDocument(context, "transfer-note.txt",
        { if (current()) store.reviewedShareBytes(scope, hash, saved) else null },
        reviewStillCurrent = {
            val exact = store.reviewedNoteExportRevision(scope, hash, saved)
            revision = exact
            exact != null
        },
        prepare = prepare, mayHandoff = { current() && revision == TransferNotesStore.exportRevision.value }, handoff = handoff)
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
            notice = tr("private_transfer_note_share.note_sharing_settings_could_not_be_read", "Note sharing settings could not be read.")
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
                    if (!changed) notice = tr("private_transfer_note_share.the_note_sharing_change_could_not_be",
                        "The note sharing change could not be confirmed.")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: RuntimeException) {
                    allowed = false
                    notice = tr("private_transfer_note_share.the_note_sharing_change_could_not_be",
                        "The note sharing change could not be confirmed.")
                } finally {
                    working = false
                }
            }
        }, enabled = !working, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (canShare) tr("private_transfer_note_share.turn_off_note_sharing_for_this_client",
                "Turn off note sharing for this client") else tr("private_transfer_note_share.allow_note_sharing_for_this_client",
                "Allow note sharing for this client"))
        }
    }
    if (canShare == true && saved.isNotEmpty()) {
        val reviewed = clipboardReview
        if (reviewed != null && copyOwner != null) {
            ReviewedPrivateNoteClipboard(saved, copyOwner, reviewed, onClose = { clipboardReview = null }) {
                clipboardReview = null
                reloadNote = true
                notice = tr("private_transfer_note_share.the_note_or_sharing_permission_changed_review",
                    "The note or sharing permission changed. Review the saved note again.")
            }
        } else if (!review) {
            ResponsiveActionGroup(maxColumns = 2) { cell ->
                OutlinedButton(onClick = { review = true; notice = null }, enabled = !working,
                    modifier = cell) { Text(tr("private_transfer_note_share.review_note_sharing", "Review note sharing…")) }
                if (copyOwner != null) OutlinedButton(onClick = {
                    if (!copyOwner.current()) return@OutlinedButton
                    working = true
                    notice = null
                    coroutine.launch {
                        try {
                            val proof = withContext(Dispatchers.IO) { store.reviewedNoteExportRevision(scope, hash, saved) }
                            val latest = latestCopyOwner
                            if (proof != null && latest?.generation == copyOwner.generation && latest.current()) {
                                clipboardReview = proof
                            } else {
                                reloadNote = true
                                notice = tr("private_transfer_note_share.the_note_or_sharing_permission_changed_review",
                                    "The note or sharing permission changed. Review the saved note again.")
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            notice = tr("private_transfer_note_share.the_note_could_not_be_reviewed_for",
                                "The note could not be reviewed for copying.")
                        } finally { working = false }
                    }
                }, enabled = !working, modifier = cell) {
                    Text(tr("private_transfer_note_share.review_note_copying", "Review note copying…"))
            }
            }
        } else {
            Text(tr("private_transfer_note_share.share_this_saved_text_with_the_app", "Share this saved text with the app you choose."), style = MaterialTheme.typography.bodySmall)
            Text(saved)
            LocalTransferConfirmationActions(confirmLabel = tr("private_transfer_note_share.choose_app_to_share_note",
                "Choose app to share note"), cancelLabel = tr("common.cancel_sharing",
                "Cancel sharing"),
                enabled = !working, onCancel = { review = false }, onConfirm = {
                    working = true
                    coroutine.launch {
                        try {
                            fun current(): Boolean {
                                val owner = latestCopyOwner
                                if (!review) return false
                                if (copyOwner == null) return owner == null
                                return owner?.let { it.generation == copyOwner.generation && it.current() } == true
                            }
                            val shared = shareReviewedTransferNote(context, scope, hash, saved, store, current = ::current) { uri ->
                                OwnedDiagnosticShare.openChooser(context, uri, "text/plain", tr("private_transfer_note_share.transfer_note",
                                    "transfer note"))
                            }
                            if (!shared) {
                                allowed = withContext(Dispatchers.IO) { store.sharingAllowed(scope) }
                                reloadNote = true
                                notice = tr("private_transfer_note_share.the_note_or_sharing_permission_changed_review",
                                    "The note or sharing permission changed. Review the saved note again.")
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            notice = tr("private_transfer_note_share.the_note_could_not_be_shared", "The note could not be shared.")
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
        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("private_transfer_note_share.reload_saved_note", "Reload saved note")) }
}

@Composable
private fun ReviewedPrivateNoteClipboard(saved: String, owner: DetailCopyOwner, reviewedRevision: Long,
    onClose: () -> Unit, onRevoked: () -> Unit) {
    val revision by TransferNotesStore.exportRevision.collectAsState()
    val clipboard = rememberInformationClipboard(owner.generation to reviewedRevision, sensitive = true) {
        owner.current() && TransferNotesStore.exportRevision.value == reviewedRevision
    }
    LaunchedEffect(revision) { if (revision != reviewedRevision) onRevoked() }
    PartBackHandler(onBack = onClose)
    if (revision != reviewedRevision) return
    Text(tr("private_transfer_note_share.copy_the_saved_note_or_select_the",
        "Copy the saved note or select the part you need. The system clipboard can be accessed outside Chunks."),
        style = MaterialTheme.typography.bodySmall)
    SelectableInformation(clipboard) { Text(saved) }
    LocalTransferConfirmationActions(confirmLabel = tr("private_transfer_note_share.copy_full_note", "Copy full note"), cancelLabel = tr("private_transfer_note_share.done_reviewing_copy",
        "Done reviewing copy"),
        enabled = true, onCancel = onClose, onConfirm = { clipboard.copy(saved) })
}
