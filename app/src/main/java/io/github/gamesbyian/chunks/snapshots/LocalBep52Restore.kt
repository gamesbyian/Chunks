package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalPayloadCollisionSurvey
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.conflictsWithLocal
import java.io.File
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** A single stopped registration from a verified schema 4–6 document. The durable key
 * spans archives, so repacking an uncertain operation cannot authorize a second Add. */
internal object LocalBep52Restore {
    class Review(
        val archive: SnapshotManifestV1.Verified,
        val row: SnapshotManifestV1.Bep52Inventory,
        val inventory: List<SnapshotRestorePreviewV1.LocalObservation>,
        val generation: Long
    ) {
        val present = inventory.any { it.identity == row.identity }
        val eligible = row.hasDefinition && archive.manifest.source == SnapshotManifestV1.Source.LOCAL &&
            row.identity.v2 != null && inventory.all { it.identity != null && it.registration.isNotBlank() } &&
            inventory.none { it.identity?.conflictsWithLocal(row.identity) != false && it.identity != row.identity }
    }

    /** The group has no independent retry authority. Each item consumes its single-restore key. */
    class Group(val archive: SnapshotManifestV1.Verified, observed: List<SnapshotRestorePreviewV1.LocalObservation>,
                val generation: Long) {
        val before = observed.toList()
        val definitions = archive.manifest.bep52.filter { it.hasDefinition }
        val rows = definitions.filter { row -> before.none { it.identity == row.identity } }
        val canInspect = definitions.size in 2..8 && definitions.all { Review(archive, it, before, generation).eligible }
        val eligible = rows.size in 2..8 && rows.all { Review(archive, it, before, generation).eligible }
    }

    class GroupResult(val total: Int, val verified: Int, val uncertain: Int? = null) {
        val message get() = tr("snapshots.local_bep52_restore.verified_of_stopped_definitions",
            "Verified {verified} of {total} stopped definitions. {detail}",
            verified, total, when {
            uncertain != null -> tr("snapshots.local_bep52_restore.definition_is_unconfirmed_check_its_previous_restore",
                "Definition {uncertain} is unconfirmed. Check its previous restore. No retry was sent.",
                uncertain)
            verified < total -> tr("snapshots.local_bep52_restore.the_rest_were_not_sent_compare_the",
                "The rest were not sent. Compare the snapshot and review previous attempts.")
            else -> tr("snapshots.local_bep52_restore.no_files_or_settings_were_restored", "No files or settings were restored.")
        })
    }

    private fun receiptKey(target: String, id: TorrentIdentity) =
        "chunks.restore.bep52." + LocalSnapshotRestoreFingerprint.of("$target|${id.encode()}")

    private fun archiveDigest(archive: SnapshotManifestV1.Verified): String {
        val source = archive.manifest
        val definitions = source.copy(items = source.items.map { it.copy(settings = null) },
            bep52 = source.bep52.map { it.copy(displayAlias = null, filePriorities = null) })
        return SnapshotManifestV1.archiveFingerprint(definitions, archive.metainfoByHash)
    }

    // The key stays stable across Place changes and legacy path-only receipts. Neither
    // can authorize another Add, and only an exact directory can verify a new receipt.
    private fun place(folder: File): String? {
        if (folder.canonicalFile != folder) return null
        val owner = LocalExclusiveRename.folder(folder.toPath()) ?: return null
        return LocalSnapshotRestoreFingerprint.of("chunks-place-v2:${owner.device}:${owner.inode}:${folder.path}")
    }

    private fun scope(id: TorrentIdentity, target: String, archive: String, place: String, bytes: ByteArray): String {
        return "${id.encode()} $target $archive $place ${SnapshotArchiveV1.digest(bytes)}"
    }

    private fun stopped(engine: LocalTorrentEngine, id: TorrentIdentity, folder: File, bytes: ByteArray): LocalTransferStatus? {
        val row = engine.exactStatus(id) ?: return null
        if (!row.stopped || row.error != null || row.automaticallyManaged || row.waitingForSlot ||
            row.stopsAfterCheck || row.savePath != folder.path || row.verifiedV2Identity != id ||
            !engine.comparisonMetainfo(id.legacyLocator()).contentEquals(bytes) ||
            !engine.registrationStillStopped(row)) return null
        return row
    }

    enum class Finding(private val labelMessage: Message) {
        VERIFIED(message("snapshots.local_bep52_restore.stopped_registration_verified", "Stopped registration verified")),
        UNCONFIRMED(message("snapshots.local_bep52_restore.previous_attempt_unconfirmed", "Previous attempt unconfirmed")),
        DIFFERENT(message("snapshots.local_bep52_restore.record_does_not_match_this_snapshot_and",
            "Record does not match this snapshot and folder")),
        ABSENT(message("snapshots.local_bep52_restore.no_restore_record", "No restore record"));
        val label: String get() = labelMessage.text
    }

    private class Check(val bytes: ByteArray, val key: String, val saved: String?, val finding: Finding)

