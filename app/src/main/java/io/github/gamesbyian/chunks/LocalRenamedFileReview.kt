package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.io.InputStream

/** Content evidence for one physical file of an exact stopped v1 registration. */
internal object LocalRenamedFileCheck {
    private const val MAX_LAYOUT_FILES = 256

    internal data class PieceWindow(
        val index: Int, val path: String, val length: Long,
        val prefixZeros: Long, val suffixZeros: Long, val firstPiece: Int, val endPiece: Int
    ) {
        val spanLength get() = prefixZeros + length + suffixZeros
    }

    class Review internal constructor(
        internal val hash: String,
        private val source: LocalCrossSeedComparison.Source,
        internal val window: PieceWindow,
        internal val multiFile: Boolean,
        internal val pieceLength: Int,
        internal val pieceHashes: ByteArray
    ) {
        internal fun current(port: LocalDetailsPort?): Boolean {
            val status = port?.status(hash) ?: return false
            if (!status.stopped || !source.current(status)) return false
            val file = port.files(hash)?.singleOrNull { it.index == window.index } ?: return false
            return file.wanted && file.path == window.path && file.sizeBytes == window.length
        }

        internal fun message(result: Result): String =
            if (result == Result.MATCH && multiFile)
                "Every torrent piece covering ${window.path} matches the selected file. The transfer still uses its current folder."
            else result.message
    }

    enum class Result(val message: String) {
        MATCH("All torrent pieces match the selected file. The transfer still points at its current folder."),
        MISMATCH("The selected file’s bytes do not match this torrent."),
        CHANGED("The stopped transfer changed. Open the current transfer and check again."),
        UNAVAILABLE("The selected file could not be read safely at the expected size."),
        CANCELLED("File check cancelled.")
    }

