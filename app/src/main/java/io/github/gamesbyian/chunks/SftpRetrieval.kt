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
        val id = RetrievalCheckpoint.sftpId(record, owner)
        val stage = File(context.cacheDir, "sftp-$id.part")
        val prior = OwnedMediaStorePublicationJournal.readEvidence(context, id)
        if (prior != null) {
            // An earlier publication attempt is only ever checked, so its staged file has no further use.
            stage.delete()
            if (prior.expectedSize != record.size || prior.expectedSha256 != record.digest) return null
            val result = OwnedMediaStorePublicationJournal.assess(context, id) { !active() }
            if (result.verdict != OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED || !authorized()) return null
            return Copy(prior.requestedName, android.net.Uri.parse(requireNotNull(prior.rowUri)), 0, true)
        }
        // Room for this file and for the copy published from it.
        val resumedAt = receive(review, record, password, owner, stage, progress, record.size, current, ::active) ?: return null
        if (!authorized()) return null
        val result = try {
            stage.inputStream().use {
                OwnedMediaStoreDocumentPublication.publishVerified(context, "SFTP.bin",
                    "application/octet-stream", it, record.size, record.digest, exactOperationId = id,
                    cancelled = { !current() }, maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
            }
        } finally { stage.delete() }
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
        receive(review, record, password, owner, stage, progress, 0, current, ::active) ?: return refused
        return try {
            if (!authorized()) refused
            else LocalWebDavDelivery.publishVerifiedRelay(journal, source, to, stage, record.digest, current, ::authorized)
        } finally { stage.delete() }
    }

    // Serialized by LocalSftpDelivery.deliver, which sends the verified private file and then deletes it.
    // Keep this checkpoint separate from Downloads and WebDAV.
    fun siblingFile(context: Context, from: LocalSftpDelivery.FromSftp, password: String,
                     place: String, current: () -> Boolean): File? {
        val record = from.receipt
        val owner = LocalSftpDelivery.owner(record) ?: return null
        fun active() = current() && LocalWebDavDelivery.matches(from.source) && current()
        fun authorized() = active() && record in LocalSftpDelivery.history(context, from.review) && active()
        if (!authorized()) return null
        val id = sha256("sftp-sibling-v1:${record.place}:${record.source}:${record.id}:$owner:${record.digest}:$place"
            .encodeToByteArray())
        val stage = File(context.cacheDir, "sftp-$id.part")
        receive(from.review, record, password, owner, stage, {}, 0, current, ::active) ?: return null
        return stage.takeIf { authorized() }
    }

    fun inspect(context: Context, review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending,
                password: String, current: () -> Boolean): ByteArray? {
        fun saved() = current() && LocalWebDavDelivery.matches(review.source) &&
            record in LocalSftpDelivery.history(context, review) && current()
        if (record.size > MAX_DAV_UPLOAD_BYTES || !saved()) return null
        val owner = LocalSftpDelivery.owner(record) ?: return null
        if (LocalWebDavDelivery.localDigest(review.source, current) != record.digest || !saved()) return null
        val bytes = ByteArray(record.size.toInt())
        var received = 0
        review.destination.forOwner(owner).retrieve(password, record.id, record.size, 0, current) { offset, block, count ->
            check(current() && offset == received.toLong())
            block.copyInto(bytes, received, 0, count)
            received += count
        }
        return bytes.takeIf { received == it.size && sha256(it) == record.digest && saved() }
    }

    /**
     * Fills [stage] in private cache and returns where it resumed. An interrupted read stays there and the next
     * attempt asks only for the rest. Nothing is used until the complete file matches the receipt's digest, and a
     * stage that cannot match is removed. [spare] is the room still needed once the file is complete.
     */
    private fun receive(review: LocalSftpDelivery.Review, record: LocalWebDavReceiptJournal.Pending, password: String,
                        owner: Int, stage: File, progress: (Long) -> Unit, spare: Long, permitted: () -> Boolean,
                        active: () -> Boolean): Long? {
        val source = review.source
        if (record.size != source.size || LocalWebDavDelivery.localDigest(source, active) != record.digest || !active()) return null
        if (java.nio.file.Files.isSymbolicLink(stage.toPath())) return null
        if (stage.length() > record.size) stage.delete()
        if (stage.parentFile?.let { it.usableSpace > record.size - stage.length() + spare } != true) return null
        val large = record.size > MAX_DAV_UPLOAD_BYTES
        val allowed = if (large) LocalWebDavDelivery.periodically(permitted, active) else active
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val resumedAt = try {
            RandomAccessFile(stage, "rw").use { cache ->
                val prefix = cache.length()
                val block = ByteArray(64 * 1024)
                while (cache.filePointer < prefix) {
                    if (!allowed()) return null
                    val count = cache.read(block, 0, minOf(block.size.toLong(), prefix - cache.filePointer).toInt())
                    if (count <= 0) return null
                    digest.update(block, 0, count)
                }
                var synced = prefix
                review.destination.forOwner(owner).retrieve(password, record.id, record.size, prefix, allowed) { offset, data, length ->
                    check(cache.filePointer == offset && allowed())
                    cache.write(data, 0, length)
                    digest.update(data, 0, length)
                    if (!large || cache.filePointer - synced >= MAX_DAV_UPLOAD_BYTES) {
                        cache.fd.sync()
                        synced = cache.filePointer
                    }
                    progress(cache.filePointer)
                }
                cache.fd.sync()
                if (cache.length() != record.size || !active()) return null
                prefix
            }
        } catch (failure: java.io.IOException) {
            // A partial that filled the device goes; one cut off by the network stays for the next attempt.
            if (stage.parentFile?.let { it.usableSpace < WebDavRetrieval.MIN_FREE_AFTER_FAILURE } == true) stage.delete()
            throw failure
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != record.digest) {
            stage.delete()
            return null
        }
        return resumedAt.takeIf { active() }
    }
}
