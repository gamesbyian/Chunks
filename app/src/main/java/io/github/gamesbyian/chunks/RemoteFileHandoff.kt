package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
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
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.inspection.MediaByteStream
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One file of a transfer that is complete on its remote client. [authorized] is the route's own current check;
 * [bytes] returns only data whose whole pieces match the torrent, except [unproven].
 */
internal class RemoteHandoffFile(
    val path: String, val size: Long, val sha256: String?, val privacyScope: String,
    val authorized: () -> Boolean,
    /** Bytes at the file's ends that nothing can check. */
    val unproven: Long = 0,
    val bytes: (() -> Boolean) -> MediaByteSource
) {
    val name get() = path.substringAfterLast('/')
}

/** The explicit whole-file fallback, through the same owned Downloads publication as every other copy. */
internal object RemoteFileSave {
    private const val HEADROOM = 64L * 1024 * 1024

    /** Downloads keeps a name and type it supports. Any other file keeps its bytes under a plain name. */
    fun downloadsName(name: String): String {
        val given = name.substringBeforeLast('.', name)
        // A name that Downloads can hold is kept. Otherwise only plain characters are.
        if (given.length <= 120 && OwnedMediaStoreDocumentPublication.zipMemberMime(name) != null) return name
        val stem = given.replace(Regex("[^A-Za-z0-9._() -]"), "_")
            .dropWhile { !it.isLetterOrDigit() }.take(120).ifEmpty { tr("remote_file_handoff.remote_file", "Remote file") }
        val candidate = stem + "." + name.substringAfterLast('.', "bin")
        return if (OwnedMediaStoreDocumentPublication.zipMemberMime(candidate) != null) candidate else "$stem.bin"
    }

    fun digest(source: MediaByteSource, expectedSize: Long = source.size, progress: (Long) -> Unit): String =
        MediaByteStream(source, expectedSize, progress).sha256Remaining()

    fun hasRoom(size: Long, available: Long) = size >= 0 && available - HEADROOM >= size

    /** Off main. Reads once to learn the checksum when no full check has, then once to write. */
    fun save(context: Context, file: RemoteHandoffFile, cancelled: () -> Boolean,
             progress: (writing: Boolean, bytes: Long) -> Unit): OwnedMediaStoreDocumentPublication.Receipt {
        fun live() = !cancelled() && file.authorized()
        require(file.size in 0L..OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
        if (!live()) throw IOException(tr("remote_file_handoff.this_file_is_no_longer_available_to",
            "This file is no longer available to save."))
        if (!hasRoom(file.size, StatFs(Environment.getExternalStorageDirectory().path).availableBytes))
            throw IOException(tr("remote_file_handoff.not_enough_free_space_on_this_device",
                "Not enough free space on this device for this file."))
        val expected = file.sha256 ?: digest(file.bytes(::live), file.size) { progress(false, it) }
        val name = downloadsName(file.name)
        return OwnedMediaStoreDocumentPublication.publishVerified(context, name,
            requireNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(name)),
            MediaByteStream(file.bytes(::live), file.size) { progress(true, it) }, file.size, expected,
            cancelled = { !live() }, maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
    }
}

@Composable
internal fun RemoteFileHandoffDialog(file: RemoteHandoffFile, source: String, close: () -> Unit) =
    RemoteFileActionDialog(file, source, openWithApps = true, close = close)

/** Only the whole-file copy to Downloads. */
@Composable
internal fun RemoteFileDownloadDialog(file: RemoteHandoffFile, source: String, close: () -> Unit) =
    RemoteFileActionDialog(file, source, openWithApps = false, close = close)

@Composable
private fun RemoteFileActionDialog(file: RemoteHandoffFile, source: String, openWithApps: Boolean,
                                   close: () -> Unit) = key(file, openWithApps) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<String?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    val size = remember(context, file) { Formatter.formatFileSize(context, file.size) }

