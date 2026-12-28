package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Build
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
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private const val BLOCK = 1024 * 1024
    private const val HEADROOM = 64L * 1024 * 1024

    /** Downloads keeps a name and type it supports. Any other file keeps its bytes under a plain name. */
    fun downloadsName(name: String): String {
        val given = name.substringBeforeLast('.', name)
        // A name that Downloads can hold is kept. Otherwise only plain characters are.
        if (given.length <= 120 && OwnedMediaStoreDocumentPublication.zipMemberMime(name) != null) return name
        val stem = given.replace(Regex("[^A-Za-z0-9._() -]"), "_")
            .dropWhile { !it.isLetterOrDigit() }.take(120).ifEmpty { "Remote file" }
        val candidate = stem + "." + name.substringAfterLast('.', "bin")
        return if (OwnedMediaStoreDocumentPublication.zipMemberMime(candidate) != null) candidate else "$stem.bin"
    }

    private class Bytes(private val source: MediaByteSource, private val progress: (Long) -> Unit) : InputStream() {
        private var position = 0L
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position >= source.size) return -1
            val block = source.read(position, minOf(length, BLOCK))
            if (block.isEmpty()) throw IOException("Short remote file")
            block.copyInto(target, offset)
            position += block.size
            progress(position)
            return block.size
        }
    }

    fun digest(source: MediaByteSource, progress: (Long) -> Unit): String {
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BLOCK)
        Bytes(source, progress).use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                sha.update(buffer, 0, count)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun hasRoom(size: Long, available: Long) = size >= 0 && available - HEADROOM >= size

    /** Off main. Reads once to learn the checksum when no full check has, then once to write. */
    fun save(context: Context, file: RemoteHandoffFile, cancelled: () -> Boolean,
             progress: (writing: Boolean, bytes: Long) -> Unit): OwnedMediaStoreDocumentPublication.Receipt {
        fun live() = !cancelled() && file.authorized()
        if (!hasRoom(file.size, StatFs(Environment.getExternalStorageDirectory().path).availableBytes))
            throw IOException("Not enough free space on this device for this file.")
        val expected = file.sha256 ?: digest(file.bytes(::live)) { progress(false, it) }
        val name = downloadsName(file.name)
        return OwnedMediaStoreDocumentPublication.publishVerified(context, name,
            requireNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(name)),
            Bytes(file.bytes(::live)) { progress(true, it) }, file.size, expected,
            cancelled = { !live() }, maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
    }
}

@Composable
internal fun RemoteFileHandoffDialog(file: RemoteHandoffFile, source: String, close: () -> Unit) {
    ReviewableAlertDialog(onDismissRequest = close, title = { Text("Use ${file.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RemoteFileHandoff(file, source)
            }
        },
        confirmButton = { TextButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") } })
}

/** Only the whole-file copy to Downloads. */
@Composable
internal fun RemoteFileDownloadDialog(file: RemoteHandoffFile, source: String, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember(file) { mutableStateOf<String?>(null) }
    var task by remember(file) { mutableStateOf<Job?>(null) }
    val size = remember(file) { Formatter.formatFileSize(context, file.size) }
    ReviewableAlertDialog(onDismissRequest = { if (task == null) close() }, title = { Text("Download ${file.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("$size from $source to Downloads on this device.")
                RemoteFileSaveControls(file, size, task, { action ->
                    if (task == null) {
                        notice = null
                        task = scope.launch {
                            try { action() } catch (cancel: CancellationException) { throw cancel
                            } catch (error: Exception) {
                                notice = (error as? IOException)?.message?.takeIf { it.endsWith('.') } ?: "This file could not be read. Try again."
                            } finally { task = null }
                        }
                    }
                }, intro = false) { notice = it }
                notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            }
        },
        confirmButton = { TextButton(onClick = close, enabled = task == null, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") } })
}

@Composable
private fun RemoteFileHandoff(file: RemoteHandoffFile, source: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember(file) { mutableStateOf<String?>(null) }
    var task by remember(file) { mutableStateOf<Job?>(null) }
    val size = remember(file) { Formatter.formatFileSize(context, file.size) }

    fun run(action: suspend () -> Unit) {
        if (task != null) return
        notice = null
        task = scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                notice = (error as? IOException)?.message?.takeIf { it.endsWith('.') } ?: "This file could not be read. Find it again."
            } finally { task = null }
        }
    }
    fun open(share: Boolean) = run {
        val prepared = withContext(Dispatchers.IO) {
            LocalPayloadAccess.prepareRemote(context, file.name, file.size, file.privacyScope, file.authorized, file.bytes)
        }
        val uri = prepared?.let { LocalPayloadAccess.issue(context, it) }
        if (prepared == null || uri == null) {
            notice = "Not opened. This client's transfers must be unlocked without protection, the file must still be " +
                "where it was found, and at most eight files can be open to other apps."
        } else try {
            context.startActivity(LocalPayloadAccess.chooser(uri, prepared.mime, share))
            notice = "Choose an app. Whether it can play or seek in this file depends on the app."
        } catch (_: Exception) {
            LocalPayloadAccess.revoke(context, uri)
            notice = "No app here can open this file."
        }
    }

    Text("$size from $source.")
    Text("An app you choose reads only the parts it asks for. Each part is checked against the torrent first" +
        (if (file.unproven > 0) ", except ${Formatter.formatFileSize(context, file.unproven)} at the ends of this file" else "") + ". Access is " +
        "read-only and ends after 10 minutes without reading, or 6 hours. Some apps read the whole file.")
    HandoffButton("Open with…", task == null) { open(false) }
    HandoffButton("Share…", task == null) { open(true) }
    RemoteFileSaveControls(file, size, task, ::run) { notice = it }
    HandoffButton("Stop access for other apps", task == null) {
        LocalPayloadAccess.revokeAll(context)
        notice = "Other apps can no longer read files through Chunks. They keep what they already read."
    }
    notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

@Composable
private fun RemoteFileSaveControls(file: RemoteHandoffFile, size: String, task: Job?,
                                   run: (suspend () -> Unit) -> Unit, intro: Boolean = true, notice: (String) -> Unit) {
    val context = LocalContext.current
    var bytes by remember(file) { mutableLongStateOf(0L) }
    var writing by remember(file) { mutableStateOf<Boolean?>(null) }
    if (Build.VERSION.SDK_INT < 29) {
        Text("Saving a copy needs Android 10 or later.")
        return
    }
    val twice = if (file.sha256 == null) " and reads the file twice" else ""
    Text(if (intro) "If an app cannot read it this way, save a copy to Downloads. It uses $size here$twice. Keep this open until it finishes."
        else "This uses $size here$twice, to check the copy. Keep this open until it finishes.")
    HandoffButton("Save a copy to Downloads", task == null) {
        run {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val worker = currentCoroutineContext()[Job]
                    RemoteFileSave.save(context, file, { worker?.isActive != true }) { write, count ->
                        writing = write
                        bytes = count
                    }
                }
                notice("Saved ${saved.publishedName} in Downloads. All ${saved.sizeBytes} bytes were read back and match.")
            } finally { writing = null }
        }
    }
    writing?.let { write ->
        Text((if (write) "Saving: " else "Checking: ") + "${Formatter.formatFileSize(context, bytes)} of $size")
        HandoffButton("Cancel copy", task != null) {
            task?.cancel()
            notice("Copy cancelled. An unfinished file, if any, is listed in Downloads history.")
        }
    }
}

@Composable
private fun HandoffButton(label: String, enabled: Boolean, click: () -> Unit) {
    OutlinedButton(onClick = click, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(label) }
}
