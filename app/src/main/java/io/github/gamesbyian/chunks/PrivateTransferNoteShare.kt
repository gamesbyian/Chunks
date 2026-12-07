package io.github.gamesbyian.chunks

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
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The caller displays only a confirmed saved note under the exact unlocked owner. */
@Composable
internal fun PrivateTransferNoteShare(scope: String, hash: String, saved: String, store: TransferNotesStore,
    onReload: () -> Unit) {
    val context = LocalContext.current
    val coroutine = rememberCoroutineScope()
    var allowed by remember(scope, hash) { mutableStateOf<Boolean?>(null) }
    var review by remember(scope, hash, saved) { mutableStateOf(false) }
    var working by remember(scope, hash) { mutableStateOf(false) }
    var notice by remember(scope, hash) { mutableStateOf<String?>(null) }
    var reloadNote by remember(scope, hash, saved) { mutableStateOf(false) }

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
        if (!review) {
            OutlinedButton(onClick = { review = true; notice = null }, enabled = !working,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Review note sharing…") }
        } else {
            Text("Share this saved text with the app you choose.", style = MaterialTheme.typography.bodySmall)
            Text(saved)
            LocalTransferConfirmationActions(confirmLabel = "Choose app to share note", cancelLabel = "Cancel sharing",
                enabled = !working, onCancel = { review = false }, onConfirm = {
                    working = true
                    coroutine.launch {
                        try {
                            val uri = withContext(Dispatchers.IO) {
                                val bytes = store.reviewedShareBytes(scope, hash, saved) ?: return@withContext null
                                val published = OwnedDiagnosticExportProvider.publish(context, "transfer-note.txt", bytes)
                                published.takeIf { store.reviewedShareBytes(scope, hash, saved) != null }
                            }
                            if (uri == null) {
                                allowed = withContext(Dispatchers.IO) { store.sharingAllowed(scope) }
                                reloadNote = true
                                notice = "The note or sharing permission changed. Review the saved note again."
                            } else OwnedDiagnosticShare.openChooser(context, uri, "text/plain", "transfer note")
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
