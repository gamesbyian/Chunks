package io.github.gamesbyian.chunks.snapshots

import java.io.IOException
import java.nio.charset.StandardCharsets
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Crash-safe state ledger for an explicitly reviewed missing-only snapshot import.
 *
 * This class NEVER calls a torrent engine. Every potentially mutating Add must be
 * preceded by a successful durable IN_FLIGHT write, including on the local engine.
 * An interrupted or unacknowledged Add remains uncertain after restart. Absence in
 * a later inventory is not permission to repeat it without fresh user approval.
 *
 * Persisted content contains only v1 infohashes and SHA-256 fingerprints of the
 * archive, destination engine/profile and approved Place. No URLs, passkeys,
 * credentials, torrent definitions or historical paths are stored here.
 */
internal class SnapshotRestoreJournalV1 private constructor(
    private val store: Store,
    private val key: String,
    @Volatile private var committed: Committed
) {
    interface Store {
        fun read(key: String): String?
        /**
         * Atomically check the exact previous value and durably replace it.
         * False means either stale state or failed persistence; no Add is safe.
         */
        fun compareAndCommit(key: String, expected: String?, value: String): Boolean
    }

    enum class Phase {
        REVIEW, READY, IN_FLIGHT, ACK_UNVERIFIED, VERIFIED, REFUSED
    }

    data class Entry(
        val infoHashV1: String,
        val phase: Phase,
        /** SHA-256 of a separately verified destination Place, never an old path. */
        val placeFingerprint: String? = null
    )

    private data class State(
        val archiveFingerprint: String,
        val targetFingerprint: String,
        val entries: List<Entry>
    )

    /** The decoded batch and the exact expected value for its next durable transition. */
    private data class Committed(val state: State, val encoded: String)

    fun entries(): List<Entry> = committed.state.entries.toList()

    /** Only an explicitly reviewed, verified target Place can prepare an item. */
    fun prepare(infoHashV1: String, verifiedPlaceFingerprint: String) {
        checkFingerprint(verifiedPlaceFingerprint)
        change(infoHashV1, setOf(Phase.REVIEW)) {
            it.copy(phase = Phase.READY, placeFingerprint = verifiedPlaceFingerprint)
        }
    }

    /** Call synchronously BEFORE any Add. Refuse mutation if durable commit fails. */
    fun beforeAdd(infoHashV1: String, verifiedPlaceFingerprint: String) {
        checkFingerprint(verifiedPlaceFingerprint)
        change(infoHashV1, setOf(Phase.READY)) {
            require(it.placeFingerprint == verifiedPlaceFingerprint) {
                tr("snapshots.snapshot_restore_journal_v1.target_place_changed_explicit_review_is_required",
                    "Target Place changed; explicit review is required")
            }
            it.copy(phase = Phase.IN_FLIGHT)
        }
    }

    /** An RPC success or local Add return is not independently verified presence. */
    fun acknowledged(infoHashV1: String) {
        change(infoHashV1, setOf(Phase.IN_FLIGHT)) {
            it.copy(phase = Phase.ACK_UNVERIFIED)
        }
    }

    /**
     * A complete inventory proves only identity presence, not a successful
     * stopped restore at the user's reviewed Place. Callers MUST supply exact
     * hashes for which they independently observed both the stopped state and
     * the original reviewed Place in this same target. A hash-only list can
     * never upgrade an in-flight Add to VERIFIED, even after process death.
     * Neither this readback nor opening the journal issues a retry.
     */
    fun reconcileWithStoppedProof(
        target: SnapshotTargetInventory,
        stoppedAtReviewedPlaceHashes: Collection<String>
    ) {
        require(stoppedAtReviewedPlaceHashes.size <= SnapshotTargetInventory.MAX_ROWS) {
            tr("snapshots.snapshot_restore_journal_v1.stopped_place_evidence_is_unbounded", "Stopped-place evidence is unbounded")
        }
        val proven = SnapshotTargetInventory.read(stoppedAtReviewedPlaceHashes)?.hashes
        require(proven != null && target.hashes.containsAll(proven)) {
            tr("snapshots.snapshot_restore_journal_v1.stopped_place_proof_must_belong_to_this",
                "Stopped-place proof must belong to this complete target inventory")
        }
        val previous = committed
        val state = previous.state
        val changed = state.entries.map {
            if (it.infoHashV1 in proven &&
                it.phase in setOf(Phase.IN_FLIGHT, Phase.ACK_UNVERIFIED)) {
                it.copy(phase = Phase.VERIFIED)
            } else it
        }
        if (changed != state.entries) save(previous, state.copy(entries = changed))
    }

    /** No automated second Add. Both fresh absence and explicit review required. */
    fun explicitlyRetryAfterAbsence(
        infoHashV1: String,
        targetObservedHashes: Collection<String>,
        targetInventoryComplete: Boolean,
        userApproved: Boolean
    ) {
        require(userApproved) { tr("snapshots.snapshot_restore_journal_v1.explicit_retry_approval_is_required",
            "Explicit retry approval is required") }
        require(targetInventoryComplete) { tr("snapshots.snapshot_restore_journal_v1.partial_inventory_cannot_prove_absence",
            "Partial inventory cannot prove absence") }
        require(targetObservedHashes.size <= SnapshotTargetInventory.MAX_ROWS) { tr("snapshots.snapshot_restore_journal_v1.target_inventory_is_unbounded",
            "Target inventory is unbounded") }
        val observed = SnapshotTargetInventory.read(targetObservedHashes)?.hashes
        require(observed != null && infoHashV1 !in observed) {
            tr("snapshots.snapshot_restore_journal_v1.identity_present_or_target_inventory_untrustworthy",
                "Identity present or target inventory untrustworthy")
        }
        change(infoHashV1, setOf(Phase.IN_FLIGHT, Phase.ACK_UNVERIFIED)) {
            require(it.placeFingerprint != null)
            it.copy(phase = Phase.READY)
        }
    }

    /** Refusal never modifies a target or silently deletes an existing transfer. */
    fun refuse(infoHashV1: String) {
        change(infoHashV1, setOf(Phase.REVIEW, Phase.READY)) {
            it.copy(phase = Phase.REFUSED)
        }
    }

    private fun change(
        hash: String,
        allowed: Set<Phase>,
        update: (Entry) -> Entry
    ) {
        require(V1_HASH.matches(hash)) { tr("snapshots.snapshot_restore_journal_v1.unsupported_snapshot_identity",
            "Unsupported snapshot identity") }
        val previous = committed
        val state = previous.state
        val index = state.entries.indexOfFirst { it.infoHashV1 == hash }
        require(index >= 0) { tr("snapshots.snapshot_restore_journal_v1.entry_is_not_part_of_this_reviewed",
            "Entry is not part of this reviewed batch") }
        val old = state.entries[index]
        require(old.phase in allowed) { tr("snapshots.snapshot_restore_journal_v1.unsafe_import_journal_transition",
            "Unsafe import journal transition") }
        val next = state.entries.toMutableList()
        next[index] = update(old)
        save(previous, state.copy(entries = next))
    }

    private fun save(previous: Committed, next: State) {
        // A second screen/session may have advanced this batch. Compare-and-
        // commit also closes the read-then-write race across concurrent callers.
        val encoded = encode(next)
        if (!store.compareAndCommit(key, previous.encoded, encoded)) {
            throw IOException(tr("snapshots.snapshot_restore_journal_v1.import_journal_was_not_committed_no_add",
                "Import journal was not committed; no Add is authorized"))
        }
        committed = Committed(next, encoded)
    }

    companion object {
        private const val VERSION = "chunks-import-journal-v1"
        private const val MAX_ENTRIES = 512
        private const val MAX_STORED_CHARS = 100_000
        private val V1_HASH = Regex("[0-9a-f]{40}")
        private val FINGERPRINT = Regex("[0-9a-f]{64}")

        /**
         * Reopen exactly the same archive/target batch after process death.
         * A changed roster, engine/profile, or archive fails closed. The
         * initial empty-review state is persisted before returning.
         */
        fun open(
            store: Store,
            archiveFingerprint: String,
            targetFingerprint: String,
            proposedMissingHashes: Collection<String>
        ): SnapshotRestoreJournalV1 =
            openInternal(store, archiveFingerprint, targetFingerprint, proposedMissingHashes, false)

        /**
         * For read-only recovery only. A missing or corrupt journal is an
         * unverified earlier attempt, NOT permission to initialize a new
         * journal or to submit any torrent Add.
         */
        fun openExisting(
            store: Store,
            archiveFingerprint: String,
            targetFingerprint: String,
            proposedMissingHashes: Collection<String>
        ): SnapshotRestoreJournalV1 =
            openInternal(store, archiveFingerprint, targetFingerprint, proposedMissingHashes, true)

        private fun openInternal(
            store: Store,
            archiveFingerprint: String,
            targetFingerprint: String,
            proposedMissingHashes: Collection<String>,
            requireExisting: Boolean
        ): SnapshotRestoreJournalV1 {
            checkFingerprint(archiveFingerprint)
            checkFingerprint(targetFingerprint)
            require(proposedMissingHashes.size <= MAX_ENTRIES) { tr("snapshots.snapshot_restore_journal_v1.too_many_import_candidates",
                "Too many import candidates") }
            val hashes = proposedMissingHashes.toList().sorted()
            require(hashes.all { V1_HASH.matches(it) } &&
                hashes.size == hashes.toSet().size) {
                tr("snapshots.snapshot_restore_journal_v1.import_candidates_must_be_distinct_canonical_v1",
                    "Import candidates must be distinct canonical v1 infohashes")
            }
            val key = "chunks.restore.v1." + SnapshotArchiveV1.digest(
                (archiveFingerprint + ":" + targetFingerprint)
                    .toByteArray(StandardCharsets.US_ASCII)
            )
            val previous = store.read(key)
            if (requireExisting && previous == null)
                throw IOException(tr("snapshots.snapshot_restore_journal_v1.no_earlier_restore_journal_exists_for_this",
                    "No earlier restore journal exists for this exact source and target"))
            val state = if (previous == null) {
                State(archiveFingerprint, targetFingerprint,
                    hashes.map { Entry(it, Phase.REVIEW) })
            } else {
                decode(previous).also {
                    require(it.archiveFingerprint == archiveFingerprint &&
                        it.targetFingerprint == targetFingerprint &&
                        it.entries.map { entry -> entry.infoHashV1 } == hashes) {
                        tr("snapshots.snapshot_restore_journal_v1.stored_import_journal_differs_from_selected_archive",
                            "Stored import journal differs from selected archive/target")
                    }
                }
            }
            val encoded = encode(state)
            if (previous == null && !store.compareAndCommit(key, null, encoded)) {
                throw IOException(tr("snapshots.snapshot_restore_journal_v1.could_not_durably_initialize_import_journal",
                    "Could not durably initialize import journal"))
            }
            return SnapshotRestoreJournalV1(store, key, Committed(state, previous?.takeIf { it == encoded } ?: encoded))
        }

        private fun checkFingerprint(value: String) {
            require(FINGERPRINT.matches(value)) { tr("snapshots.snapshot_restore_journal_v1.expected_canonical_sha_256_fingerprint",
                "Expected canonical SHA-256 fingerprint") }
        }

        private fun encode(state: State): String {
            val body = buildString {
                append(VERSION).append('\n')
                append(state.archiveFingerprint).append('\n')
                append(state.targetFingerprint).append('\n')
                append(state.entries.size).append('\n')
                for (entry in state.entries) {
                    append(entry.infoHashV1).append('|')
                    append(entry.phase.name).append('|')
                    append(entry.placeFingerprint ?: "-").append('\n')
                }
            }
            val output = body + "sha256=" +
                SnapshotArchiveV1.digest(body.toByteArray(StandardCharsets.UTF_8)) + "\n"
            require(output.length <= MAX_STORED_CHARS) { tr("snapshots.snapshot_restore_journal_v1.import_journal_too_large",
                "Import journal too large") }
            return output
        }

        private fun decode(encoded: String): State {
            require(encoded.length in 1..MAX_STORED_CHARS && encoded.endsWith('\n')) {
                tr("snapshots.snapshot_restore_journal_v1.truncated_or_oversized_import_journal", "Truncated or oversized import journal")
            }
            val tailAt = encoded.lastIndexOf("\nsha256=")
            require(tailAt >= 0) { tr("snapshots.snapshot_restore_journal_v1.import_journal_lacks_checksum",
                "Import journal lacks checksum") }
            val body = encoded.substring(0, tailAt + 1)
            val receipt = encoded.substring(tailAt + "\nsha256=".length,
                encoded.length - 1)
            require(FINGERPRINT.matches(receipt) &&
                receipt == SnapshotArchiveV1.digest(body.toByteArray(StandardCharsets.UTF_8))) {
                tr("snapshots.snapshot_restore_journal_v1.corrupt_import_journal", "Corrupt import journal")
            }
            val lines = body.dropLast(1).split('\n')
            require(lines.size >= 4 && lines[0] == VERSION) {
                tr("snapshots.snapshot_restore_journal_v1.unsupported_import_journal_version", "Unsupported import journal version")
            }
            checkFingerprint(lines[1])
            checkFingerprint(lines[2])
            val count = lines[3].toIntOrNull()
            require(count != null && count in 0..MAX_ENTRIES &&
                lines.size == count + 4) { tr("snapshots.snapshot_restore_journal_v1.invalid_import_journal_entry_count",
                    "Invalid import journal entry count") }
            val entries = lines.drop(4).map { line ->
                val parts = line.split('|')
                require(parts.size == 3 && V1_HASH.matches(parts[0])) {
                    tr("snapshots.snapshot_restore_journal_v1.invalid_import_journal_identity", "Invalid import journal identity")
                }
                val phase = Phase.entries.singleOrNull { it.name == parts[1] }
                    ?: throw IllegalArgumentException(tr("snapshots.snapshot_restore_journal_v1.unknown_import_phase",
                        "Unknown import phase"))
                val place = if (parts[2] == "-") null else parts[2].also {
                    checkFingerprint(it)
                }
                require((phase == Phase.REVIEW && place == null) ||
                    (phase != Phase.REVIEW && phase != Phase.REFUSED && place != null) ||
                    (phase == Phase.REFUSED)) {
                    tr("snapshots.snapshot_restore_journal_v1.import_phase_lacks_reviewed_place", "Import phase lacks reviewed Place")
                }
                Entry(parts[0], phase, place)
            }
            require(entries.map { it.infoHashV1 } ==
                entries.map { it.infoHashV1 }.sorted() &&
                entries.map { it.infoHashV1 }.toSet().size == entries.size) {
                tr("snapshots.snapshot_restore_journal_v1.duplicate_or_unordered_import_journal_identity",
                    "Duplicate or unordered import journal identity")
            }
            return State(lines[1], lines[2], entries)
        }
    }
}
