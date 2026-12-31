package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File

/**
 * A real, explicitly confirmed *single-definition* local restore transaction.
 * The durable journal is written IN_FLIGHT before the first libtorrent Add;
 * a lost response or process death is never permission to repeat the Add.
 *
 * This intentionally accepts no historical directory from the snapshot.
 * The caller must select and independently verify a current writable Place.
 * Payload bytes, prior per-file priorities and existing sessions are not moved.
 */
internal object SnapshotRestoreOnceV1 {
    /**
     * Each single-item journal needs a distinct archive/target key. Using the
     * full archive fingerprint alone would pin the first item's singleton
     * roster and prevent restoring *any other* item in the same snapshot.
     * Bind the exact source archive and exact infohash into the derived scope.
     */
    fun itemArchiveFingerprint(archiveFingerprint: String, infoHashV1: String): String {
        require(archiveFingerprint.matches(Regex("[a-f0-9]{64}")) &&
            infoHashV1.matches(Regex("[a-f0-9]{40}"))) {
            "Unsupported restore journal identity"
        }
        val bytes = ("chunks.restore.item.v1:" + archiveFingerprint + ":" + infoHashV1)
            .toByteArray(java.nio.charset.StandardCharsets.US_ASCII)
        return SnapshotArchiveV1.digest(bytes)
    }

    enum class Outcome {
        VERIFIED_PRESENT_STOPPED,
        REFUSED,
        STALE_TARGET,
        UNCERTAIN,
        JOURNAL_BLOCKED
    }

    /** Full original bytes are captured and checked before either one Add or an entire batch. */
    class FrozenOriginal private constructor(val infoHashV1: String, private val bytes: ByteArray) {
        fun copyBytes(): ByteArray = bytes.copyOf()

        companion object {
            fun read(reviewed: SnapshotVerifiedTorrentDocumentV1.Prepared): FrozenOriginal {
                // An infohash alone does not cover tracker URLs and other top-level fields.
                val frozen = reviewed.copyVerifiedBytes()
                val preview = TorrentMetainfoReader.preview(frozen)
                require(preview.infoHashV1 == reviewed.infoHashV1 && preview.name == reviewed.originalName)
                return FrozenOriginal(preview.infoHashV1, frozen)
            }
        }
    }

    interface LocalTarget {
        /** Must be one successful COMPLETE engine inventory; null means unavailable. */
        fun completeHashes(): List<String>?
        /** Independently observed stopped transfer's actual save directory. */
        fun observedStoppedPlace(infoHashV1: String): File?
        /** An attempted native Add. False is uncertain, never proof of no mutation. */
        fun submitStopped(original: FrozenOriginal, chosenPlace: File): Boolean
    }

    fun localEngine(engine: LocalTorrentEngine): LocalTarget = object : LocalTarget {
        // A null entry means Add was attempted without a confirmed owner. Only
        // a separate recovery review can inspect what survived that attempt.
        private val submitted = mutableMapOf<String, LocalTransferStatus?>()

        override fun completeHashes(): List<String>? =
            try {
                synchronized(engine) {
                    if (submitted.values.any { it == null || !engine.registrationCurrent(it) }) null
                    else engine.completeIdentityInventory()
                }
            } catch (_: Exception) { null }

        override fun observedStoppedPlace(infoHashV1: String): File? =
            try {
                synchronized(engine) {
                    val attempted = submitted[infoHashV1]
                    if (infoHashV1 in submitted && (attempted == null || !engine.registrationCurrent(attempted)))
                        return null
                    val proof = engine.readVerifiedInfohashes(infoHashV1)
                    engine.status(infoHashV1, readAvailability = false, readTrackers = false)?.takeIf {
                        proof != null && proof.identity.v1 == infoHashV1 && proof.identity.v2 == null &&
                            (attempted == null || proof.nativeRegistration == attempted.nativeReviewToken) &&
                            it.nativeReviewToken == proof.nativeRegistration && it.stopped &&
                            it.metadataKnown && !it.identityUnresolved && it.verifiedV2Identity == null
                    }?.savePath?.let(::File)
                }
            }
            catch (_: Exception) { null }

        override fun submitStopped(original: FrozenOriginal, chosenPlace: File): Boolean =
            try {
                synchronized(engine) {
                    if (submitted.values.any { it == null || !engine.registrationCurrent(it) }) return false
                    val hash = original.infoHashV1
                    submitted[hash] = null
                    val added = engine.addStoppedChecked(original.copyBytes(), chosenPlace) as? LocalAddResult.AddedStopped
                        ?: return false
                    if (added.status.infoHash != hash || added.status.identityUnresolved ||
                        added.status.verifiedV2Identity != null) return false
                    submitted[hash] = added.status
                    true
                }
            } catch (_: Exception) { false }
    }

