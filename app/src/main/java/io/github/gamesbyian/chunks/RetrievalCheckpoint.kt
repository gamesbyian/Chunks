package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.sha256
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Only the private Downloads read cache. Never resolves a path from a remote filename or caller input. */
internal class RetrievalCheckpoint private constructor(
    private val owner: Any, private val file: File, private val valid: () -> Boolean
) {
    class Review internal constructor(internal val checkpoint: RetrievalCheckpoint, val size: Long,
                                      internal val device: Long, internal val inode: Long,
                                      internal val modified: Long, internal val digest: String)

    private fun read(current: () -> Boolean): Review? {
        if (!current() || !valid() || !current() || !file.exists()) return null
        val st = Os.lstat(file.path)
        if (!OsConstants.S_ISREG(st.st_mode) || st.st_nlink != 1L ||
            st.st_uid != android.os.Process.myUid() || st.st_size !in 0L..MAX_DAV_STREAM_BYTES) return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var length = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (!current()) return null
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                length += count
            }
        }
        if (length != st.st_size || !current()) return null
        return Review(this, st.st_size, st.st_dev, st.st_ino, st.st_mtime,
            digest.digest().joinToString("") { "%02x".format(it) })
    }

    fun review(current: () -> Boolean) = synchronized(owner) { read(current) }
    fun discard(expected: Review, current: () -> Boolean): Boolean = synchronized(owner) {
        if (expected.checkpoint !== this) return@synchronized false
        val fresh = read(current) ?: return@synchronized false
        if (expected.size != fresh.size || expected.inode != fresh.inode || expected.device != fresh.device ||
            expected.modified != fresh.modified || expected.digest != fresh.digest || !current() || !valid() || !current()) return@synchronized false
        file.delete() && !file.exists()
    }

    sealed interface Publication {
        data object Missing : Publication
        data object Unconfirmed : Publication
        data class Recovered(val name: String, val uri: Uri) : Publication
    }

    companion object {
        /** A recorded publication can only be recovered, even if its current bytes cannot be verified. */
        fun recoverPublication(
            context: Context, id: String, stage: File, size: Long, digest: String,
            active: () -> Boolean, authorized: () -> Boolean
        ): Publication {
            val assessment = OwnedMediaStorePublicationJournal.assessExpected(context, id, size, digest) { !active() }
            if (assessment.phase == null) {
                val path = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$id.log")
                return if (active() && Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) Publication.Missing
                    else Publication.Unconfirmed
            }
            if (size > MAX_DAV_UPLOAD_BYTES) stage.delete()
            val receipt = assessment.publishedEvidence ?: return Publication.Unconfirmed
            val uri = receipt.rowUri ?: return Publication.Unconfirmed
            if (!authorized()) return Publication.Unconfirmed
            stage.delete()
            return Publication.Recovered(receipt.requestedName, Uri.parse(uri))
        }

        fun davId(record: LocalWebDavReceiptJournal.Pending) =
            sha256("retrieve-v1:${record.place}:${record.source}:${record.id}:${record.digest}".toByteArray()).take(32)
        fun sftpId(record: LocalWebDavReceiptJournal.Pending, uid: Int) =
            sha256("sftp-get-v1:${record.place}:${record.source}:${record.id}:$uid:${record.digest}".encodeToByteArray()).take(32)

        fun dav(context: Context, source: LocalWebDavDelivery.Source, destination: WebDavDelivery.ReviewedPlace,
                record: LocalWebDavReceiptJournal.Pending) =
            RetrievalCheckpoint(WebDavRetrieval, File(context.cacheDir, "dav-${davId(record)}.part")) {
                LocalWebDavDelivery.matches(source) &&
                    record in LocalWebDavReceiptJournal(context).verified(source.scope, destination.place.scope)
            }

        fun sftp(context: Context, review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending): RetrievalCheckpoint? {
            val uid = LocalSftpDelivery.owner(record) ?: return null
            return RetrievalCheckpoint(SftpRetrieval, File(context.cacheDir, "sftp-${sftpId(record, uid)}.part")) {
                LocalWebDavDelivery.matches(review.source) && record in LocalSftpDelivery.history(context, review)
            }
        }
    }
}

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
                        removed -> "Private checkpoint discarded."
                        remove -> "Could not confirm removal. Check the cache again."
                        found == null -> "No private Downloads checkpoint confirmed."
                        else -> ""
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { review = null; message = "Could not confirm this checkpoint." }
            finally { busy = false }
        }
    }
    OutlinedButton({ run(false) }, enabled = enabled && !busy) { Text("Check Downloads cache for ${record.name}") }
    if (expected != null) {
        Text("${expected.size} bytes in private cache, including any resume metadata. Discarding loses this checkpoint. " +
            "Local, published and remote files and receipts stay unchanged. A new read may need the entire file.")
        OutlinedButton({ run(true) }, enabled = enabled && !busy) { Text("Discard only this private checkpoint") }
    }
    if (message.isNotEmpty()) Text(message)
}
