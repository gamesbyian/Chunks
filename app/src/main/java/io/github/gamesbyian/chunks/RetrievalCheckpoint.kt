package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.storage.IndependentReadbackWitness
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption

/** A Downloads retrieval, including its private cache and exact publication receipt. */
internal class RetrievalCheckpoint private constructor(
    private val owner: Any, val file: File, private val id: String,
    private val record: LocalWebDavReceiptJournal.Pending,
    private val requestedName: String,
    private val valid: () -> Boolean
) {
    class Review internal constructor(
        internal val checkpoint: RetrievalCheckpoint,
        internal val physical: LocalPinnedReadIdentity,
        internal val digest: String
    ) {
        val size get() = physical.size
    }

    private fun namedMatches(physical: LocalPinnedReadIdentity): Boolean = try {
        val named = Os.lstat(file.path)
        named.st_nlink == 1L && physical.matches(named)
    } catch (failure: ErrnoException) {
        if (failure.errno == OsConstants.ENOENT) false else throw failure
    }

    fun authorized(current: () -> Boolean): Boolean = current() && valid() && current()

    private fun read(current: () -> Boolean): Review? {
        if (!authorized(current)) return null
        val descriptor = try {
            Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        } catch (failure: ErrnoException) {
            if (failure.errno == OsConstants.ENOENT || failure.errno == OsConstants.ELOOP) return null
            throw failure
        }
        try {
            val stat = Os.fstat(descriptor)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L ||
                stat.st_uid != android.os.Process.myUid() || stat.st_size !in 0L..MAX_DAV_STREAM_BYTES) return null
            val physical = LocalPinnedReadIdentity.from(stat)
            // Android's FileInputStream borrows the descriptor opened above.
            val digest = FileInputStream(descriptor).use {
                IndependentReadbackWitness.sha256OfExactStream(it, physical.size) { !current() }
            } ?: return null
            if (!namedMatches(physical) || !current()) return null
            return Review(this, physical, digest)
        } finally {
            Os.close(descriptor)
        }
    }

    /** A descriptor-pinned preview can run beside retrieval. The path must still hold the sampled object. */
    fun review(current: () -> Boolean): Review? =
        read(current)?.takeIf { valid() && namedMatches(it.physical) && current() }
    fun discard(expected: Review, current: () -> Boolean): Boolean = synchronized(owner) {
        if (expected.checkpoint !== this) return@synchronized false
        val fresh = read(current) ?: return@synchronized false
        if (expected.physical != fresh.physical || expected.digest != fresh.digest ||
            !current() || !valid() || !namedMatches(fresh.physical) || !current()) return@synchronized false
        file.delete() && !file.exists()
    }

    sealed interface Publication {
        data object Missing : Publication
        data object Unconfirmed : Publication
        data class Recovered(val name: String, val uri: Uri) : Publication
    }

    /** A recorded publication can only be recovered, even if its current bytes cannot be verified. */
    fun recoverPublication(
        context: Context, current: () -> Boolean, duringRead: () -> Boolean = current
    ): Publication {
        val assessment = OwnedMediaStorePublicationJournal.assessExpected(context, id, record.size, record.digest) { !duringRead() }
        if (assessment.phase == null) {
            val path = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$id.log")
            return if (duringRead() && Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) Publication.Missing
                else Publication.Unconfirmed
        }
        if (record.size > MAX_DAV_UPLOAD_BYTES) file.delete()
        val receipt = assessment.publishedEvidence ?: return Publication.Unconfirmed
        val uri = receipt.rowUri ?: return Publication.Unconfirmed
        if (!authorized(current)) return Publication.Unconfirmed
        file.delete()
        return Publication.Recovered(receipt.requestedName, Uri.parse(uri))
    }

    fun publish(context: Context, input: InputStream, active: () -> Boolean) =
        OwnedMediaStoreDocumentPublication.publishVerified(context, requestedName, "application/octet-stream", input,
            record.size, record.digest, exactOperationId = id, cancelled = { !active() },
            maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)

    companion object {
        fun davId(record: LocalWebDavReceiptJournal.Pending) =
            sha256("retrieve-v1:${record.place}:${record.source}:${record.id}:${record.digest}".toByteArray()).take(32)
        fun sftpId(record: LocalWebDavReceiptJournal.Pending, uid: Int) =
            sha256("sftp-get-v1:${record.place}:${record.source}:${record.id}:$uid:${record.digest}".encodeToByteArray()).take(32)

        fun dav(context: Context, source: LocalWebDavDelivery.Source, destination: WebDavDelivery.ReviewedPlace,
                record: LocalWebDavReceiptJournal.Pending): RetrievalCheckpoint {
            val id = davId(record)
            return RetrievalCheckpoint(WebDavRetrieval, File(context.cacheDir, "dav-$id.part"), id, record, "WebDAV.bin") {
                source.size == record.size && LocalWebDavDelivery.matches(source) &&
                    record in LocalWebDavReceiptJournal(context).verified(source.scope, destination.place.scope)
            }
        }

        fun sftp(context: Context, review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending): RetrievalCheckpoint? {
            val uid = LocalSftpDelivery.owner(record) ?: return null
            val id = sftpId(record, uid)
            return RetrievalCheckpoint(SftpRetrieval, File(context.cacheDir, "sftp-$id.part"), id, record, "SFTP.bin") {
                LocalWebDavDelivery.matches(review.source) && record in LocalSftpDelivery.history(context, review)
            }
        }
    }
}