    fun run(action: suspend () -> Unit) {
        if (task != null) return
        notice = null
        task = scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                notice = (error as? IOException)?.message?.takeIf { it.endsWith('.') }
                    ?: if (openWithApps) tr("remote_file_handoff.this_file_could_not_be_read_find",
                        "This file could not be read. Find it again.") else tr("remote_file_handoff.this_file_could_not_be_read_try",
                        "This file could not be read. Try again.")
            } finally { task = null }
        }
    }
    fun open(share: Boolean) = run {
        val prepared = withContext(Dispatchers.IO) {
            LocalPayloadAccess.prepareRemote(context, file.name, file.size, file.privacyScope, file.authorized, file.bytes)
        }
        val uri = prepared?.let { LocalPayloadAccess.issue(context, it) }
        if (prepared == null || uri == null) {
            notice = tr("remote_file_handoff.not_opened_this_clients_transfers_must_be",
                "Not opened. This client's transfers must be unlocked without protection, the file must still be where it was found, " +
                "and at most eight files can be open to other apps.")
        } else try {
            context.startActivity(LocalPayloadAccess.chooser(uri, prepared.mime, share))
            notice = tr("remote_file_handoff.choose_an_app_whether_it_can_play",
                "Choose an app. Whether it can play or seek in this file depends on the app.")
        } catch (_: Exception) {
            LocalPayloadAccess.revoke(context, uri)
            notice = tr("remote_file_handoff.no_app_here_can_open_this_file", "No app here can open this file.")
        }
    }

    val canClose = openWithApps || task == null
    ReviewableAlertDialog(
        onDismissRequest = { if (canClose) close() },
        title = { Text(if (openWithApps) tr("remote_file_handoff.use", "Use {fileName}", file.name) else tr("remote_file_handoff.download", "Download {fileName}", file.name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (openWithApps) {
                    Text(tr("remote_file_handoff.from", "{size} from {source}.", size, source))
                    Text(tr("remote_file_handoff.an_app_you_choose_reads_only_the",
                        "An app you choose reads only the parts it asks for. Each part is checked against the torrent first{detail}. " +
                        "Access is read-only and ends after 10 minutes without reading, or 6 hours. Some apps read the whole file.",
                        (if (file.unproven > 0) tr("remote_file_handoff.except_at_the_ends_of_this_file",
                            ", except {context} at the ends of this file",
                            Formatter.formatFileSize(context, file.unproven)) else "")))
                    HandoffButton(tr("common.open_with", "Open with…"), task == null) { open(false) }
                    HandoffButton(tr("common.share_2", "Share…"), task == null) { open(true) }
                } else Text(tr("remote_file_handoff.from_to_downloads_on_this_device",
                    "{size} from {source} to Downloads on this device.",
                    size, source))
                RemoteFileSaveControls(file, size, task, ::run, intro = openWithApps) { notice = it }
                if (openWithApps) HandoffButton(tr("common.stop_access_for_other_apps", "Stop access for other apps"), task == null) {
                    LocalPayloadAccess.revokeAll(context)
                    notice = tr("common.other_apps_can_no_longer_read_files",
                        "Other apps can no longer read files through Chunks. They keep what they already read.")
                }
                notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            }
        },
        confirmButton = {
            TextButton(onClick = close, enabled = canClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.close", "Close")) }
        }
    )
}

@Composable
private fun RemoteFileSaveControls(file: RemoteHandoffFile, size: String, task: Job?,
                                   run: (suspend () -> Unit) -> Unit, intro: Boolean, notice: (String) -> Unit) {
    val context = LocalContext.current
    var bytes by remember(file) { mutableLongStateOf(0L) }
    var writing by remember(file) { mutableStateOf<Boolean?>(null) }
    val twice = if (file.sha256 == null) tr("remote_file_handoff.and_reads_the_file_twice", " and reads the file twice") else ""
    Text(if (intro) tr("remote_file_handoff.if_an_app_cannot_read_it_this",
        "If an app cannot read it this way, save a copy to Downloads. It uses {size} here{twice}. Keep this open until it finishes.",
        size, twice)
        else tr("remote_file_handoff.this_uses_here_to_check_the_copy",
            "This uses {size} here{twice}, to check the copy. Keep this open until it finishes.",
            size, twice))
    HandoffButton(tr("remote_file_handoff.save_a_copy_to_downloads", "Save a copy to Downloads"), task == null) {
        run {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val worker = currentCoroutineContext()[Job]
                    RemoteFileSave.save(context, file, { worker?.isActive != true }) { write, count ->
                        writing = write
                        bytes = count
                    }
                }
                notice(tr("remote_file_handoff.saved_in_downloads_all_bytes_were_read",
                    "Saved {publishedName} in Downloads. All {sizeBytes} bytes were read back and match.",
                    saved.publishedName, saved.sizeBytes))
            } finally { writing = null }
        }
    }
    writing?.let { write ->
        Text((if (write) tr("remote_file_handoff.saving", "Saving: ") else tr("remote_file_handoff.checking", "Checking: ")) + tr("remote_file_handoff.of",
            "{context} of {size}",
            Formatter.formatFileSize(context, bytes), size))
        HandoffButton(tr("remote_file_handoff.cancel_copy", "Cancel copy"), task != null) {
            task?.cancel()
            notice(tr("remote_file_handoff.copy_cancelled_an_unfinished_file_if_any",
                "Copy cancelled. An unfinished file, if any, is listed in Downloads history."))
        }
    }
}

@Composable
private fun HandoffButton(label: String, enabled: Boolean, click: () -> Unit) {
    OutlinedButton(onClick = click, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(label) }
}
