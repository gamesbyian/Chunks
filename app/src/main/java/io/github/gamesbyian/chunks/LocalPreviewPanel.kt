package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F09.02 Details on This device: preview one selected, unfinished file while it downloads. Listing reads the
 * engine only when asked; opening hands a temporary read-only grant to the app the person chooses.
 */
@Composable
internal fun LocalPreviewPanel(
    infoHash: String,
    engine: () -> LocalDetailsPort?,
    expected: io.github.gamesbyian.chunks.model.UnifiedTransferObservation? = null,
    open: (android.content.Context, android.content.Intent) -> Unit = { c, i -> c.startActivity(i) }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var files by remember(infoHash) { mutableStateOf<PreviewFiles?>(null) }
    var busy by remember(infoHash) { mutableStateOf(false) }
    var notice by remember(infoHash) { mutableStateOf<String?>(null) }

    fun list() {
        busy = true; notice = null
        scope.launch {
            val read = withContext(Dispatchers.IO) {
                try {
                    val port = engine() ?: return@withContext null
                    fun current() = port.status(infoHash)?.let { row ->
                        !row.stopped && matchesFileOwner(expected, row.infoHash, row.nativeReviewToken,
                            row.savePath, row.verifiedV2Identity)
                    } == true
                    if (!current()) return@withContext null
                    val inventory = port.files(infoHash) ?: return@withContext null
                    val visible = ArrayList<LocalTransferFile>(MAX_PREVIEW_FILES)
                    var remaining = 0
                    for (file in inventory) {
                        ensureActive()
                        if (file.wanted && file.priority > 0 && file.sizeBytes > 0 && file.doneBytes < file.sizeBytes) {
                            if (visible.size < MAX_PREVIEW_FILES) visible += file else remaining++
                        }
                    }
                    PreviewFiles(visible, remaining).takeIf { current() }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { null }
            }
            files = read
            if (read == null) notice = tr("local_preview_panel.preview_needs_this_transfer_to_be_running",
                "Preview needs this transfer to be running. Start it first; Chunks does not start it for a preview.")
            busy = false
        }
    }

    fun preview(file: LocalTransferFile) {
        busy = true; notice = null
        scope.launch {
            val prepared = withContext(Dispatchers.IO) {
                try {
                    engine()?.preparePreview(context.applicationContext, infoHash, file)?.takeIf {
                        matchesFileOwner(expected, it.infoHash, it.binding.token, it.binding.place,
                            it.binding.definition?.identity)
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { null }
            }
            val uri = prepared?.let { LocalPreviewAccess.issue(context.applicationContext, it) }
            notice = if (prepared == null || uri == null)
                tr("local_preview_panel.preview_is_not_available_for_this_file",
                    "Preview is not available for this file now. The transfer must be running with this file selected, Local privacy " +
                    "protection must be off, and at most two previews can be open.")
            else try {
                open(context, LocalPreviewAccess.chooser(uri, prepared.mime))
                tr("local_preview_panel.android_chooser_opened_the_app_reads_only",
                    "Android chooser opened. The app reads only parts that have arrived and match the torrent; where data has not " +
                    "arrived it waits up to 30 seconds and then gets a read error.")
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                LocalPreviewAccess.revoke(context, uri); throw cancel
            } catch (_: Exception) {
                LocalPreviewAccess.revoke(context, uri)
                tr("local_preview_panel.no_app_could_open_this_preview_access", "No app could open this preview. Access was revoked.")
            }
            busy = false
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = ::list, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_PREVIEW)) {
            Text(if (files == null) tr("local_preview_panel.preview_a_file_while_it_downloads", "Preview a file while it downloads…") else tr("local_preview_panel.list_files_to_preview_again",
                "List files to preview again"))
        }
        val shown = files
        if (shown != null) {
            Text(tr("local_preview_panel.while_an_app_previews_a_file_chunks",
                "While an app previews a file, Chunks asks for the parts it reads first. This can slow the rest of this transfer. " +
                "Skipped files are never fetched for a preview, and file priorities are not changed. The app gets temporary read-only " +
                "access for up to 10 minutes and may keep bytes it has read."),
                style = MaterialTheme.typography.bodySmall)
            if (shown.visible.isEmpty()) Text(tr("local_preview_panel.no_selected_file_is_still_downloading_finished",
                "No selected file is still downloading. Finished files open from Open or share."),
                style = MaterialTheme.typography.bodyMedium)
            shown.visible.forEach { file ->
                OutlinedButton(onClick = { preview(file) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("${ChunksSemantics.DETAILS_LOCAL_PREVIEW}.file")) {
                    Text(tr("local_preview_panel.preview_here",
                        "Preview {path} ({completionPercent}% here)",
                        file.path, file.completionPercent))
                }
            }
            if (shown.remaining > 0) Text(tr("local_preview_panel.and_more", "and {remaining} more", shown.remaining), style = MaterialTheme.typography.bodySmall)
        }
        if (busy) Text(tr("local_preview_panel.checking_this_transfer", "Checking this transfer…"), style = MaterialTheme.typography.bodySmall)
        notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("${ChunksSemantics.DETAILS_LOCAL_PREVIEW}.message")) }
    }
}

private const val MAX_PREVIEW_FILES = 20

private class PreviewFiles(val visible: List<LocalTransferFile>, val remaining: Int)
