package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.io.RandomAccessFile

/** Only bytes received from the server enter the private checkpoint and Downloads. */
internal object SftpRetrieval {
    data class Copy(val name: String, val uri: android.net.Uri, val resumedAt: Long, val recovered: Boolean)

    fun copyFolder(context: Context, rows: List<LocalSftpDelivery.Member>, password: String,
                   completed: (Copy) -> Unit, current: () -> Boolean): Int {
        if (!current() || rows.any { it.verified == null } ||
            LocalSftpDelivery.folder(context, rows.map { it.review }) != rows) return 0
        var count = 0
        for ((review, record) in rows) {
            if (!current()) break
            val saved = copy(context, review, requireNotNull(record), password, current = current) ?: break
            if (!current()) break
            completed(saved)
            count++
        }
        return count
    }

    @Synchronized
    fun copy(context: Context, review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending,
             password: String, progress: (Long) -> Unit = {}, current: () -> Boolean): Copy? {
        val source = review.source
        fun active() = current() && LocalWebDavDelivery.matches(source) && current()
        fun authorized() = active() && record in LocalSftpDelivery.history(context, review) && active()
        if (!authorized()) return null
        val owner = LocalSftpDelivery.owner(record) ?: return null
        val id = sha256("sftp-get-v1:${record.place}:${record.source}:${record.id}:$owner:${record.digest}"
            .encodeToByteArray()).take(32)
        val stage = File(context.cacheDir, "sftp-$id.part")
        val prior = OwnedMediaStorePublicationJournal.readEvidence(context, id)
        if (prior != null) {
            if (prior.expectedSize != record.size || prior.expectedSha256 != record.digest) return null
            val result = OwnedMediaStorePublicationJournal.assess(context, id) { !active() }
            if (result.verdict != OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED || !authorized()) return null
            stage.delete()
            return Copy(prior.requestedName, android.net.Uri.parse(requireNotNull(prior.rowUri)), 0, true)
        }
        val (bytes, resumedAt) = receive(review, record, password, owner, stage, progress, ::active) ?: return null
        if (!authorized()) return null
        val result = OwnedMediaStoreDocumentPublication.publishVerified(context, "SFTP.bin",
            "application/octet-stream", bytes.inputStream(), record.size, record.digest,
            exactOperationId = id, cancelled = { !active() })
        stage.delete()
        return Copy(result.publishedName, result.uri, resumedAt, false)
    }

    @Synchronized
    fun relay(context: Context, review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending,
              password: String, to: io.github.gamesbyian.chunks.storage.WebDavDelivery.ReviewedPlace,
              progress: (Long) -> Unit = {}, current: () -> Boolean): LocalWebDavDelivery.Outcome {
        val source = review.source
        val journal = LocalWebDavReceiptJournal(context)
        val refused = LocalWebDavDelivery.Outcome.Refused("Check the SFTP receipt and destination history before continuing.")
        fun active() = current() && LocalWebDavDelivery.matches(source) && current()
        fun authorized() = active() && record in LocalSftpDelivery.history(context, review) && active()
        if (!to.place.relayDestination() || !authorized() || journal.findPending(source.scope, to.place.scope) != null ||
            journal.verified(source.scope, to.place.scope).isNotEmpty()) return refused
        val owner = LocalSftpDelivery.owner(record) ?: return refused
        val id = sha256("sftp-dav-v1:${record.place}:${record.source}:${record.id}:$owner:${record.digest}:${to.place.scope}"
            .encodeToByteArray())
        val stage = File(context.cacheDir, "sftp-$id.part")
        val (bytes, _) = receive(review, record, password, owner, stage, progress, ::active) ?: return refused
        if (!authorized()) return refused
        stage.delete()
        return LocalWebDavDelivery.publishVerifiedRelay(journal, source, to, bytes, record.digest, ::authorized)
    }

    // Serialized by LocalSftpDelivery.deliver. Keep this checkpoint separate from Downloads and WebDAV.
    fun siblingBytes(context: Context, from: LocalSftpDelivery.FromSftp, password: String,
                     place: String, current: () -> Boolean): ByteArray? {
        val record = from.receipt
        val owner = LocalSftpDelivery.owner(record) ?: return null
        fun active() = current() && LocalWebDavDelivery.matches(from.source) && current()
        fun authorized() = active() && record in LocalSftpDelivery.history(context, from.review) && active()
        if (!authorized()) return null
        val id = sha256("sftp-sibling-v1:${record.place}:${record.source}:${record.id}:$owner:${record.digest}:$place"
            .encodeToByteArray())
        val stage = File(context.cacheDir, "sftp-$id.part")
        val (bytes, _) = receive(from.review, record, password, owner, stage, {}, ::active) ?: return null
        if (!authorized() || sha256(bytes) != record.digest) return null
        stage.delete()
        return bytes
    }

    fun inspect(context: Context, review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending,
                password: String, current: () -> Boolean): ByteArray? {
        fun saved() = current() && record in LocalSftpDelivery.history(context, review) && current()
        if (!saved()) return null
        val owner = LocalSftpDelivery.owner(record) ?: return null
        val local = LocalWebDavDelivery.read(review.source, current) ?: return null
        if (local.sha256 != record.digest || local.captured.size.toLong() != record.size || !saved()) return null
        val bytes = ByteArray(local.captured.size)
        var received = 0
        review.destination.forOwner(owner).retrieve(password, record.id, local.captured, 0, current) { offset, block, count ->
            check(current() && offset == received)
            block.copyInto(bytes, offset, 0, count)
            received += count
        }
        return bytes.takeIf { received == it.size && saved() }
    }

    private fun receive(review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending, password: String,
                        owner: Int, stage: File, progress: (Long) -> Unit, active: () -> Boolean): Pair<ByteArray, Long>? {
        val source = review.source
        val payload = LocalWebDavDelivery.read(source, active) ?: return null
        if (payload.sha256 != record.digest || payload.captured.size.toLong() != record.size || !active()) return null
        if (java.nio.file.Files.isSymbolicLink(stage.toPath())) return null
        val bytes = ByteArray(payload.captured.size)
        val resumedAt = RandomAccessFile(stage, "rw").use { cache ->
            val prefix = cache.length()
            if (prefix !in 0..record.size) return null
            cache.readFully(bytes, 0, prefix.toInt())
            for (index in 0 until prefix.toInt()) if (bytes[index] != payload.captured[index]) return null
            review.destination.forOwner(owner).retrieve(password, record.id, payload.captured, prefix.toInt(), active) {
                offset, data, length ->
                check(cache.filePointer == offset.toLong() && active())
                cache.write(data, 0, length)
                cache.fd.sync()
                progress(cache.filePointer)
            }
            if (cache.length() != record.size || !active()) return null
            cache.seek(0)
            cache.readFully(bytes)
            prefix
        }
        if (sha256(bytes) != record.digest || !active()) return null
        return bytes to resumedAt
    }
}
