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

    /** A bounded payload and its source, with no destination or credentials. */
    class ReviewedRevision internal constructor(
        private val store: PublicShareCollectionStore,
        private val snapshot: PublicShareCollectionStore.Snapshot,
        private val bytes: ByteArray,
        val count: Int
    ) {
        val digest = sha256(bytes)
        val name = "chunks-$digest.atom"

        fun current() = store.current(snapshot)

        /** Reopen the exact source before using the bytes selected during review. */
        fun currentBytes(): ByteArray? = if (store.reviewStillCurrent(snapshot)) bytes else null
    }

    enum class Result { MATCH, UNCONFIRMED, STALE }

    fun run(directory: Path, upload: Boolean, current: () -> Boolean): Result {
        fun active() = current() && revision.current()
        if (!active()) return Result.STALE
        val bytes = revision.currentBytes() ?: return Result.STALE
        if (!active()) return Result.STALE
        val digest = revision.digest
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
        fun review(store: PublicShareCollectionStore, snapshot: PublicShareCollectionStore.Snapshot,
                   selected: Set<String>, place: WebDavDelivery.ReviewedPlace): AtomDelivery? {
            val ids = selected.toSet()
            val bytes = store.reviewedBytes(snapshot, ids, PublicShareExportFormat.ATOM) ?: return null
            return AtomDelivery(ReviewedRevision(store, snapshot, bytes, ids.size), place)
        }
    }
}
