package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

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
        val id = RetrievalCheckpoint.sftpId(record, owner)
        val stage = File(context.cacheDir, "sftp-$id.part")
        val prior = OwnedMediaStorePublicationJournal.readEvidence(context, id)
        if (prior != null) {
            // A large staged copy cannot be published again, even when the earlier attempt was not confirmed.
            if (record.size > MAX_DAV_UPLOAD_BYTES) stage.delete()
            if (prior.expectedSize != record.size || prior.expectedSha256 != record.digest) return null
            val result = OwnedMediaStorePublicationJournal.assess(context, id) { !active() }
            if (result.verdict != OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED || !authorized()) return null
            stage.delete()
            return Copy(prior.requestedName, android.net.Uri.parse(requireNotNull(prior.rowUri)), 0, true)
        }
        val resumedAt = receive(review, record, password, owner, stage, progress, current) ?: return null
        if (!authorized()) return null
        val live = LocalWebDavDelivery.whileUnchanged(source, current)
        val large = record.size > MAX_DAV_UPLOAD_BYTES
        val result = try {
            stage.inputStream().use {
                OwnedMediaStoreDocumentPublication.publishVerified(context, "SFTP.bin",
                    "application/octet-stream", it, record.size, record.digest,
                    exactOperationId = id, cancelled = { !live() },
                    maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
            }
        } finally { if (large) stage.delete() }
        stage.delete()
        return Copy(result.publishedName, result.uri, resumedAt, false)
    }

    /** Fresh authorization covers one immutable SFTP roster. Reopen with both sign-ins to continue. */
    fun relayFolder(context: Context, rows: List<LocalSftpDelivery.Member>, password: String,
                    to: io.github.gamesbyian.chunks.storage.WebDavDelivery.ReviewedPlace,
                    current: () -> Boolean): String {
        val reviews = rows.map { it.review }
        fun sameRoster() = current() && LocalSftpDelivery.folder(context, reviews) == rows && current()
        require(password.length in 1..512 && rows.size in 2..32 && rows.all { it.verified != null } &&
            to.place.relayDestination() && sameRoster())
        val target = DeliveryFolderCheck(LocalWebDavReceiptJournal(context), to.place.scope)
        val planned = target.plan(reviews.map { DeliveryFolderCheck.Member(it.source.scope, it.source.size) })
        val results = mutableListOf<String>()
        fun summary(reason: String) = "${results.size} of ${rows.size} verified at the destination. $reason" +
            results.joinToString("") { "\n$it" }
        for ((index, member) in rows.withIndex()) {
            val prior = planned[index]
            val source = member.review.source
            val proof = requireNotNull(member.verified)
            fun active() = current() && LocalWebDavDelivery.matches(source) && current()
            if (!sameRoster() || !target.unchanged(listOf(prior)) || !active())
                return summary("Review changed. Check receipts before continuing.")
            if (!prior.missing) {
                val existing = prior.receipt
                if (existing == null || existing.digest != proof.digest ||
                    !to.owner.verify(to, existing.name, existing.size, existing.digest, existing.etag, current = ::active) ||
                    !target.unchanged(listOf(prior)) || !active())
                    return summary("Review pending or conflicting destination receipts before continuing.")
                results += "${source.memberPath} → ${existing.name} · already present"
                continue
            }
            when (val outcome = relay(context, member.review, proof, password, to, current = ::active)) {
                is LocalWebDavDelivery.Outcome.Verified -> results += "${source.memberPath} → ${outcome.name}"
                is LocalWebDavDelivery.Outcome.Held ->
                    return summary("Check ${outcome.name} at the destination before continuing. Do not resend.")
                else -> return summary("Copy stopped. Review both folders and sign-ins.")
            }
        }
        return summary("No files replaced.")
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
        receive(review, record, password, owner, stage, progress, current) ?: return refused
        if (record.size > MAX_DAV_UPLOAD_BYTES)
            return LocalWebDavDelivery.publishStaged(journal, source, to, stage, record.digest, current, ::authorized)
        if (!authorized()) return refused
        val bytes = stage.readBytes()
        stage.delete()
        return LocalWebDavDelivery.publishVerifiedRelay(journal, source, to, bytes, record.digest, ::authorized)
    }

    // Serialized by LocalSftpDelivery.deliver. Keep this checkpoint separate from Downloads and WebDAV.
    fun <T : Any> withSibling(context: Context, from: LocalSftpDelivery.FromSftp, password: String, place: String,
                              current: () -> Boolean, use: (SftpDelivery.Content) -> T?): T? {
        val record = from.receipt
        val owner = LocalSftpDelivery.owner(record) ?: return null
        fun active() = current() && LocalWebDavDelivery.matches(from.source) && current()
        fun authorized() = active() && record in LocalSftpDelivery.history(context, from.review) && active()
        if (!authorized()) return null
        val id = sha256("sftp-sibling-v1:${record.place}:${record.source}:${record.id}:$owner:${record.digest}:$place"
            .encodeToByteArray())
        val stage = File(context.cacheDir, "sftp-$id.part")
        receive(from.review, record, password, owner, stage, {}, current) ?: return null
        if (!authorized()) return null
        return try { SftpFileContent(stage).use { use(it) } } finally { stage.delete() }
    }

    fun inspect(context: Context, review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending,
                password: String, current: () -> Boolean): ByteArray? {
        fun saved() = current() && LocalWebDavDelivery.matches(review.source) &&
            record in LocalSftpDelivery.history(context, review) && current()
        if (record.size > MAX_DAV_UPLOAD_BYTES || !saved()) return null
        val owner = LocalSftpDelivery.owner(record) ?: return null
        val local = LocalWebDavDelivery.read(review.source, current) ?: return null
        if (local.sha256 != record.digest || local.captured.size.toLong() != record.size || !saved()) return null
        val bytes = ByteArray(local.captured.size)
        var received = 0
        review.destination.forOwner(owner).retrieve(password, record.id, SftpDelivery.Content.of(local.captured),
            0, current) { offset, block, count ->
            check(current() && offset == received.toLong())
            block.copyInto(bytes, received, 0, count)
            received += count
        }
        return bytes.takeIf { received == it.size && saved() }
    }

    /**
     * Leaves the complete verified copy in [stage] and returns where an earlier read was continued. Every kept and
     * every received block is compared with this device's verified file, so only the server's matching bytes stay.
     */
    private fun receive(review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending, password: String,
                        owner: Int, stage: File, progress: (Long) -> Unit, current: () -> Boolean): Long? {
        val source = review.source
        val large = record.size > MAX_DAV_UPLOAD_BYTES
        if (java.nio.file.Files.isSymbolicLink(stage.toPath())) return null
        // Room for the rest of this file and for the copy made from it.
        if (large && stage.parentFile?.let { it.usableSpace > record.size - stage.length() + record.size } != true) return null
        val active = LocalWebDavDelivery.whileUnchanged(source, current)
        val resumedAt = LocalWebDavDelivery.withContent(source, current) { content, digest ->
            if (digest != record.digest || content.size() != record.size || !active()) null
            else try {
                RandomAccessFile(stage, "rw").use { cache -> fill(cache, content, review.destination.forOwner(owner), record, password, large, progress, active) }
            } catch (failure: IOException) {
                // A partial that filled the device goes. One cut off by the network stays for the next attempt.
                if (large && stage.parentFile?.let { it.usableSpace < MIN_FREE_AFTER_FAILURE } == true) stage.delete()
                throw failure
            }
        } ?: return null
        val hash = MessageDigest.getInstance("SHA-256")
        stage.inputStream().use { input ->
            val block = ByteArray(64 * 1024)
            while (true) {
                if (!current()) return null
                val count = input.read(block)
                if (count < 0) break
                hash.update(block, 0, count)
            }
        }
        if (hash.digest().toHexString() != record.digest) {
            if (large) stage.delete()
            return null
        }
        return resumedAt.takeIf { active() }
    }

    private fun fill(cache: RandomAccessFile, content: SftpDelivery.Content, from: SftpDelivery,
                     record: LocalWebDavReceiptJournal.Pending, password: String, large: Boolean,
                     progress: (Long) -> Unit, active: () -> Boolean): Long? {
        var prefix = cache.length()
        if (prefix > record.size || !samePrefix(cache, content, prefix, active)) {
            if (!large || !active()) return null
            // Kept bytes that differ can never verify. Start again rather than ask for a discard.
            cache.setLength(0)
            prefix = 0
        }
        cache.seek(prefix)
        var synced = prefix
        from.retrieve(password, record.id, content, prefix, active) { offset, data, length ->
            check(cache.filePointer == offset && active())
            cache.write(data, 0, length)
            if (!large || cache.filePointer - synced >= SYNC_STEP) {
                cache.fd.sync()
                synced = cache.filePointer
            }
            progress(cache.filePointer)
        }
        cache.fd.sync()
        return prefix.takeIf { cache.length() == record.size && active() }
    }

    private fun samePrefix(cache: RandomAccessFile, content: SftpDelivery.Content, length: Long, active: () -> Boolean): Boolean {
        val kept = ByteArray(64 * 1024)
        val expected = ByteArray(kept.size)
        cache.seek(0)
        var at = 0L
        while (at < length) {
            if (!active()) return false
            val count = minOf(length - at, kept.size.toLong()).toInt()
            cache.readFully(kept, 0, count)
            content.read(at, expected, count)
            for (index in 0 until count) if (kept[index] != expected[index]) return false
            at += count
        }
        return true
    }

    private const val SYNC_STEP = 8L * 1024 * 1024
    private const val MIN_FREE_AFTER_FAILURE = 256L * 1024 * 1024
}

/** A complete private file as re-readable content. */
internal class SftpFileContent(file: File) : SftpDelivery.Content, java.io.Closeable {
    private val input = RandomAccessFile(file, "r")
    private val length = input.length()
    override fun size() = length
    override fun read(offset: Long, into: ByteArray, length: Int) {
        input.seek(offset)
        input.readFully(into, 0, length)
    }
    override fun close() = input.close()
}

/** One pass over re-readable content. */
internal class SftpContentStream(private val content: SftpDelivery.Content) : InputStream() {
    private var at = 0L
    override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val count = minOf(length.toLong(), content.size() - at).toInt()
        if (count <= 0) return -1
        if (offset == 0) content.read(at, into, count)
        else ByteArray(count).let { content.read(at, it, count); it.copyInto(into, offset) }
        at += count
        return count
    }
}
