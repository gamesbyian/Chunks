package io.github.gamesbyian.chunks

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.sha256

/** One Downloads publication per exact saved WebDAV delivery. A prior attempt is read-only. */
internal object WebDavRetrieval {
    data class Copy(val name: String, val uri: android.net.Uri, val recovered: Boolean, val priorBytes: Long = 0)

    private const val MIN_FREE_AFTER_FAILURE = 256L * 1024 * 1024

    @Synchronized fun copy(context: Context, source: LocalWebDavDelivery.Source, place: WebDavDelivery.ReviewedPlace,
             record: LocalWebDavReceiptJournal.Pending, checkpoint: (Long) -> Unit = {}, current: () -> Boolean): Copy? {
        val journal = LocalWebDavReceiptJournal(context)
        fun authorized() = current() && source.size == record.size && LocalWebDavDelivery.matches(source) &&
            record in journal.verified(source.scope, place.place.scope) && current()
        if (!authorized()) return null
        val id = RetrievalCheckpoint.davId(record)
        val stage = File(context.cacheDir, "dav-$id.part")
        val prior = OwnedMediaStorePublicationJournal.readEvidence(context, id)
        if (prior != null) {
            // A large staged copy cannot be published again, even when the earlier attempt was not confirmed.
            if (record.size > MAX_DAV_UPLOAD_BYTES) stage.delete()
            if (prior.expectedSize != record.size || prior.expectedSha256 != record.digest) return null
            val result = OwnedMediaStorePublicationJournal.assess(context, id) { !current() }
            if (result.verdict != OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED || !authorized()) return null
            stage.delete()
            return Copy(prior.requestedName, android.net.Uri.parse(requireNotNull(prior.rowUri)), true)
        }
        if (record.size > MAX_DAV_UPLOAD_BYTES) {
            if (!download(context, source, place, record, stage, checkpoint, current) || !authorized()) return null
            try {
                val receipt = stage.inputStream().use {
                    OwnedMediaStoreDocumentPublication.publishVerified(context, "WebDAV.bin",
                        "application/octet-stream", it, record.size, record.digest, exactOperationId = id,
                        cancelled = { !current() }, maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
                }
                return Copy(receipt.publishedName, receipt.uri, false)
            } finally { stage.delete() }
        }
        val (bytes, priorBytes) = receive(context, source, place, record, stage, checkpoint, current) ?: return null
        if (!authorized()) return null
        // Never infer a file type or a local path from a remote name. The exclusive durable intent
        // also rejects concurrent attempts and damaged journals unreadable above.
        val receipt = OwnedMediaStoreDocumentPublication.publishVerified(context, "WebDAV.bin",
            "application/octet-stream", bytes.inputStream(), record.size, record.digest,
            exactOperationId = id, cancelled = { !current() })
        stage.delete()
        return Copy(receipt.publishedName, receipt.uri, false, priorBytes)
    }

    /**
     * A file too large to hold: the whole object goes to [stage] in private cache. An interrupted read stays there and
     * the next attempt asks only for the rest; nothing is used until the complete file matches its digest, and a
     * stage that cannot match is removed.
     */
    @Synchronized internal fun download(context: Context, source: LocalWebDavDelivery.Source, place: WebDavDelivery.ReviewedPlace,
        record: LocalWebDavReceiptJournal.Pending, stage: File, checkpoint: (Long) -> Unit,
        current: () -> Boolean): Boolean {
        if (java.nio.file.Files.isSymbolicLink(stage.toPath())) return false
        if (stage.length() >= record.size) stage.delete()
        // Room for the rest of this file and for the copy published from it.
        if (stage.parentFile?.let { it.usableSpace > record.size - stage.length() + record.size } != true) return false
        if (LocalWebDavDelivery.localDigest(source, current) != record.digest) return false
        fun saved() = current() && LocalWebDavDelivery.matches(source) &&
            record in LocalWebDavReceiptJournal(context).verified(source.scope, place.place.scope) && current()
        if (!saved()) return false
        // The receipt check is not repeated for every block; [current] is.
        val result = try {
            place.owner.download(place, record.name, record.size, record.digest, record.etag, stage, checkpoint, current)
        } catch (failure: java.io.IOException) {
            // A partial that filled the device goes; one cut off by the network stays for the next attempt.
            if (stage.parentFile?.let { it.usableSpace < MIN_FREE_AFTER_FAILURE } == true) stage.delete()
            throw failure
        }
        // A changed or wrong object leaves nothing worth continuing. A lost connection or a sign-in problem does.
        if (result != WebDavDelivery.Readback.MATCH && result != WebDavDelivery.Readback.UNKNOWN &&
            result != WebDavDelivery.Readback.DENIED) stage.delete()
        if (result != WebDavDelivery.Readback.MATCH) return false
        return saved().also { if (!it) stage.delete() }
    }

