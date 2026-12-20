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

    @Synchronized fun copy(context: Context, source: LocalWebDavDelivery.Source, place: WebDavDelivery.ReviewedPlace,
             record: LocalWebDavReceiptJournal.Pending, checkpoint: (Long) -> Unit = {}, current: () -> Boolean): Copy? {
        val journal = LocalWebDavReceiptJournal(context)
        fun authorized() = current() && source.size == record.size && LocalWebDavDelivery.matches(source) &&
            record in journal.verified(source.scope, place.place.scope) && current()
        if (!authorized()) return null
        val id = sha256("retrieve-v1:${record.place}:${record.source}:${record.id}:${record.digest}".toByteArray()).take(32)
        val stage = File(context.cacheDir, "dav-$id.part")
        val prior = OwnedMediaStorePublicationJournal.readEvidence(context, id)
        if (prior != null) {
            if (prior.expectedSize != record.size || prior.expectedSha256 != record.digest) return null
            val result = OwnedMediaStorePublicationJournal.assess(context, id) { !current() }
            if (result.verdict != OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED || !authorized()) return null
            stage.delete()
            return Copy(prior.requestedName, android.net.Uri.parse(requireNotNull(prior.rowUri)), true)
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
