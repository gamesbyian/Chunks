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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/** Content evidence for the selected file and one stopped single-file v1 registration. */
internal object LocalRenamedFileCheck {
    class Review internal constructor(
        internal val hash: String,
        private val source: LocalCrossSeedComparison.Source,
        private val expectedPath: String,
        internal val length: Long,
        internal val pieceLength: Int,
        internal val pieceHashes: ByteArray
    ) {
        internal fun current(port: LocalDetailsPort?): Boolean {
            val status = port?.status(hash) ?: return false
            if (!status.stopped || !source.current(status)) return false
            val file = port.files(hash)?.singleOrNull() ?: return false
            return file.index == 0 && file.wanted && file.path == expectedPath && file.sizeBytes == length
        }
    }

    enum class Result(val message: String) {
        MATCH("All torrent pieces match the selected file. The transfer still points at its current folder."),
        MISMATCH("The selected file’s bytes do not match this torrent."),
        CHANGED("The stopped transfer changed. Open the current transfer and check again."),
        UNAVAILABLE("The selected file could not be read safely at the expected size."),
        CANCELLED("File check cancelled.")
    }

    fun capture(port: LocalDetailsPort?, hash: String): Review? {
        return try {
            val status = port?.status(hash)?.takeIf { it.stopped } ?: return null
            val source = LocalCrossSeedComparison.Source.capture(hash, status) ?: return null
            val definition = port.metainfo(hash) ?: return null
            val preview = TorrentMetainfoReader.preview(definition)
            if (preview.infoHashV1 != hash || preview.files.isNotEmpty() ||
                preview.sizeBytes !in 1L..LocalPinnedPayloadRead.MAX_BYTES) return null
            Review(hash, source, preview.name, preview.sizeBytes, preview.pieceLength.toInt(),
                TorrentMetainfoReader.v1PieceHashes(definition)).takeIf { it.current(port) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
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
                val fd = parcel.fileDescriptor
                val stat = Os.fstat(fd)
                val pinned = LocalPinnedReadIdentity.from(stat)
                if (!pinned.matches(stat) || pinned.size != review.length) return Result.UNAVAILABLE
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var offset = 0L
                while (offset < review.length) {
                    if (cancelled()) return Result.CANCELLED
                    val limit = minOf(buffer.size.toLong(), review.length - offset).toInt()
                    val count = Os.pread(fd, buffer, 0, limit, offset)
                    if (count !in 1..limit) return Result.UNAVAILABLE
                    digest.update(buffer, 0, count)
                    offset += count
                }
                val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val verification = LocalCrossSeedComparison.verifyPieceStream(input, review.length, review.pieceLength,
                    review.pieceHashes, sha256, cancelled)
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
}

@Composable
internal fun LocalRenamedFileReview(infoHash: String,
    engine: () -> LocalDetailsPort? = { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }
) = key(infoHash) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentEngine by rememberUpdatedState(engine)
    var review by remember { mutableStateOf<LocalRenamedFileCheck.Review?>(null) }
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
                    LocalRenamedFileCheck.check(context.contentResolver, uri, selected, { currentEngine() }) {
                        !operation.isActive
                    }.message
                }
            } finally {
                checking = null
                busy = false
            }
        }
    }
    OutlinedButton(onClick = {
        busy = true
        message = null
        scope.launch {
            review = withContext(Dispatchers.IO) { LocalRenamedFileCheck.capture(currentEngine(), infoHash) }
            if (review == null) {
                message = "File checks are available for stopped single-file v1 transfers with known metadata."
                busy = false
            } else try {
                picker.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                review = null
                message = "No file picker is available."
                busy = false
            }
        }
    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Check a renamed file…") }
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
