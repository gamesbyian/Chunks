package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.sha256
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path

/** One immutable Atom revision. The name can be recovered from the same selection after restart. */
internal class AtomDelivery private constructor(
    val revision: ReviewedRevision,
    val destination: WebDavDelivery.ReviewedPlace
) {
    val name get() = revision.name
    val url = destination.place.objectUri(name).toASCIIString()
    val count get() = revision.count

    /** A frozen selection and its canonical bytes, independent from the WebDAV destination or credentials. */
    class ReviewedRevision private constructor(
        private val store: PublicShareCollectionStore,
        private val snapshot: PublicShareCollectionStore.Snapshot,
        entries: List<PublicShareManifest>
    ) {
        class Payload(val bytes: ByteArray) {
            val digest = sha256(bytes)
            val name = "chunks-$digest.atom"
        }

        private val payload by lazy { Payload(PublicShareManifest.collectionBytes(entries, PublicShareExportFormat.ATOM)) }
        val count = entries.size
        val name get() = payload.name

        fun current() = store.current(snapshot)

        /** Reopen the exact source before using the bytes selected during review. */
        fun currentPayload(): Payload? = if (store.reviewStillCurrent(snapshot)) payload else null

        companion object {
            fun select(store: PublicShareCollectionStore, snapshot: PublicShareCollectionStore.Snapshot,
                       selected: Set<String>): ReviewedRevision? {
                if (selected.isEmpty() || selected.size > PublicShareManifest.MAX_ENTRIES) return null
                val entries = snapshot.entries.filter { it.shareId in selected }
                return if (entries.size == selected.size) ReviewedRevision(store, snapshot, entries) else null
            }
        }
    }

    enum class Result { MATCH, UNCONFIRMED, STALE }

    fun run(directory: Path, upload: Boolean, current: () -> Boolean): Result {
        fun active() = current() && revision.current()
        if (!active()) return Result.STALE
        val content = revision.currentPayload() ?: return Result.STALE
        if (!active()) return Result.STALE
        val bytes = content.bytes
        val digest = content.digest
        val dav = destination.owner
        fun checkRemote(tag: String?): Result =
            if (dav.verify(destination, name, bytes.size.toLong(), digest, tag, current = ::active)) Result.MATCH
            else Result.UNCONFIRMED
        if (!upload) return checkRemote(null)
        // Persist the claim before PUT. Concurrent or restored reviews can only inspect this object.
        val key = sha256(("atom-v1:" + destination.place.scope + ":" + digest).encodeToByteArray())
        val journal = try { ExclusiveFsyncJournal.create(directory, key.take(32)) }
            catch (_: FileAlreadyExistsException) { return checkRemote(null) }
        journal.use {
            it.append(key)
            if (!active()) return Result.STALE
            val tag = dav.create(destination, name, bytes, current = ::active) ?: return Result.UNCONFIRMED
            val result = checkRemote(tag)
            if (result == Result.MATCH) it.append("verified")
            return result
        }
    }

    companion object {
        fun review(revision: ReviewedRevision, place: WebDavDelivery.ReviewedPlace): AtomDelivery? {
            revision.currentPayload() ?: return null
            return AtomDelivery(revision, place)
        }
    }
}
