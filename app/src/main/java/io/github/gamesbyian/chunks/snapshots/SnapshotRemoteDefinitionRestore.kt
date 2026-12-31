package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteAddOutcome
import io.github.gamesbyian.chunks.rpc.RemoteReadAuthEvidence
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.StoppedRemoteAddPlan
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Restores one original definition at a reviewed rTorrent Place, using the ordinary stopped Add. */
internal class SnapshotRemoteDefinitionRestore(
    private val remote: RTorrentRemote,
    private val store: SnapshotRestoreJournalV1.Store,
    private val stillCurrent: () -> Boolean,
    private val admitWrite: () -> Boolean,
    private val settleWrite: () -> Unit
) {
    private val journalTarget by lazy {
        fingerprint("chunks-rtorrent-snapshot-account-v1:" + remote.addAccountScope())
    }
    enum class Outcome { VERIFIED, OBSERVED_STOPPED, STALE, BLOCKED, UNCERTAIN }

    /**
     * Prior-journal report for a bounded verified archive. None of these states
     * grants permission for a new load; even an unavailable journal may conceal
     * an earlier submitted Add.
     */
    enum class PreviousState {
        VERIFIED_STOPPED, NO_SUBMISSION_IN_THIS_JOURNAL,
        JOURNAL_UNAVAILABLE, DIFFERENT_REVIEWED_PLACE, UNRESOLVED
    }

    data class PreviousItem(val hash: String, val name: String, val state: PreviousState)
    data class PreviousReport(val items: List<PreviousItem>) {
        val verifiedCount: Int get() = items.count { it.state == PreviousState.VERIFIED_STOPPED }
        val unresolvedCount: Int get() = items.count {
            it.state == PreviousState.UNRESOLVED ||
                it.state == PreviousState.JOURNAL_UNAVAILABLE ||
                it.state == PreviousState.DIFFERENT_REVIEWED_PLACE
        }
    }

    class Review internal constructor(
        internal val owner: SnapshotRemoteDefinitionRestore,
        internal val journalIdentity: String,
        internal val original: SnapshotVerifiedTorrentDocumentV1.Prepared,
        internal val frozenHashes: Set<String>,
        internal val plan: StoppedRemoteAddPlan,
        internal val expectedDirectory: String,
        internal val recoveryOnly: Boolean
    ) {
        val hash: String get() = original.infoHashV1
        val name: String get() = original.originalName
        val place: String get() = plan.destination
        val serverDefault: Boolean get() = plan.useRemoteDefault
    }

    /** Read-only. A missing complete-session row is required before offering an Add review. */
    suspend fun review(
        archive: SnapshotManifestV1.Verified,
        hash: String,
        comparedHashes: List<String>,
        recoveryOnly: Boolean,
        selectedPlace: String? = null
    ): Review? = reviewDefinitions(archive, listOf(hash), comparedHashes, recoveryOnly, selectedPlace)?.singleOrNull()

    /** One complete inventory and destination observation for the read-only batch review. */
    internal suspend fun reviewDefinitions(
        archive: SnapshotManifestV1.Verified,
        hashes: List<String>,
        comparedHashes: List<String>,
        recoveryOnly: Boolean,
        selectedPlace: String?,
        maxDefinitionBytes: Long = SnapshotArchiveV1.MAX_TORRENT_BYTES.toLong()
    ): List<Review>? = readOrNull {
        if (!stillCurrent() || !authenticated()) return@readOrNull null
        val observed = remote.listCompleteSessionTransfers().restoreInventory()?.hashes ?: return@readOrNull null
        if (SnapshotTargetInventory.read(comparedHashes)?.hashes != observed ||
            (!recoveryOnly && hashes.any { it in observed })) return@readOrNull null
        if (!recoveryOnly && remote.probe().advertisedMethods?.contains("load.raw_verbose") != true)
            return@readOrNull null
        // A user-picked destination is never trusted from text or old browse state.
        // Recovery needs only the Place and its independently observed stopped job.
        val place = selectedPlace ?: remote.defaultDirectory() ?: return@readOrNull null
        if (selectedPlace != null && !recoveryOnly &&
            !SnapshotRemotePlaceProbe.confirm(place, remote::browseDirectories))
            return@readOrNull null
        withContext(Dispatchers.Default) {
            val archiveKey = SnapshotManifestV1.definitionArchiveFingerprint(archive)
            var remaining = maxDefinitionBytes
            hashes.map { hash ->
                ensureActive()
                check(stillCurrent() && authenticated())
                val original = SnapshotVerifiedTorrentDocumentV1.prepare(archive, hash)
                remaining -= original.byteCount
                require(remaining >= 0)
                val magnet = "magnet:?xt=urn:btih:$hash"
                val plan = if (selectedPlace == null)
                    StoppedRemoteAddPlan.fromMagnetAtRemoteDefault(magnet, place)
                else StoppedRemoteAddPlan.fromMagnet(magnet, place)
                val directory = if (original.multiFile) place.trimEnd('/') + "/" + original.originalName else place
                Review(this@SnapshotRemoteDefinitionRestore,
                    SnapshotRestoreOnceV1.itemArchiveFingerprint(archiveKey, hash),
                    original, observed, plan, directory, recoveryOnly)
            }
        }.takeIf { stillCurrent() && authenticated() }
    }

    suspend fun restore(review: Review, confirmed: Boolean): Outcome {
        if (!confirmed || review.owner !== this || review.recoveryOnly || !stillCurrent() || !authenticated())
            return Outcome.STALE
        val journal = readOrNull { open(review, existingOnly = false) } ?: return Outcome.BLOCKED
        val entry = readyEntry(journal, review) ?: return Outcome.BLOCKED

        var admitted = false
        var enteredLoad = false
        try {
            val loaded = readOrNull {
                remote.loadStoppedTorrentBytes(
                    review.original.copyVerifiedBytes(), review.place,
                    useRemoteDefault = review.serverDefault,
                    beforeLoad = {
                        // Hidden jobs must never become restore candidates.
                        val destinationVerified = placeStillAvailable(review)
                        check(remote.listCompleteSessionTransfers().restoreInventory()?.hashes == review.frozenHashes &&
                            destinationVerified && stillCurrent() && authenticated())
                        check(admitWrite())
                        admitted = true
                    },
                    beforeWrite = {
                        // Runs on the transport's IO dispatcher after its authentication
                        // preflight and before the one non-idempotent request body.
                        check(stillCurrent() && authenticated())
                        if (entry.phase == SnapshotRestoreJournalV1.Phase.REVIEW)
                            journal.prepare(review.hash, placeKey(review))
                        journal.beforeAdd(review.hash, placeKey(review))
                        check(stillCurrent() && authenticated())
                        enteredLoad = true
                    }
                )
            }
            if (!enteredLoad) return if (stillCurrent()) Outcome.BLOCKED else Outcome.STALE

            val acknowledged = loaded is RemoteAddOutcome.VerifiedStopped &&
                loaded.hash == review.hash && loaded.destination == review.expectedDirectory
            if (acknowledged) withContext(Dispatchers.IO) {
                readOrNull { journal.acknowledged(review.hash) }
            }
            return observe(review, journal, acknowledged)
        } finally {
            if (admitted) settleWrite()
        }
    }

    /** Reuse the reviewed definition. The batch supplies the freshly compared complete inventory. */
    internal suspend fun refreshForBatch(review: Review, expected: SnapshotTargetInventory): Review? = readOrNull {
        if (review.owner !== this || review.recoveryOnly || review.hash in expected.hashes ||
            !stillCurrent() || !authenticated() ||
            remote.probe().advertisedMethods?.contains("load.raw_verbose") != true ||
            !placeStillAvailable(review) || !stillCurrent() || !authenticated()) return@readOrNull null
        Review(this@SnapshotRemoteDefinitionRestore, review.journalIdentity, review.original,
            expected.hashes, review.plan, review.expectedDirectory, recoveryOnly = false)
    }

    internal suspend fun allJournalsReady(reviews: List<Review>, existingOnly: Boolean): Boolean =
        readOrNull {
            withContext(Dispatchers.IO) {
                reviews.all { review ->
                    review.owner === this@SnapshotRemoteDefinitionRestore &&
                        readyEntry(openJournal(review, existingOnly), review) != null
                }
            }
        } == true

    private suspend fun placeStillAvailable(review: Review): Boolean =
        if (review.serverDefault) remote.defaultDirectory() == review.place
        else SnapshotRemotePlaceProbe.confirm(review.place, remote::browseDirectories)

    private fun readyEntry(journal: SnapshotRestoreJournalV1, review: Review): SnapshotRestoreJournalV1.Entry? =
        journal.entries().singleOrNull()?.takeIf {
            it.infoHashV1 == review.hash &&
                (it.phase == SnapshotRestoreJournalV1.Phase.REVIEW ||
                    (it.phase == SnapshotRestoreJournalV1.Phase.READY && it.placeFingerprint == placeKey(review)))
        }

    /**
     * Read-only multi-item recovery for *one current authenticated account* and
     * one newly reviewed Place. This is a report, never a batch Add authority.
     * A fresh whole-session inventory brackets the investigation, and every
     * previously submitted item still needs its own independent stopped/Place
     * readback. Only successful confirmations may advance a hash-only local
     * journal to VERIFIED; no remote write, Start or retry is reachable.
     *
     * An absent/corrupt journal is deliberately unknown. A different Place
     * fingerprint never lets a previous attempt masquerade as this review.
     */
    suspend fun inspectPreviousBatch(
        archive: SnapshotManifestV1.Verified,
        comparedHashes: List<String>,
        selectedPlace: String? = null
    ): PreviousReport? = readOrNull {
        val originals = archive.manifest.items.filter {
            it.recovery == SnapshotManifestV1.Recovery.METAINFO
        }.sortedBy { it.infoHashV1 }
        if (originals.size !in 1..512 || !stillCurrent() || !authenticated()) return@readOrNull null
        val initial = completeTarget() ?: return@readOrNull null
        if (SnapshotTargetInventory.read(comparedHashes)?.hashes != initial.inventory.hashes) return@readOrNull null

        // A selected Place need not remain browser-accessible to CHECK an old
        // attempt. Validation is local; unlike restore(), no folder operation
        // authorizes any write here. Default mode retains its v1 journal key.
        val place = selectedPlace ?: remote.defaultDirectory() ?: return@readOrNull null
        val archiveKey = SnapshotManifestV1.definitionArchiveFingerprint(archive)
        val found = ArrayList<PreviousItem>(originals.size)
        val expectedPlaces = HashMap<String, String>(originals.size)
        for (item in originals) {
            if (!stillCurrent() || !authenticated()) return@readOrNull null
            val hash = item.infoHashV1
            val magnet = "magnet:?xt=urn:btih:$hash"
            val plan = if (selectedPlace == null)
                StoppedRemoteAddPlan.fromMagnetAtRemoteDefault(magnet, place)
            else StoppedRemoteAddPlan.fromMagnet(magnet, place)
            val original = withContext(Dispatchers.Default) {
                SnapshotVerifiedTorrentDocumentV1.prepare(archive, hash)
            }
            val expected = if (original.multiFile)
                place.trimEnd('/') + "/" + original.originalName else place
            expectedPlaces[hash] = expected
            val review = Review(this@SnapshotRemoteDefinitionRestore,
                SnapshotRestoreOnceV1.itemArchiveFingerprint(archiveKey, hash),
                original, initial.inventory.hashes, plan, expected, recoveryOnly = true)
            val journal = readOrNull { open(review, existingOnly = true) }
            val entry = journal?.entries()?.singleOrNull()
            val state = when {
                entry == null || entry.infoHashV1 != hash ->
                    PreviousState.JOURNAL_UNAVAILABLE
                entry.placeFingerprint != null && entry.placeFingerprint != placeKey(review) ->
                    PreviousState.DIFFERENT_REVIEWED_PLACE
                entry.phase in setOf(
                    SnapshotRestoreJournalV1.Phase.REVIEW,
                    SnapshotRestoreJournalV1.Phase.READY,
                    SnapshotRestoreJournalV1.Phase.REFUSED
                ) -> PreviousState.NO_SUBMISSION_IN_THIS_JOURNAL
                entry.placeFingerprint != placeKey(review) ->
                    PreviousState.DIFFERENT_REVIEWED_PLACE
                else -> when (observe(review, requireNotNull(journal), acknowledgedNow = false, initial)) {
                    Outcome.VERIFIED, Outcome.OBSERVED_STOPPED -> PreviousState.VERIFIED_STOPPED
                    else -> PreviousState.UNRESOLVED
                }
            }
            found += PreviousItem(hash, original.originalName, state)
        }
        if (!stillCurrent() || !authenticated()) return@readOrNull null
        val finalTarget = completeTarget()
        if (finalTarget == null || finalTarget.inventory.hashes != initial.inventory.hashes)
            return@readOrNull null
        // A later change to a verified item revokes the whole summary. No
        // identity-only end check can prove an earlier stopped/Place result.
        if (found.any { item ->
                if (item.state != PreviousState.VERIFIED_STOPPED) false
                else {
                    !finalTarget.matchesStopped(item.hash, item.name, expectedPlaces[item.hash])
                }
            }) return@readOrNull null
        PreviousReport(found)
    }

    /** Opens an existing journal only. No Add, settings mutation, or retry is reachable. */
    suspend fun reconcile(review: Review): Outcome {
        if (review.owner !== this || !review.recoveryOnly || !stillCurrent() || !authenticated())
            return Outcome.STALE
        val journal = readOrNull { open(review, existingOnly = true) } ?: return Outcome.BLOCKED
        return observe(review, journal, acknowledgedNow = false)
    }

    private suspend fun observe(
        review: Review, journal: SnapshotRestoreJournalV1, acknowledgedNow: Boolean,
        batchTarget: CompleteTarget? = null
    ): Outcome {
        val entry = journal.entries().single()
        if (entry.phase !in setOf(SnapshotRestoreJournalV1.Phase.IN_FLIGHT,
                SnapshotRestoreJournalV1.Phase.ACK_UNVERIFIED, SnapshotRestoreJournalV1.Phase.VERIFIED) ||
            entry.placeFingerprint != placeKey(review)) return Outcome.BLOCKED
        if (!stillCurrent() || !authenticated()) return Outcome.UNCERTAIN

        val target = readOrNull {
            val current = batchTarget ?: completeTarget() ?: return@readOrNull null
            if (!current.matchesStopped(review.hash, review.name, review.expectedDirectory))
                return@readOrNull null
            // The group roster is only a bracket. Every item still needs
            // independent readback of exact identity, inactivity and Place.
            val independentlyStopped = remote.reconcileStoppedAdd(review.plan)
            if (independentlyStopped != RemoteAddOutcome.VerifiedStopped(
                    review.hash, review.expectedDirectory) || !stillCurrent() || !authenticated())
                return@readOrNull null
            current.inventory
        } ?: return Outcome.UNCERTAIN

        val saved = readOrNull {
            withContext(Dispatchers.IO) {
                journal.reconcileWithStoppedProof(target, listOf(review.hash))
            }
            journal.entries().single().phase == SnapshotRestoreJournalV1.Phase.VERIFIED
        } == true
        return when {
            !saved || !stillCurrent() -> Outcome.UNCERTAIN
            acknowledgedNow || entry.phase == SnapshotRestoreJournalV1.Phase.ACK_UNVERIFIED -> Outcome.VERIFIED
            else -> Outcome.OBSERVED_STOPPED
        }
    }

    private suspend fun open(review: Review, existingOnly: Boolean) =
        withContext(Dispatchers.IO) { openJournal(review, existingOnly) }

    private fun openJournal(review: Review, existingOnly: Boolean): SnapshotRestoreJournalV1 {
        val hashes = listOf(review.hash)
        return if (existingOnly) SnapshotRestoreJournalV1.openExisting(store, review.journalIdentity, journalTarget, hashes)
        else SnapshotRestoreJournalV1.open(store, review.journalIdentity, journalTarget, hashes)
    }

    private fun authenticated(): Boolean =
        remote.readAuthenticationEvidence() == RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED

    private fun placeKey(review: Review): String = fingerprint(
        (if (review.serverDefault) "chunks-rtorrent-snapshot-default-v1:"
         else "chunks-rtorrent-snapshot-selected-v1:") + review.place)

    private fun fingerprint(value: String): String = SnapshotArchiveV1.digest(value.toByteArray(Charsets.UTF_8))

    private fun List<RemoteTransfer>.restoreInventory(): SnapshotTargetInventory? =
        SnapshotTargetInventory.read(this) { it.hash }

    private class CompleteTarget(
        val inventory: SnapshotTargetInventory,
        private val rowsByHash: Map<String, RemoteTransfer>
    ) {
        fun matchesStopped(hash: String, name: String, directory: String?): Boolean {
            val row = rowsByHash[hash] ?: return false
            return !row.started && row.metadataPending != true && row.name == name && row.directory == directory
        }
    }

    private suspend fun completeTarget(): CompleteTarget? {
        val rows = remote.listCompleteSessionTransfers()
        val inventory = rows.restoreInventory() ?: return null
        return CompleteTarget(inventory, rows.associateBy { it.hash.lowercase(Locale.ROOT) })
    }

    private suspend fun <T> readOrNull(read: suspend () -> T): T? = try {
        read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}