    /** Private prefix per reviewed source and relay destination. Only a fresh full digest can authorize PUT. */
    @Synchronized internal fun relayBytes(context: Context, source: LocalWebDavDelivery.Source,
        place: WebDavDelivery.ReviewedPlace, record: LocalWebDavReceiptJournal.Pending, target: String,
        checkpoint: (Long) -> Unit, current: () -> Boolean): ByteArray? {
        val key = "relay-v1:$target:${record.place}:${record.source}:${record.id}:${record.digest}"
        val stage = File(context.cacheDir, "dav-${sha256(key.toByteArray())}.part")
        val (bytes, _) = receive(context, source, place, record, stage, checkpoint, current) ?: return null
        stage.delete()
        return bytes.takeIf { current() }
    }

    /** [relayBytes] for any size. A file too large to hold is read from its verified private copy, then removed. */
    @Synchronized internal fun <T : Any> withRelay(context: Context, source: LocalWebDavDelivery.Source,
        place: WebDavDelivery.ReviewedPlace, record: LocalWebDavReceiptJournal.Pending, target: String,
        current: () -> Boolean, use: (io.github.gamesbyian.chunks.storage.SftpDelivery.Content) -> T?): T? {
        if (record.size <= MAX_DAV_UPLOAD_BYTES)
            return relayBytes(context, source, place, record, target, {}, current)
                ?.let { use(io.github.gamesbyian.chunks.storage.SftpDelivery.Content.of(it)) }
        val stage = File(context.cacheDir,
            "dav-${sha256("relay-v1:$target:${record.place}:${record.source}:${record.id}:${record.digest}".toByteArray())}.part")
        if (!download(context, source, place, record, stage, {}, current)) return null
        return try { SftpFileContent(stage).use { use(it) } } finally { stage.delete() }
    }

    private fun receive(context: Context, source: LocalWebDavDelivery.Source, place: WebDavDelivery.ReviewedPlace,
        record: LocalWebDavReceiptJournal.Pending, stage: File, checkpoint: (Long) -> Unit,
        current: () -> Boolean): Pair<ByteArray, Long>? {
        val local = LocalWebDavDelivery.read(source, current) ?: return null
        if (local.sha256 != record.digest || local.captured.size.toLong() != record.size || !current()) return null
        if (java.nio.file.Files.isSymbolicLink(stage.toPath())) return null
        if (!LocalWebDavDelivery.matches(source) || record !in LocalWebDavReceiptJournal(context).verified(
                source.scope, place.place.scope) || !current()) return null
        val bytes = ByteArray(local.captured.size)
        val priorBytes = RandomAccessFile(stage, "rw").use { cache ->
            // Recovery after a lost PUT can leave the original receipt without a validator.
            // Keep the first GET's strong tag in the same file, before any reusable bytes.
            val tag = if (cache.length() == 0L) record.etag else {
                val saved = WebDavDelivery.strongEtag(cache.readUTF()) ?: return null
                if (record.etag != null && saved != record.etag) return null
                saved
            }
            var header = cache.filePointer
            val prefix = cache.length() - header
            if (prefix !in 0 until record.size) return null
            cache.readFully(bytes, 0, prefix.toInt())
            for (i in 0 until prefix.toInt()) if (bytes[i] != local.captured[i]) return null
            val ok = place.owner.resume(place, record.name, record.digest, tag, bytes, prefix.toInt(), { observed ->
                if (header == 0L) {
                    check(current())
                    cache.writeUTF(observed)
                    cache.fd.sync()
                    header = cache.filePointer
                }
            }, { end ->
                // Never keep the last block. A retry must still check the remote object and exact EOF.
                val start = cache.filePointer - header
                if (start < end && end < record.size) {
                    check(current())
                    for (i in start.toInt() until end.toInt()) check(bytes[i] == local.captured[i])
                    cache.write(bytes, start.toInt(), (end - start).toInt())
                    cache.fd.sync()
                    checkpoint(end)
                }
            }, current)
            if (!ok) return null
            prefix
        }
        return bytes to priorBytes
    }
}
