package io.github.gamesbyian.chunks

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun ReviewReadCache(record: LocalWebDavReceiptJournal.Pending, enabled: Boolean, current: () -> Boolean,
                             checkpoint: () -> RetrievalCheckpoint?) {
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val allowed by rememberUpdatedState(enabled)
    key(record, enabled, foreground, visibility) {
        val fence = remember { LocalMutationFence.revision.snapshot() }
        CheckpointControls(record, enabled, {
            allowed && foreground == TransferPrivacyRuntime.lifecycleRevision &&
                visibility == TransferPrivacyRuntime.visibilityRevision &&
                LocalMutationFence.revision.isCurrent(fence) && current()
        }, checkpoint)
    }
}

@Composable
private fun CheckpointControls(record: LocalWebDavReceiptJournal.Pending, enabled: Boolean, current: () -> Boolean,
                               checkpoint: () -> RetrievalCheckpoint?) {
    val scope = rememberCoroutineScope()
    var review by remember(record) { mutableStateOf<RetrievalCheckpoint.Review?>(null) }
    var busy by remember(record) { mutableStateOf(false) }
    var message by remember(record) { mutableStateOf("") }
    val expected = review
    fun run(remove: Boolean) {
        if (busy || !enabled || !current() || review !== expected) return
        busy = true
        scope.launch {
            try {
                var removed = false
                val found = withContext(Dispatchers.IO) {
                    val job = kotlinx.coroutines.currentCoroutineContext()
                    fun active() = job.isActive && current() && review === expected
                    if (remove && expected != null) {
                        removed = expected.checkpoint.discard(expected, ::active)
                        null
                    } else checkpoint()?.review(::active)
                }
                if (current()) {
                    review = found
                    message = when {
                        removed -> tr("retrieval_checkpoint_controls.private_checkpoint_discarded", "Private checkpoint discarded.")
                        remove -> tr("retrieval_checkpoint_controls.could_not_confirm_removal_check_the_cache",
                            "Could not confirm removal. Check the cache again.")
                        found == null -> tr("retrieval_checkpoint_controls.no_private_downloads_checkpoint_confirmed",
                            "No private Downloads checkpoint confirmed.")
                        else -> ""
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { review = null; message = tr("retrieval_checkpoint_controls.could_not_confirm_this_checkpoint",
                "Could not confirm this checkpoint.") }
            finally { busy = false }
        }
    }
    OutlinedButton({ run(false) }, enabled = enabled && !busy) { Text(tr("retrieval_checkpoint_controls.check_downloads_cache_for",
        "Check Downloads cache for {recordName}",
        record.name)) }
    if (expected != null) {
        Text(tr("retrieval_checkpoint_controls.bytes_in_private_cache_including_any_resume",
            "{expectedCount} bytes in private cache, including any resume metadata. Discarding loses this checkpoint. Local, " +
            "published and remote files and receipts stay unchanged. A new read may need the entire file.",
            expected.size))
        OutlinedButton({ run(true) }, enabled = enabled && !busy) { Text(tr("retrieval_checkpoint_controls.discard_only_this_private_checkpoint",
            "Discard only this private checkpoint")) }
    }
    if (message.isNotEmpty()) Text(message)
}
