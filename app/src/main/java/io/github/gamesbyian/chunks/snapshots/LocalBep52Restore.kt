package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.model.conflictsWithLocal
import java.io.File
import kotlinx.coroutines.CancellationException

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

    enum class Outcome(val message: String) {
        VERIFIED("Verified the exact stopped registration and destination. Payload files were not restored or checked."),
        BLOCKED("No Add sent. Check for an existing job or previous attempt, then compare the snapshot again."),
        UNKNOWN("Registration could not be confirmed. Check the previous restore with the same snapshot and folder. Nothing was retried."),
        NO_RECORD("No matching restore record for this snapshot and destination. No Add sent.")
    }

    /** Re-read every registration, including pending or hidden entries, while holding the engine monitor. */
    private fun inventory(engine: LocalTorrentEngine): Set<SnapshotRestorePreviewV1.LocalObservation>? {
        val hashes = engine.completeIdentityInventory() ?: return null
        if (hashes.size > 20_000) return null
        return hashes.map { key ->
            val status = engine.status(key) ?: return null
            val observed = SnapshotRestorePreviewV1.observe(status)
            val proof = engine.readVerifiedInfohashes(key) ?: return null
            if (observed.identity != proof.identity || observed.registration != proof.nativeRegistration) return null
            observed
        }.toSet().takeIf { it.size == hashes.size }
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
                target: String, folder: File, checkOnly: Boolean): Outcome {
        var dispatched = false
        return try {
            if (!review.eligible || !target.matches(Regex("[0-9a-f]{64}")) ||
                folder.canonicalFile != folder || !folder.isDirectory) return Outcome.BLOCKED
            val id = review.row.identity
            val locator = id.legacyLocator()
            val frozen = review.archive.originalDefinition(review.row)
            val preview = TorrentMetainfoReader.reviewLocalFile(frozen)
            if (preview.identity != id || preview.name != review.row.originalName) return Outcome.BLOCKED
            val source = review.archive.manifest
            val definitions = source.copy(items = source.items.map { it.copy(settings = null) },
                bep52 = source.bep52.map { it.copy(displayAlias = null, filePriorities = null) })
            val archive = SnapshotArchiveV1.digest(SnapshotManifestV1.encode(definitions, review.archive.metainfoByHash))
            val key = "chunks.restore.bep52." + LocalSnapshotRestoreFingerprint.of("$target|${id.encode()}")
            val place = LocalSnapshotRestoreFingerprint.of("chunks-place-v1:" + folder.path)
            val scope = "${id.encode()} $target $archive $place ${SnapshotArchiveV1.digest(frozen)}"
            val pending = "PENDING $scope"
            val settled = "VERIFIED $scope"
            val observed = store.read(key)
            if (checkOnly && observed != pending && observed != settled) return Outcome.NO_RECORD
            if (!checkOnly && (observed != null || review.present)) return Outcome.BLOCKED
            synchronized(engine) {
                val before = inventory(engine) ?: return Outcome.BLOCKED
                if (before.size != review.inventory.size || before != review.inventory.toSet()) return Outcome.BLOCKED
                val added = if (checkOnly) null else {
                    if (before.any { it.identity?.conflictsWithLocal(id) != false } || !store.compareAndCommit(key, null, pending))
                        return Outcome.BLOCKED
                    dispatched = true
                    val response = engine.addStoppedChecked(frozen, folder, id)
                    if (response !is LocalAddResult.AddedStopped) return Outcome.UNKNOWN
                    response.status.nativeReviewToken
                }
                val row = engine.exactStatus(id) ?: return Outcome.UNKNOWN
                val after = inventory(engine) ?: return Outcome.UNKNOWN
                if (!row.stopped || row.error != null || row.automaticallyManaged || row.waitingForSlot ||
                    row.stopsAfterCheck || row.savePath != folder.path || row.verifiedV2Identity != id ||
                    added != null && row.nativeReviewToken != added ||
                    !engine.comparisonMetainfo(locator).contentEquals(frozen) ||
                    after != before + SnapshotRestorePreviewV1.observe(row) ||
                    !engine.registrationStillStopped(row)) return Outcome.UNKNOWN
                if (!checkOnly && !store.compareAndCommit(key, pending, settled)) return Outcome.UNKNOWN
                Outcome.VERIFIED
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (dispatched || checkOnly) Outcome.UNKNOWN else Outcome.BLOCKED
        }
    }
}