    fun capture(port: LocalDetailsPort?, hash: String): List<Review>? {
        return try {
            val status = port?.status(hash)?.takeIf { it.stopped } ?: return null
            val source = LocalCrossSeedComparison.Source.capture(hash, status) ?: return null
            val definition = port.metainfo(hash) ?: return null
            val preview = TorrentMetainfoReader.preview(definition)
            if (preview.infoHashV1 != hash || preview.fileCount !in 1..MAX_LAYOUT_FILES) return null
            val native = port.files(hash) ?: return null
            val declared = members(preview).withIndex().filterNot { it.value.padding }
            if (native.size != declared.size || native.zip(declared).any { (file, member) ->
                    file.index != member.index || file.path != member.value.path ||
                        file.sizeBytes != member.value.sizeBytes
                }) return null
            val digests = TorrentMetainfoReader.v1PieceHashes(definition)
            val wanted = native.filter { it.wanted }.mapTo(HashSet()) { it.index }
            val fresh = port.status(hash)
            if (fresh?.stopped != true || !source.current(fresh)) return null
            windows(preview).filter { it.index in wanted }.map { window ->
                Review(hash, source, window, preview.files.isNotEmpty(), preview.pieceLength.toInt(),
                    digests.copyOfRange(window.firstPiece * 20, window.endPiece * 20))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private fun members(preview: TorrentMetainfoPreview) = preview.files.ifEmpty {
        listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, padding = false))
    }

    internal fun windows(preview: TorrentMetainfoPreview): List<PieceWindow> {
        data class PhysicalFile(val index: Int, val path: String, val start: Long, val end: Long)
        var offset = 0L
        val physical = members(preview).mapIndexedNotNull { index, member ->
            val start = offset
            offset += member.sizeBytes
            if (member.padding || offset == start) null else PhysicalFile(index, member.path, start, offset)
        }
        val pieceLength = preview.pieceLength
        return physical.mapIndexedNotNull { row, file ->
            val pieceStart = file.start - file.start % pieceLength
            val pieceEnd = file.end + minOf(preview.sizeBytes - file.end,
                (pieceLength - file.end % pieceLength) % pieceLength)
            // Every other byte in an overlapping piece must be declared padding.
            val previousEnd = physical.getOrNull(row - 1)?.end ?: 0L
            val nextStart = physical.getOrNull(row + 1)?.start ?: preview.sizeBytes
            if (previousEnd > pieceStart || nextStart < pieceEnd ||
                pieceEnd - pieceStart > LocalPinnedPayloadRead.MAX_BYTES) null
            else PieceWindow(file.index, file.path, file.end - file.start,
                file.start - pieceStart, pieceEnd - file.end, (pieceStart / pieceLength).toInt(),
                ((pieceEnd - 1) / pieceLength + 1).toInt())
        }
    }

    fun check(resolver: ContentResolver, document: Uri, review: Review, currentPort: () -> LocalDetailsPort?,
              cancelled: () -> Boolean = { false }): Result {
        if (cancelled()) return Result.CANCELLED
        if (document.scheme != ContentResolver.SCHEME_CONTENT) return Result.UNAVAILABLE
        return try {
            if (!review.current(currentPort())) return Result.CHANGED
            if (cancelled()) return Result.CANCELLED
            val parcel = resolver.openFileDescriptor(document, "r") ?: return Result.UNAVAILABLE
            ParcelFileDescriptor.AutoCloseInputStream(parcel).use { input ->
                val window = review.window
                val fd = parcel.fileDescriptor
                val stat = Os.fstat(fd)
                val pinned = LocalPinnedReadIdentity.from(stat)
                if (!pinned.matches(stat) || pinned.size != window.length) return Result.UNAVAILABLE
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var offset = 0L
                while (offset < window.length) {
                    if (cancelled()) return Result.CANCELLED
                    val limit = minOf(buffer.size.toLong(), window.length - offset).toInt()
                    val count = Os.pread(fd, buffer, 0, limit, offset)
                    if (count !in 1..limit) return Result.UNAVAILABLE
                    digest.update(buffer, 0, count)
                    offset += count
                }
                val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val verification = verify(input, window, review.pieceLength, review.pieceHashes,
                    sha256, buffer, cancelled)
                if (cancelled()) return Result.CANCELLED
                if (!review.current(currentPort())) return Result.CHANGED
                if (!pinned.matches(Os.fstat(fd))) return Result.UNAVAILABLE
                when (verification) {
                    LocalCrossSeedComparison.Verification.MATCH -> Result.MATCH
                    LocalCrossSeedComparison.Verification.MISMATCH -> Result.MISMATCH
                    else -> Result.UNAVAILABLE
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (cancelled()) Result.CANCELLED else Result.UNAVAILABLE
        }
    }

    internal fun verify(input: InputStream, window: PieceWindow, pieceLength: Int, pieceHashes: ByteArray,
                        sha256: String, buffer: ByteArray, cancelled: () -> Boolean): LocalCrossSeedComparison.Verification {
        val pieces = LocalCrossSeedComparison.PieceAccumulator(window.spanLength, pieceLength, pieceHashes)
        val verified = LocalCrossSeedComparison.consumePadding(window.prefixZeros, pieces, buffer, cancelled) &&
            LocalCrossSeedComparison.consumeMember(input, window.length, sha256, pieces, buffer, cancelled) &&
            LocalCrossSeedComparison.consumePadding(window.suffixZeros, pieces, buffer, cancelled)
        return if (cancelled()) LocalCrossSeedComparison.Verification.CANCELLED
            else if (!verified) LocalCrossSeedComparison.Verification.UNAVAILABLE else pieces.finish()
    }
}

@Composable
internal fun LocalRenamedFileReview(infoHash: String,
    engine: () -> LocalDetailsPort? = { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }
) = key(infoHash) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentEngine by rememberUpdatedState(engine)
    var review by remember { mutableStateOf<LocalRenamedFileCheck.Review?>(null) }
    var choices by remember { mutableStateOf<List<LocalRenamedFileCheck.Review>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val contract = remember {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val picker = rememberLauncherForActivityResult(contract) { uri ->
        val selected = review
        review = null
        if (selected == null || uri == null) busy = false
        else checking = scope.launch {
            try {
                message = withContext(Dispatchers.IO) {
                    val operation = currentCoroutineContext()
                    val result = LocalRenamedFileCheck.check(context.contentResolver, uri, selected, { currentEngine() }) {
                        !operation.isActive
                    }
                    selected.message(result)
                }
            } finally {
                checking = null
                busy = false
            }
        }
    }
    fun select(file: LocalRenamedFileCheck.Review) {
        choices = emptyList()
        review = file
        try {
            picker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            review = null
            message = "No file picker is available."
            busy = false
        }
    }
    OutlinedButton(onClick = {
        busy = true
        message = null
        scope.launch {
            val files = withContext(Dispatchers.IO) { LocalRenamedFileCheck.capture(currentEngine(), infoHash) }
            when {
                files == null -> {
                    message = "File checks need a stopped v1 transfer and its exact file list."
                    busy = false
                }
                files.isEmpty() -> {
                    message = "No wanted file can be checked on its own. A renamed file that shares pieces needs the other files too."
                    busy = false
                }
                files.size == 1 && !files.single().multiFile -> select(files.single())
                else -> choices = files
            }
        }
    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Check a renamed file…") }
    if (choices.isNotEmpty()) {
        val dismiss = {
            choices = emptyList()
            busy = false
        }
        AlertDialog(onDismissRequest = dismiss, title = { Text("Which file was renamed?") },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Text("These files can be checked without reading other files in the transfer.")
                    choices.forEach { file ->
                        TextButton(onClick = { select(file) }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(file.window.path)
                        }
                    }
                }
            }, confirmButton = {}, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
    }
    checking?.let { job ->
        Text("Checking selected file…")
        OutlinedButton(onClick = {
            job.cancel()
            message = LocalRenamedFileCheck.Result.CANCELLED.message
        }, enabled = job.isActive, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel file check") }
    }
    message?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
