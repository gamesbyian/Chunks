package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.sha256

/** One Downloads publication per exact saved WebDAV delivery. A prior attempt is read-only. */
internal object WebDavRetrieval {
    data class Copy(val name: String, val uri: android.net.Uri, val recovered: Boolean)

    fun copy(context: Context, source: LocalWebDavDelivery.Source, place: WebDavDelivery.ReviewedPlace,
             record: LocalWebDavReceiptJournal.Pending, current: () -> Boolean): Copy? {
        val journal = LocalWebDavReceiptJournal(context)
        fun authorized() = current() && source.size == record.size && LocalWebDavDelivery.matches(source) &&
            record in journal.verified(source.scope, place.place.scope) && current()
        if (!authorized()) return null
        val id = sha256("retrieve-v1:${record.place}:${record.source}:${record.id}:${record.digest}".toByteArray()).take(32)
        val prior = OwnedMediaStorePublicationJournal.readEvidence(context, id)
        if (prior != null) {
            if (prior.expectedSize != record.size || prior.expectedSha256 != record.digest) return null
            val result = OwnedMediaStorePublicationJournal.assess(context, id) { !current() }
            if (result.verdict != OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED || !authorized()) return null
            return Copy(prior.requestedName, android.net.Uri.parse(requireNotNull(prior.rowUri)), true)
        }
        val bytes = place.owner.retrieve(place, record.name, record.size, record.digest, record.etag, current)
            ?: return null
        if (!authorized()) return null
        // Never infer a file type or a local path from a remote name. The exclusive durable intent
        // also rejects concurrent attempts and damaged journals unreadable above.
        val receipt = OwnedMediaStoreDocumentPublication.publishVerified(context, "WebDAV.bin",
            "application/octet-stream", bytes.inputStream(), record.size, record.digest,
            exactOperationId = id, cancelled = { !current() })
        return Copy(receipt.publishedName, receipt.uri, false)
    }
}