    /** Include already registered rows. An interrupted group may have no missing definitions.
     * The read-only callback cannot consume an Add key or settle a pending receipt. */
    fun inspectGroup(group: Group, engine: LocalTorrentEngine, read: (String) -> String?,
                     target: String, folder: File, current: () -> Boolean): List<Finding>? {
        if (!group.canInspect || !current() || !target.matches(Regex("[0-9a-f]{64}")) ||
            folder.canonicalFile != folder || !folder.isDirectory) return null
        val pinned = place(folder) ?: return null
        val digest = archiveDigest(group.archive)
        val checks = group.definitions.map { row ->
            if (!current()) return null
            val bytes = group.archive.originalDefinition(row)
            val key = receiptKey(target, row.identity)
            val expected = scope(row.identity, target, digest, pinned, bytes)
            val saved = read(key)
            val finding = when (saved) {
                null -> Finding.ABSENT
                "VERIFIED $expected", "PENDING $expected" -> Finding.UNCONFIRMED
                else -> Finding.DIFFERENT
            }
            Check(bytes, key, saved, finding)
        }
        val expected = group.before.toSet()
        return synchronized(engine) {
            if (!current() || expected.size != group.before.size || inventory(engine) != expected) return null
            val results = group.definitions.mapIndexed { index, row ->
                if (!current()) return null
                val check = checks[index]
                if (check.finding != Finding.UNCONFIRMED) return@mapIndexed check.finding
                val actual = stopped(engine, row.identity, folder, check.bytes)
                if (actual != null && SnapshotRestorePreviewV1.observe(actual) in expected)
                    Finding.VERIFIED else Finding.UNCONFIRMED
            }
            if (inventory(engine) != expected || !current()) return null
            results
        }.takeIf {
            checks.all { read(it.key) == it.saved } && current() && place(folder) == pinned
        }
    }