    /**
     * The persisted journal stores only a hash of the explicitly reviewed
     * destination. Refuse a caller that pairs an old approval hash with a new
     * directory, even when that new directory happens to be writable. This
     * check belongs at the native-write boundary as well as in the UI.
     */
    internal fun reviewedPlaceMatches(chosenPlace: File, verifiedPlaceFingerprint: String): Boolean {
        if (!chosenPlace.isAbsolute || !chosenPlace.isDirectory ||
            java.nio.file.Files.isSymbolicLink(chosenPlace.toPath())) return false
        val canonical = try { chosenPlace.canonicalPath }
            catch (_: Exception) { return false }
        return LocalSnapshotRestoreFingerprint.of("chunks-place-v1:" + canonical) ==
            verifiedPlaceFingerprint
    }

    /**
     * Read-only recovery after a lost Add acknowledgement, Activity loss or
     * process restart. The user reselects the current local Place and the
     * verified archive identity; no source bytes and no historical path are
     * needed. A pending journal never authorizes an automatic second Add.
     *
     * Merely observing the exact hash is insufficient: the current engine
     * must independently report this job STOPPED at the original reviewed
     * canonical Place before the journal may mark it VERIFIED.
     */
    fun reconcilePending(
        journal: SnapshotRestoreJournalV1,
        infoHashV1: String,
        chosenPlace: File,
        verifiedPlaceFingerprint: String,
        target: LocalTarget
    ): Outcome {
        val entry = journal.entries().singleOrNull { it.infoHashV1 == infoHashV1 }
            ?: return Outcome.JOURNAL_BLOCKED
        if (entry.phase !in setOf(
                SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
                SnapshotRestoreJournalV1.Phase.ACK_UNVERIFIED,
                SnapshotRestoreJournalV1.Phase.VERIFIED
            ) || entry.placeFingerprint != verifiedPlaceFingerprint)
            return Outcome.JOURNAL_BLOCKED
        if (!reviewedPlaceMatches(chosenPlace, verifiedPlaceFingerprint))
            return Outcome.REFUSED

        val observed = SnapshotTargetInventory.read(try { target.completeHashes() }
            catch (_: Exception) { null })
            ?: return Outcome.UNCERTAIN
        if (infoHashV1 !in observed.hashes) return Outcome.UNCERTAIN

        val actual = try { target.observedStoppedPlace(infoHashV1)?.canonicalPath }
            catch (_: Exception) { null }
        val expected = try { chosenPlace.canonicalPath } catch (_: Exception) { null }
        if (actual == null || actual != expected) return Outcome.UNCERTAIN
        if (entry.phase != SnapshotRestoreJournalV1.Phase.VERIFIED) {
            try { journal.reconcileWithStoppedProof(observed, listOf(infoHashV1)) }
            catch (_: Exception) { return Outcome.UNCERTAIN }
        }
        return if (journal.entries().singleOrNull { it.infoHashV1 == infoHashV1 }?.phase ==
            SnapshotRestoreJournalV1.Phase.VERIFIED) Outcome.VERIFIED_PRESENT_STOPPED
        else Outcome.UNCERTAIN
    }