    fun restoreGroup(group: Group, engine: LocalTorrentEngine, store: SnapshotRestoreJournalV1.Store,
                     target: String, folder: File, current: () -> Boolean): GroupResult {
        val rows = group.rows
        val total = rows.size
        var verified = 0
        var sending = false
        fun stopped() = GroupResult(total, verified, if (sending) verified + 1 else null)
        try {
            if (!group.eligible || !current() || folder.canonicalFile != folder || !folder.isDirectory ||
                !target.matches(Regex("[0-9a-f]{64}"))) return stopped()
            // Freeze and validate even the last definition before asking for any native registration.
            val frozen = group.archive.metainfoByHash.toMutableMap()
            val paths = mutableListOf<String>()
            for (row in rows) {
                if (!current()) return stopped()
                val (preview, bytes) = group.archive.checkedDefinition(row)
                frozen[requireNotNull(row.identity.v2)] = bytes
                for (file in preview.files) if (!file.padding) paths += file.path
                if (paths.size > 12_000) return stopped()
            }
            val pinned = place(folder) ?: return stopped()
            val digest = archiveDigest(group.archive.copy(metainfoByHash = frozen))
            for ((index, row) in rows.withIndex()) {
                if (!current() || rows.take(index).any { it.identity.conflictsWithLocal(row.identity) } ||
                    store.read(receiptKey(target, row.identity)) != null) return stopped()
            }
            if (LocalPayloadCollisionSurvey.inspect(folder, paths) !is LocalPayloadCollisionSurvey.Result.ClearAtObservation)
                return stopped()
            val expected = group.before.toMutableList()
            for (row in rows) {
                if (!current()) return stopped()
                val review = Review(group.archive, row, expected.toList(), group.generation)
                sending = true
                val outcome = executePrepared(review, engine, store, target, folder, checkOnly = false,
                    frozen.getValue(requireNotNull(row.identity.v2)), digest, pinned, current,
                    confirmed = { expected += it })
                if (outcome != Outcome.VERIFIED) {
                    sending = outcome == Outcome.UNKNOWN
                    return stopped()
                }
                sending = false
                verified++
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { return stopped() }
        return stopped()
    }

    enum class Outcome(private val messageMessage: Message) {
        VERIFIED(message("snapshots.local_bep52_restore.verified_the_exact_stopped_registration_and_destination",
            "Verified the exact stopped registration and destination. Payload files were not restored or checked.")),
        BLOCKED(message("snapshots.local_bep52_restore.no_add_sent_check_for_an_existing",
            "No Add sent. Check for an existing job or previous attempt, then compare the snapshot again.")),
        UNKNOWN(message("snapshots.local_bep52_restore.registration_could_not_be_confirmed_check_the",
            "Registration could not be confirmed. Check the previous restore with the same snapshot and folder. Nothing was retried.")),
        NO_RECORD(message("snapshots.local_bep52_restore.no_matching_restore_record_for_this_snapshot",
            "No matching restore record for this snapshot and destination. No Add sent."));
        val message: String get() = messageMessage.text
    }

    /** Re-read every registration, including pending or hidden entries, while holding the engine monitor. */
    private fun inventory(engine: LocalTorrentEngine): Set<SnapshotRestorePreviewV1.LocalObservation>? {
        val rows = engine.completePolicyInventory() ?: return null
        if (rows.size > 20_000) return null
        return rows.map { status ->
            val observed = SnapshotRestorePreviewV1.observe(status)
            val proof = engine.readVerifiedInfohashes(status.infoHash) ?: return null
            if (observed.identity != proof.identity || observed.registration != proof.nativeRegistration) return null
            observed
        }.toSet().takeIf { it.size == rows.size }
    }

    /** Separate confirmation. Only the already registered, unchanged owner can receive a local label. */
    fun applyAlias(review: Review, engine: LocalTorrentEngine, current: () -> Boolean,
                   save: (TorrentIdentity, String) -> Boolean): Boolean = synchronized(engine) {
        val row = review.row
        val alias = row.displayAlias ?: return false
        if (!review.eligible || !review.present || !current() ||
            review.archive.manifest.bep52.singleOrNull { it.identity == row.identity } != row) return false
        review.archive.originalDefinition(row)
        val before = inventory(engine) ?: return false
        if (before.size != review.inventory.size || before != review.inventory.toSet()) return false
        val actual = engine.exactStatus(row.identity) ?: return false
        if (actual.name != row.originalName || actual.verifiedV2Identity != row.identity ||
            SnapshotRestorePreviewV1.observe(actual) !in before || !current()) return false
        return save(row.identity, alias)
    }

    /** Caller holds the process-wide Local mutation fence. An inspection never creates
     * a record, rewrites a receipt, dispatches a command, or materializes a Place. */
    fun execute(review: Review, engine: LocalTorrentEngine, store: SnapshotRestoreJournalV1.Store,
                target: String, folder: File, checkOnly: Boolean, current: () -> Boolean = { true },
                confirmed: (SnapshotRestorePreviewV1.LocalObservation) -> Unit = {}): Outcome = try {
        if (!review.eligible || !target.matches(Regex("[0-9a-f]{64}")) ||
            folder.canonicalFile != folder || !folder.isDirectory) Outcome.BLOCKED
        else {
            val pinned = place(folder)
            if (pinned == null) Outcome.BLOCKED
            else executePrepared(review, engine, store, target, folder, checkOnly,
                review.archive.originalDefinition(review.row), archiveDigest(review.archive), pinned, current, confirmed)
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        if (checkOnly) Outcome.UNKNOWN else Outcome.BLOCKED
    }

    private fun executePrepared(
        review: Review, engine: LocalTorrentEngine, store: SnapshotRestoreJournalV1.Store,
        target: String, folder: File, checkOnly: Boolean, frozen: ByteArray, archiveDigest: String, pinned: String,
        current: () -> Boolean, confirmed: (SnapshotRestorePreviewV1.LocalObservation) -> Unit
    ): Outcome {
        var dispatched = false
        return try {
            if (!review.eligible || place(folder) != pinned) return Outcome.BLOCKED
            val id = review.row.identity
            val key = receiptKey(target, id)
            val scope = scope(id, target, archiveDigest, pinned, frozen)
            val pending = "PENDING $scope"
            val settled = "VERIFIED $scope"
            val observed = store.read(key)
            if (checkOnly && observed != pending && observed != settled) return Outcome.NO_RECORD
            if (!checkOnly && (observed != null || review.present)) return Outcome.BLOCKED
            synchronized(engine) {
                val before = inventory(engine) ?: return Outcome.BLOCKED
                if (before.size != review.inventory.size || before != review.inventory.toSet()) return Outcome.BLOCKED
                val added = if (checkOnly) null else {
                    if (!current() || before.any { it.identity?.conflictsWithLocal(id) != false } || !store.compareAndCommit(key, null, pending))
                        return Outcome.BLOCKED
                    if (store.read(key) != pending || inventory(engine) != before ||
                        !current() || place(folder) != pinned) return Outcome.UNKNOWN
                    dispatched = true
                    val response = engine.addStoppedChecked(frozen, folder, id)
                    if (response !is LocalAddResult.AddedStopped) return Outcome.UNKNOWN
                    response.status.nativeReviewToken
                }
                val row = stopped(engine, id, folder, frozen) ?: return Outcome.UNKNOWN
                val observedRow = SnapshotRestorePreviewV1.observe(row)
                val after = inventory(engine) ?: return Outcome.UNKNOWN
                if (added != null && observedRow.registration != added ||
                    after != before + observedRow || !engine.registrationStillStopped(row) ||
                    place(folder) != pinned || checkOnly && !current()) return Outcome.UNKNOWN
                if (!checkOnly && !store.compareAndCommit(key, pending, settled)) return Outcome.UNKNOWN
                if (store.read(key) != (if (checkOnly) observed else settled) ||
                    !engine.registrationStillStopped(row) || inventory(engine) != after ||
                    checkOnly && !current() || place(folder) != pinned) return Outcome.UNKNOWN
                confirmed(observedRow)
                Outcome.VERIFIED
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (dispatched || checkOnly) Outcome.UNKNOWN else Outcome.BLOCKED
        }
    }
}