    /**
     * At most ONE native Add can occur from a given REVIEW/READY journal state.
     * Call only after the user explicitly confirms both the original torrent
     * identity and the independently selected destination Place.
     */
    fun execute(
        journal: SnapshotRestoreJournalV1,
        reviewed: SnapshotVerifiedTorrentDocumentV1.Prepared,
        chosenPlace: File,
        verifiedPlaceFingerprint: String,
        frozenHashes: List<String>,
        userApproved: Boolean,
        target: LocalTarget
    ): Outcome {
        if (!userApproved) return Outcome.REFUSED
        val original = try { FrozenOriginal.read(reviewed) }
            catch (_: Exception) { return Outcome.REFUSED }
        return executeFrozen(journal, original, chosenPlace, verifiedPlaceFingerprint,
            SnapshotTargetInventory.read(frozenHashes)?.hashes, target)
    }

    internal fun executeFrozen(
        journal: SnapshotRestoreJournalV1,
        original: FrozenOriginal,
        chosenPlace: File,
        verifiedPlaceFingerprint: String,
        expectedHashes: Set<String>?,
        target: LocalTarget
    ): Outcome {
        if (!reviewedPlaceMatches(chosenPlace, verifiedPlaceFingerprint)) return Outcome.REFUSED
        val hash = original.infoHashV1
        if (expectedHashes == null || expectedHashes.size > SnapshotTargetInventory.MAX_ROWS || hash in expectedHashes)
            return Outcome.STALE_TARGET
        val observed = SnapshotTargetInventory.read(try { target.completeHashes() }
            catch (_: Exception) { null })
            ?: return Outcome.STALE_TARGET
        if (observed.hashes != expectedHashes) return Outcome.STALE_TARGET

        // Do not rewrite an IN_FLIGHT/ACK_UNVERIFIED record even if a later
        // inventory appears absent. The user can use the journal's separate
        // explicit reconciliation/retry protocol after a complete new review.
        try {
            val entry = journal.entries().singleOrNull { it.infoHashV1 == hash }
                ?: return Outcome.JOURNAL_BLOCKED
            when (entry.phase) {
                SnapshotRestoreJournalV1.Phase.REVIEW ->
                    journal.prepare(hash, verifiedPlaceFingerprint)
                SnapshotRestoreJournalV1.Phase.READY ->
                    if (entry.placeFingerprint != verifiedPlaceFingerprint)
                        return Outcome.JOURNAL_BLOCKED
                else -> return Outcome.JOURNAL_BLOCKED
            }
            // Durably commit before making *any* native mutation.
            journal.beforeAdd(hash, verifiedPlaceFingerprint)
        } catch (_: Exception) {
            return Outcome.JOURNAL_BLOCKED
        }

        val acknowledged = try {
            target.submitStopped(original, chosenPlace)
        } catch (_: Exception) { false }
        if (acknowledged) {
            // A successful command return is still not an independently
            // observed postcondition; journal separately records that fact.
            try { journal.acknowledged(hash) } catch (_: Exception) { }
        }
        val after = SnapshotTargetInventory.read(try { target.completeHashes() }
            catch (_: Exception) { null })
            ?: return Outcome.UNCERTAIN
        if (hash !in after.hashes) return Outcome.UNCERTAIN
        // Verifying identity and stopped state without the actual *new* Place
        // could claim success after a concurrent Add or native path drift.
        val verifiedPlace = try { target.observedStoppedPlace(hash)?.canonicalPath }
            catch (_: Exception) { null }
        val expectedPlace = try { chosenPlace.canonicalPath }
            catch (_: Exception) { null }
        if (verifiedPlace == null || verifiedPlace != expectedPlace)
            return Outcome.UNCERTAIN
        // Presence does not establish downloaded payload or completed files.
        // This proof is supplied only AFTER separately checking the exact
        // hash, stopped native state and canonical reviewed Place above.
        // A concurrent same-hash registration or hash-only inventory is not
        // enough to mark a journal entry verified.
        try { journal.reconcileWithStoppedProof(after, listOf(hash)) }
        catch (_: Exception) { return Outcome.UNCERTAIN }
        return if (journal.entries().singleOrNull { it.infoHashV1 == hash }?.phase ==
            SnapshotRestoreJournalV1.Phase.VERIFIED) Outcome.VERIFIED_PRESENT_STOPPED
        else Outcome.UNCERTAIN
    }
}
