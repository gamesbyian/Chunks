package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalDeleteSpace
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import io.github.gamesbyian.chunks.engine.LocalVerifiedDeletion
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataPreview
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReadback
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTrackerRepairOutcome
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.engine.LocalTrackerEditReview
import io.github.gamesbyian.chunks.engine.LocalTrackerEditOutcome
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.RarVolumeStructure
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** The exact-identity engine calls canonical local Details may make; production uses [LocalTorrentEngine]. */
internal interface LocalDetailsPort {
    fun status(infoHash: String): LocalTransferStatus?
    fun registrationStatus(infoHash: String, identity: TorrentIdentity? = null): LocalTransferStatus? =
        if (identity?.v2 != null) exactV2Status(identity) else status(infoHash)
    fun observeCompletion(infoHash: String, token: String): LocalCompletionObservation? = null
    fun files(infoHash: String): List<LocalTransferFile>?
    fun fileCopyGeneration(infoHash: String): String? = null
    fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean): LocalCommandOutcome
    fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int): LocalFileBatchOutcome
    fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean): LocalFileBatchOutcome
    fun focusEpisodesOnce(infoHash: String, plan: LocalEpisodeFocusPlanner.Plan): LocalFileBatchOutcome
    fun exactV2Status(identity: TorrentIdentity): LocalTransferStatus? =
        throw java.io.IOException(tr("local_details_operations.full_registration_readback_unavailable",
            "Full registration readback unavailable"))
    fun reviewVerifiedDeletion(review: LocalTransferStatus): LocalVerifiedDeletion? = null
    fun removeVerifiedPayload(review: LocalTransferStatus, approval: LocalVerifiedDeletion): LocalDeleteDataReceipt =
        LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED)
    fun removeFullIdentityWithData(review: LocalTransferStatus): LocalDeleteDataReceipt =
        LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED)
    fun removeVerifiedKeepingData(review: LocalTransferStatus): Boolean = false
    fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String): Boolean
    fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String): LocalDeleteDataReceipt
    fun previewDeleteWithData(review: LocalTransferStatus): LocalDeleteDataPreview =
        LocalDeleteDataPreview.Blocked(tr("common.payload_backing_could_not_be_reviewed", "Payload backing could not be reviewed"))
    /** Reviewed in-place per-file reattachment (TRANSFER-FILE-RECOVERY); never moves or deletes files. */
    fun relinkFiles(infoHash: String, token: String, savePath: String, map: Map<Int, String>,
        expected: Map<Int, io.github.gamesbyian.chunks.engine.LocalBackingIdentity>, reviewCurrent: () -> Boolean):
        io.github.gamesbyian.chunks.engine.LocalFileRelink =
        io.github.gamesbyian.chunks.engine.LocalFileRelink.Refused(tr("local_details_operations.reattaching_files_is_unavailable",
            "Reattaching files is unavailable"))
    /** A reattachment awaiting confirmation, or null. Reads engine memory only. */
    fun pendingReattachment(infoHash: String): io.github.gamesbyian.chunks.engine.LocalPendingReattachment? = null
    /** Explicit recovery: restore the snapshot a pending reattachment replaced; never moves files. */
    fun restorePriorLayout(infoHash: String, token: String): io.github.gamesbyian.chunks.engine.LocalFileRelink =
        io.github.gamesbyian.chunks.engine.LocalFileRelink.Refused(tr("local_details_operations.restoring_is_unavailable",
            "Restoring is unavailable"))
    /** O103: rename complete files of a stopped transfer within their own folders; never replaces a file. */
    fun fileRenamePlaceProblem(savePath: String): String? = tr("local_details_operations.renaming_files_is_unavailable",
        "Renaming files is unavailable")
    fun declaredRelinkRoster(owner: io.github.gamesbyian.chunks.engine.LocalFolderOwner,
                             roster: List<LocalTransferFile>): List<LocalTransferFile>? = roster
    fun originalNamesForRename(owner: io.github.gamesbyian.chunks.engine.LocalFolderOwner): Map<Int, String> = emptyMap()
    fun renameFiles(names: List<Pair<io.github.gamesbyian.chunks.engine.LocalRenameSource, String>>):
        io.github.gamesbyian.chunks.engine.LocalFileRelink =
        io.github.gamesbyian.chunks.engine.LocalFileRelink.Refused(tr("local_details_operations.renaming_files_is_unavailable",
            "Renaming files is unavailable"))
    /** O103: rename one folder that holds only complete files of this stopped transfer. */
    fun renameFolder(source: io.github.gamesbyian.chunks.engine.LocalRenameFolderSource, newName: String):
        io.github.gamesbyian.chunks.engine.LocalFileRelink =
        io.github.gamesbyian.chunks.engine.LocalFileRelink.Refused(tr("local_details_operations.renaming_folders_is_unavailable",
            "Renaming folders is unavailable"))
    /** O215: fresh native super-seeding flag; null when it cannot be read. */
    fun superSeeding(infoHash: String): Boolean? = null
    /** O215: verified-seed-only super-seeding change, confirmed by readback and saved. */
    fun setSuperSeeding(reviewed: LocalTransferStatus, on: Boolean): io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome =
        io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome.NOT_FOUND
    /** O218: this transfer's own DHT/PEX allowance and the engine-wide facts; null when unknown. */
    fun discovery(infoHash: String): io.github.gamesbyian.chunks.engine.LocalTransferDiscovery? = null
    /** O218: one confirmed per-transfer DHT/PEX change; narrowing only. */
    fun setDiscovery(infoHash: String, dht: Boolean, pex: Boolean, lsd: Boolean,
        expected: io.github.gamesbyian.chunks.engine.LocalTransferDiscovery): io.github.gamesbyian.chunks.engine.LocalDiscoveryOutcome =
        io.github.gamesbyian.chunks.engine.LocalDiscoveryOutcome.NOT_FOUND
    /** O216: (native upload-only flag, the person's own choice); null when unknown. */
    fun uploadOnlyFlags(infoHash: String): Pair<Boolean, Boolean>? = null
    /** O216: one confirmed upload-only change; the engine refuses or reports a hold it keeps. */
    fun setReviewedUploadOnly(row: LocalTransferStatus, on: Boolean) = setUploadOnly(row.infoHash, on)
    fun setUploadOnly(infoHash: String, on: Boolean): io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome =
        io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome.NOT_FOUND
    /** O220: web seeds by scheme and host with live web-seed traffic; null when unknown. */
    fun webSeedView(infoHash: String): io.github.gamesbyian.chunks.engine.LocalWebSeedView? = null
    /** O221: fresh native byte counters; null when unknown. */
    fun transferCounters(infoHash: String): io.github.gamesbyian.chunks.engine.LocalTransferCounters? = null
    /** O219: redacted per-tracker readback; null when unknown. */
    fun restoreTrackers(row: LocalTransferStatus, bytes: ByteArray, current: () -> Boolean) =
        LocalTrackerRepairOutcome.REFUSED
    fun trackerEntries(infoHash: String): List<io.github.gamesbyian.chunks.engine.LocalTrackerEntry>? = null
    /** O219: the person's own announce request; keeps each tracker's minimum interval. */
    fun requestReviewedTrackers(reviewed: LocalTransferStatus, tokens: List<String>, announce: Boolean,
                          current: () -> Boolean): io.github.gamesbyian.chunks.engine.LocalTrackerRequestOutcome? = null
    /** O220: add one BEP 19 web seed; refused for private torrents and credential-bearing addresses. */
    fun addWebSeed(infoHash: String, witness: String, url: String): io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome =
        io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome.NOT_FOUND
    fun replaceWebSeed(infoHash: String, witness: String, token: String, url: String):
        io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome =
        io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome.NOT_FOUND
    /** O220: remove the exact reviewed web seed. */
    fun removeWebSeed(infoHash: String, witness: String, token: String): io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome =
        io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome.NOT_FOUND
    /** O219: add one tracker as a new last tier; refused for private torrents. */
    fun editReviewedTracker(review: LocalTrackerEditReview, value: String, remove: Boolean): LocalTrackerEditOutcome =
        LocalTrackerEditOutcome.CHANGED
    fun promoteTrackerTier(infoHash: String, witness: String, tier: Int): io.github.gamesbyian.chunks.engine.LocalTrackerEditOutcome =
        io.github.gamesbyian.chunks.engine.LocalTrackerEditOutcome.NOT_FOUND
    /** O217: native share flag and recorded original file choices; null when unknown. */
    fun shareMode(infoHash: String): io.github.gamesbyian.chunks.engine.LocalShareModeStatus? = null
    fun sslStatus(infoHash: String): io.github.gamesbyian.chunks.engine.LocalSslStatus? = null
    fun installSslCertificate(reviewed: LocalTransferStatus, root: String,
                              credential: io.github.gamesbyian.chunks.engine.LocalSslCredential):
        io.github.gamesbyian.chunks.engine.LocalSslOutcome = io.github.gamesbyian.chunks.engine.LocalSslOutcome.NOT_FOUND
    fun enterShareMode(reviewed: LocalTransferStatus): io.github.gamesbyian.chunks.engine.LocalShareModeOutcome =
        io.github.gamesbyian.chunks.engine.LocalShareModeOutcome.NOT_FOUND
    fun exitShareMode(reviewed: LocalTransferStatus): io.github.gamesbyian.chunks.engine.LocalShareModeOutcome =
        io.github.gamesbyian.chunks.engine.LocalShareModeOutcome.NOT_FOUND
    fun clearShareMode(reviewed: LocalTransferStatus): io.github.gamesbyian.chunks.engine.LocalShareModeOutcome =
        io.github.gamesbyian.chunks.engine.LocalShareModeOutcome.NOT_FOUND
    /** O108: browser (WebTorrent) sharing as read back; null when not shared. */
    fun browserSharing(infoHash: String): io.github.gamesbyian.chunks.engine.LocalBrowserShareStatus? = null
    /** O108: start sharing with browsers for the reviewed registration (when one was reviewed). */
    fun startBrowserSharing(infoHash: String, registration: String?, url: String, stun: String = ""):
        io.github.gamesbyian.chunks.engine.LocalBrowserShareOutcome =
        io.github.gamesbyian.chunks.engine.LocalBrowserShareOutcome.NOT_FOUND
    fun stopBrowserSharing(infoHash: String): io.github.gamesbyian.chunks.engine.LocalBrowserShareOutcome =
        io.github.gamesbyian.chunks.engine.LocalBrowserShareOutcome.NOT_FOUND
    /** Read-only: whether DHT can supply peers (for the tracker line). */
    fun dhtEnabled(): Boolean = false
    /** F08.07 read-only reachability for one exact transfer; null when it cannot be read. */
    fun reachability(infoHash: String): io.github.gamesbyian.chunks.model.LocalReachability? = null
    /** F08.13 read-only: this transfer's .torrent definition, for an on-request review; null when not held. */
    fun metainfo(infoHash: String): ByteArray? = null
    fun comparisonMetainfo(infoHash: String): ByteArray? = metainfo(infoHash)
    fun wantedMagnet(reviewed: LocalVerifiedInfohashes): LocalWantedMagnet? = null
    fun recoveryRecord(reviewed: LocalVerifiedInfohashes): io.github.gamesbyian.chunks.engine.LocalRecoveryRecord? = null
    fun verifiedInfohashes(infoHash: String): LocalVerifiedInfohashes? = null
    fun copyEarlierAlias(store: TransferAliasStore, review: TransferAliasStore.EarlierAlias,
                        current: () -> Boolean): Boolean? = null
    fun verifiedPieceMap(reviewed: LocalTransferStatus):
        io.github.gamesbyian.chunks.engine.LocalVerifiedPieceMap? = null
    /** F03.14 read-only: which files share a boundary piece, by native file index; null when not read. */
    fun sharedPieces(infoHash: String): Map<Int, io.github.gamesbyian.chunks.engine.LocalSharedPieces.Note>? = null
    fun checksumReview(infoHash: String): LocalFileInspection.Review? = null
    fun archiveReview(infoHash: String): LocalArchiveInventory.Review? = null
    fun sevenZipReview(infoHash: String): LocalSevenZipInventory.Review? = null
    fun verifySevenZipContents(
        context: android.content.Context, review: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group,
        password: CharArray, authorized: () -> Boolean
    ): List<LocalArchiveOutputManifest.Member>? = null
    fun publishSevenZipMember(
        context: android.content.Context, review: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group,
        member: LocalArchiveOutputManifest.Member, password: CharArray, authorized: () -> Boolean
    ): LocalSevenZipDownloadsPublication.Outcome = LocalSevenZipDownloadsPublication.Outcome.Refused
    fun inspectSevenZipHeaders(review: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group) =
        SevenZipVolumeReview.Header.UNAVAILABLE
    fun completeSevenZipGroup(context: android.content.Context, review: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, password: CharArray, authorized: () -> Boolean): Boolean = false
    fun publishSevenZipAll(context: android.content.Context, review: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, members: List<LocalArchiveOutputManifest.Member>, password: CharArray,
        authorized: () -> Boolean): LocalSevenZipDownloadsPublication.AllOutcome? = null
    fun zipReview(infoHash: String): LocalZipTransferExtraction.Review? = null
    fun inspectZip(context: android.content.Context, review: LocalZipTransferExtraction.Review,
        file: io.github.gamesbyian.chunks.engine.LocalTransferFile, password: CharArray? = null,
        authorized: () -> Boolean): LocalZipTransferExtraction.Inspection =
        LocalZipTransferExtraction.Inspection.Refused(tr("local_details_operations.zip_review_is_unavailable", "ZIP review is unavailable."))
    fun saveZipMembers(context: android.content.Context, review: LocalZipTransferExtraction.Review,
        verified: LocalZipTransferExtraction.Inspection.Verified, chosen: Set<String>, password: CharArray? = null,
        authorized: () -> Boolean): LocalZipTransferExtraction.Outcome = LocalZipTransferExtraction.Outcome.Refused(tr("local_details_operations.zip_extraction_is_unavailable",
            "ZIP extraction is unavailable."))
    fun inspectArchiveHeaders(review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate) =
        RarVolumeStructure.UNCONFIRMED
    fun reviewExactArchiveBytes(review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, privateCache: java.io.File): Long? = null
    fun extractArchive(context: android.content.Context, review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, request: LocalRarDownloadsExtraction.Manual): LocalRarDownloadsExtraction.Outcome =
        LocalRarDownloadsExtraction.Outcome.Refused
    /** O054: read-only check for a verified extraction of exactly this archive group. */
    fun checkArchiveCleanup(context: android.content.Context, review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, cancelled: () -> Boolean): LocalArchiveSourceCleanup.Check? = null
    /** O054: the same check for one complete ZIP whose every file was saved. */
    fun checkZipCleanup(context: android.content.Context, review: LocalZipTransferExtraction.Review,
        file: io.github.gamesbyian.chunks.engine.LocalTransferFile, cancelled: () -> Boolean): LocalArchiveSourceCleanup.Check? = null
    fun checkSevenZipCleanup(context: android.content.Context, review: LocalSevenZipInventory.Review,
        group: SevenZipVolumeReview.Group, cancelled: () -> Boolean): LocalArchiveSourceCleanup.Check? = null
    fun checkSplitZipCleanup(context: android.content.Context, root: LocalArchiveRoot.SplitZip,
        cancelled: () -> Boolean): LocalArchiveSourceCleanup.Check? = null
    /** O054: confirmed deletions of this transfer's archives that did not finish. */
    fun interruptedArchiveCleanups(context: android.content.Context, infoHash: String):
        List<LocalArchiveSourceCleanup.Origin.Interrupted> = emptyList()
    fun checkInterruptedCleanup(context: android.content.Context, origin: LocalArchiveSourceCleanup.Origin.Interrupted,
        cancelled: () -> Boolean): LocalArchiveSourceCleanup.Check? = null
    /** O054: the separately confirmed deletion of that exact archive group. */
    fun removeArchiveVolumes(context: android.content.Context, eligible: LocalArchiveSourceCleanup.Check.Eligible,
        cancelled: () -> Boolean): LocalArchiveSourceCleanup.Removal? = null
    fun prepareFileAccess(context: android.content.Context, review: LocalFileInspection.Review,
        file: LocalTransferFile, cancelled: () -> Boolean): LocalPayloadAccess.Prepared? = null
    /** F09.02: a preview of one wanted, unfinished file of a running transfer; null when not possible. */
    fun preparePreview(context: android.content.Context, infoHash: String, file: LocalTransferFile):
        LocalPreviewAccess.Prepared? = null
    fun inspectChecksum(review: LocalFileInspection.Review, file: LocalTransferFile,
        cancelled: () -> Boolean, includeLegacy: Boolean, onProgress: (Long) -> Unit): LocalFileInspection.Outcome =
        LocalFileInspection.Outcome.Refused(tr("local_details_operations.independent_inspection_is_unavailable_for_this_client",
            "Independent inspection is unavailable for this client."))
    fun checksumSidecar(review: LocalFileInspection.Review, file: LocalTransferFile,
        cancelled: () -> Boolean): LocalChecksumManifest.ReviewResult =
        LocalChecksumManifest.ReviewResult.Refused(tr("local_details_operations.independent_inspection_is_unavailable_for_this_client",
            "Independent inspection is unavailable for this client."))
    fun inspectChecksumManifest(review: LocalFileInspection.Review, plan: LocalChecksumManifest.Plan,
        cancelled: () -> Boolean, onProgress: (Long) -> Unit): LocalChecksumManifest.Outcome =
        LocalChecksumManifest.Outcome.Refused(tr("local_details_operations.independent_inspection_is_unavailable_for_this_client",
            "Independent inspection is unavailable for this client."))
}

internal class EngineLocalDetailsPort(private val engine: LocalTorrentEngine) : LocalDetailsPort {
    override fun status(infoHash: String) = engine.status(infoHash, readAvailability = false)
    override fun registrationStatus(infoHash: String, identity: TorrentIdentity?) =
        if (identity?.v2 != null) engine.exactStatus(identity, readAvailability = false, readTrackers = false)
        else engine.status(infoHash, readAvailability = false, readTrackers = false)
    override fun observeCompletion(infoHash: String, token: String) = engine.observeCompletion(infoHash, token)
    override fun files(infoHash: String) = engine.files(infoHash)
    override fun fileCopyGeneration(infoHash: String) = engine.fileCopyGeneration(infoHash)
    override fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean) =
        engine.setFileWanted(infoHash, reviewed, wanted)
    override fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int) =
        engine.setFilePriority(infoHash, reviewed, priority, checkpoint = true)
    override fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean) =
        engine.setFilesWantedBatch(infoHash, reviewed, wanted, checkpoint = true)
    override fun focusEpisodesOnce(infoHash: String, plan: LocalEpisodeFocusPlanner.Plan) =
        engine.focusEpisodesOnce(infoHash, plan, checkpoint = true)
    override fun exactV2Status(identity: TorrentIdentity) = engine.exactStatus(identity, readAvailability = false)
    override fun reviewVerifiedDeletion(review: LocalTransferStatus) = engine.reviewVerifiedDeletion(review)
    override fun removeVerifiedPayload(review: LocalTransferStatus, approval: LocalVerifiedDeletion) =
        engine.removeVerifiedPayload(review, approval)
    override fun removeFullIdentityWithData(review: LocalTransferStatus): LocalDeleteDataReceipt = synchronized(engine) {
        val refused = LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED, reason = tr("local_details_operations.the_registration_changed",
            "The registration changed"))
        val owner = review.verifiedV2Identity ?: return@synchronized refused
        if (owner.legacyLocator() != review.infoHash || owner.v2 == null ||
            engine.exactStatus(owner)?.nativeReviewToken != review.nativeReviewToken) return@synchronized refused
        engine.removeReviewedPayload(review)
    }
    override fun removeVerifiedKeepingData(review: LocalTransferStatus): Boolean = synchronized(engine) {
        val expected = review.verifiedV2Identity ?: return@synchronized false
        val current = engine.exactStatus(expected) ?: return@synchronized false
        if (review.infoHash != current.infoHash || review.nativeReviewToken != current.nativeReviewToken ||
            review.savePath != current.savePath) return@synchronized false
        engine.removeKeepingDataIfMatching(review.infoHash, review.name, review.savePath, review.nativeReviewToken)
    }
    override fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String) =
        engine.removeKeepingDataIfMatching(infoHash, name, savePath, token)
    override fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String) =
        engine.removeWithDataIfMatching(infoHash, name, savePath, token)
    override fun previewDeleteWithData(review: LocalTransferStatus) = engine.previewDeleteWithData(review)
    override fun relinkFiles(infoHash: String, token: String, savePath: String, map: Map<Int, String>,
        expected: Map<Int, io.github.gamesbyian.chunks.engine.LocalBackingIdentity>, reviewCurrent: () -> Boolean) =
        engine.relinkFiles(infoHash, token, savePath, map, expected, reviewCurrent = reviewCurrent)
    override fun pendingReattachment(infoHash: String) = engine.pendingReattachment(infoHash)
    override fun restorePriorLayout(infoHash: String, token: String) = engine.restorePriorLayout(infoHash, token)
    override fun fileRenamePlaceProblem(savePath: String) = engine.fileRenamePlaceProblem(savePath)
    override fun declaredRelinkRoster(owner: io.github.gamesbyian.chunks.engine.LocalFolderOwner,
                                      roster: List<LocalTransferFile>) = engine.declaredRelinkRoster(owner, roster)
    override fun originalNamesForRename(owner: io.github.gamesbyian.chunks.engine.LocalFolderOwner) =
        engine.originalNamesForRename(owner)
    override fun renameFiles(names: List<Pair<io.github.gamesbyian.chunks.engine.LocalRenameSource, String>>) =
        engine.renameFiles(names)
    override fun renameFolder(source: io.github.gamesbyian.chunks.engine.LocalRenameFolderSource, newName: String) =
        engine.renameFolder(source, newName)
    override fun superSeeding(infoHash: String) = engine.superSeeding(infoHash)
    override fun setSuperSeeding(reviewed: LocalTransferStatus, on: Boolean) = engine.setSuperSeeding(reviewed.infoHash, on, reviewed = reviewed)
    override fun uploadOnlyFlags(infoHash: String) = engine.uploadOnlyFlags(infoHash)
    override fun discovery(infoHash: String) = engine.discovery(infoHash)
    override fun setDiscovery(infoHash: String, dht: Boolean, pex: Boolean, lsd: Boolean,
        expected: io.github.gamesbyian.chunks.engine.LocalTransferDiscovery) = engine.setDiscovery(infoHash, dht, pex, lsd = lsd, expected = expected)
    override fun setUploadOnly(infoHash: String, on: Boolean) = engine.setUploadOnly(infoHash, on)
    override fun setReviewedUploadOnly(row: LocalTransferStatus, on: Boolean) =
        engine.setUploadOnly(row.infoHash, on, reviewed = row)
    override fun restoreTrackers(row: LocalTransferStatus, bytes: ByteArray, current: () -> Boolean) =
        engine.repairMissingTrackers(row, bytes, current)
    override fun trackerEntries(infoHash: String) = engine.trackerEntries(infoHash)
    override fun transferCounters(infoHash: String) = engine.transferCounters(infoHash)
    override fun webSeedView(infoHash: String) = engine.webSeedView(infoHash)
    override fun requestReviewedTrackers(reviewed: LocalTransferStatus, tokens: List<String>, announce: Boolean,
                                   current: () -> Boolean) = engine.requestReviewedTrackers(reviewed, tokens, announce, current)
    override fun editReviewedTracker(review: LocalTrackerEditReview, value: String, remove: Boolean) =
        if (remove) engine.removeTracker(review.identity.legacyLocator(), value, review = review)
        else engine.addTracker(review.identity.legacyLocator(), value, review = review)
    override fun addWebSeed(infoHash: String, witness: String, url: String) = engine.addWebSeed(infoHash, witness, url)
    override fun replaceWebSeed(infoHash: String, witness: String, token: String, url: String) =
        engine.replaceWebSeed(infoHash, witness, token, url)
    override fun removeWebSeed(infoHash: String, witness: String, token: String) = engine.removeWebSeed(infoHash, witness, token)
    override fun promoteTrackerTier(infoHash: String, witness: String, tier: Int) =
        engine.promoteTrackerTier(infoHash, witness, tier)
    override fun browserSharing(infoHash: String) = engine.browserSharing(infoHash)
    override fun shareMode(infoHash: String) = engine.shareMode(infoHash)
    override fun sslStatus(infoHash: String) = engine.sslStatus(infoHash)
    override fun installSslCertificate(reviewed: LocalTransferStatus, root: String,
                                       credential: io.github.gamesbyian.chunks.engine.LocalSslCredential) =
        engine.installSslCertificate(reviewed, root, credential)
    override fun enterShareMode(reviewed: LocalTransferStatus) = engine.enterShareMode(reviewed)
    override fun exitShareMode(reviewed: LocalTransferStatus) = engine.exitShareMode(reviewed)
    override fun clearShareMode(reviewed: LocalTransferStatus) = engine.clearUnrecordedShareMode(reviewed)
    override fun startBrowserSharing(infoHash: String, registration: String?, url: String, stun: String):
        io.github.gamesbyian.chunks.engine.LocalBrowserShareOutcome {
        val row = engine.status(infoHash) ?: return io.github.gamesbyian.chunks.engine.LocalBrowserShareOutcome.NOT_FOUND
        if (registration != null && row.nativeReviewToken != registration)
            return io.github.gamesbyian.chunks.engine.LocalBrowserShareOutcome.CHANGED
        return engine.startBrowserSharing(row, url, stun)
    }
    override fun stopBrowserSharing(infoHash: String) = engine.stopBrowserSharing(infoHash)
    override fun dhtEnabled() = engine.isDhtEnabled()
    override fun reachability(infoHash: String) = engine.reachability(infoHash)
    override fun metainfo(infoHash: String) = engine.exportTorrentFile(infoHash)
    override fun comparisonMetainfo(infoHash: String) = engine.comparisonMetainfo(infoHash)
    override fun wantedMagnet(reviewed: LocalVerifiedInfohashes) = LocalWantedMagnet.read(engine, reviewed)
    override fun recoveryRecord(reviewed: LocalVerifiedInfohashes) = engine.recoveryRecord(reviewed)
    override fun verifiedInfohashes(infoHash: String) = engine.readVerifiedInfohashes(infoHash)
    override fun copyEarlierAlias(store: TransferAliasStore, review: TransferAliasStore.EarlierAlias,
                                  current: () -> Boolean): Boolean? =
        engine.withEarlierLocalOwner(review.owner, current) { store.copyEarlierAlias(review, review.owner, current) }
    override fun sharedPieces(infoHash: String) = engine.readSharedPieces(infoHash)
    override fun verifiedPieceMap(reviewed: LocalTransferStatus) =
        engine.readVerifiedPieceMap(reviewed.infoHash, reviewed.nativeReviewToken, reviewed.savePath, reviewed.verifiedV2Identity)
    override fun checksumReview(infoHash: String) = LocalFileInspection.review(engine, infoHash)
    override fun archiveReview(infoHash: String) = LocalArchiveInventory.review(engine, infoHash)
    override fun sevenZipReview(infoHash: String) = LocalSevenZipInventory.review(engine, infoHash)
    override fun verifySevenZipContents(
        context: android.content.Context, review: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group,
        password: CharArray, authorized: () -> Boolean
    ) = LocalSevenZipInventory.verifyContents(context, engine, review, candidate, password, authorized)
    override fun publishSevenZipMember(
        context: android.content.Context, review: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group,
        member: LocalArchiveOutputManifest.Member, password: CharArray, authorized: () -> Boolean
    ) = LocalSevenZipDownloadsPublication.publish(context, engine, review, candidate, member, password, authorized)
    override fun inspectSevenZipHeaders(review: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group) =
        LocalSevenZipInventory.inspect(engine, review, candidate)
    override fun completeSevenZipGroup(context: android.content.Context, review: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, password: CharArray, authorized: () -> Boolean) =
        LocalSevenZipDownloadsPublication.completeGroup(context, engine, review, candidate, password, authorized)
    override fun publishSevenZipAll(context: android.content.Context, review: LocalSevenZipInventory.Review,
        candidate: SevenZipVolumeReview.Group, members: List<LocalArchiveOutputManifest.Member>, password: CharArray,
        authorized: () -> Boolean) =
        LocalSevenZipDownloadsPublication.publishAll(context, engine, review, candidate, password, authorized, members)
    override fun zipReview(infoHash: String) = LocalZipTransferExtraction.review(engine, infoHash)
    override fun inspectZip(context: android.content.Context, review: LocalZipTransferExtraction.Review,
        file: io.github.gamesbyian.chunks.engine.LocalTransferFile, password: CharArray?, authorized: () -> Boolean) =
        LocalZipTransferExtraction.inspect(context, engine, review, file, password, authorized = authorized)
    override fun saveZipMembers(context: android.content.Context, review: LocalZipTransferExtraction.Review,
        verified: LocalZipTransferExtraction.Inspection.Verified, chosen: Set<String>, password: CharArray?,
        authorized: () -> Boolean) = LocalZipTransferExtraction.save(context, engine, review, verified, chosen, password, authorized)
    override fun inspectArchiveHeaders(review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate) =
        LocalArchiveInventory.inspectHeaders(engine, review, candidate)
    override fun reviewExactArchiveBytes(review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, privateCache: java.io.File): Long? =
        if (LocalArchiveInventory.canReviewExactBytes(candidate)) {
            LocalArchiveInventory.captureExactBytes(engine, review, candidate)?.sizeBytes
        } else {
            LocalArchiveInventory.captureExactInputStage(engine, review, candidate, privateCache)?.use { stage ->
                stage.withReadOnlyVolumes { volumes -> volumes.sumOf { it.size } }
            }
        }
    override fun checkArchiveCleanup(context: android.content.Context, review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, cancelled: () -> Boolean) =
        LocalArchiveSourceCleanup.check(context, engine, review, candidate, cancelled)
    override fun checkZipCleanup(context: android.content.Context, review: LocalZipTransferExtraction.Review,
        file: io.github.gamesbyian.chunks.engine.LocalTransferFile, cancelled: () -> Boolean) =
        LocalArchiveSourceCleanup.checkZip(context, engine, review, file, cancelled)
    override fun checkSevenZipCleanup(context: android.content.Context, review: LocalSevenZipInventory.Review,
        group: SevenZipVolumeReview.Group, cancelled: () -> Boolean) =
        LocalArchiveSourceCleanup.checkSevenZip(context, engine, review, group, cancelled)
    override fun checkSplitZipCleanup(context: android.content.Context, root: LocalArchiveRoot.SplitZip, cancelled: () -> Boolean) =
        LocalArchiveSourceCleanup.checkSplitZip(context, engine, root, cancelled)
    override fun interruptedArchiveCleanups(context: android.content.Context, infoHash: String) =
        LocalArchiveCleanupIntents.interrupted(LocalArchiveCleanupIntents.root(context), engine, infoHash)
    override fun checkInterruptedCleanup(context: android.content.Context, origin: LocalArchiveSourceCleanup.Origin.Interrupted,
        cancelled: () -> Boolean) = LocalArchiveSourceCleanup.checkInterrupted(context, engine, origin, cancelled)
    override fun removeArchiveVolumes(context: android.content.Context, eligible: LocalArchiveSourceCleanup.Check.Eligible,
        cancelled: () -> Boolean) = LocalArchiveSourceCleanup.remove(context, engine, eligible, cancelled)
    override fun prepareFileAccess(context: android.content.Context, review: LocalFileInspection.Review,
        file: LocalTransferFile, cancelled: () -> Boolean) =
        LocalPayloadAccess.prepare(context, engine, review, file, cancelled)
    override fun preparePreview(context: android.content.Context, infoHash: String, file: LocalTransferFile) =
        LocalPreviewAccess.prepare(context, engine, infoHash, file)
    override fun extractArchive(context: android.content.Context, review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, request: LocalRarDownloadsExtraction.Manual): LocalRarDownloadsExtraction.Outcome {
        return LocalRarDownloadsExtraction.manual(context, engine, review, candidate, request) {
            !Thread.currentThread().isInterrupted
        }
    }
    override fun inspectChecksum(review: LocalFileInspection.Review, file: LocalTransferFile,
        cancelled: () -> Boolean, includeLegacy: Boolean, onProgress: (Long) -> Unit) =
        LocalFileInspection.inspect(engine, review, file, cancelled, includeLegacy, onProgress)
    override fun checksumSidecar(review: LocalFileInspection.Review, file: LocalTransferFile,
        cancelled: () -> Boolean) = LocalFileInspection.sidecar(engine, review, file, cancelled)
    override fun inspectChecksumManifest(review: LocalFileInspection.Review, plan: LocalChecksumManifest.Plan,
        cancelled: () -> Boolean, onProgress: (Long) -> Unit) =
        LocalFileInspection.inspectManifest(engine, review, plan, cancelled, onProgress)
}

/** Resolve the same Local job before and after locator-only diagnostic reads. */
internal fun LocalDetailsPort.reviewedStatus(hash: String, expected: UnifiedTransferObservation?): LocalTransferStatus? {
    if (expected == null) return status(hash)
    val identity = expected.key.identity
    if (hash != expected.key.infoHash) return null
    val row = if (identity.v2 == null) status(hash) else exactV2Status(identity)
    return row?.takeIf { expected.matchesLocalLifecycle(it) }
}

internal inline fun <T> LocalDetailsPort.readForDetails(hash: String, expected: UnifiedTransferObservation?,
                                                       read: LocalDetailsPort.() -> T?): T? {
    if (expected == null) return read()
    reviewedStatus(hash, expected) ?: return null
    val result = read()
    return result.takeIf { reviewedStatus(hash, expected) != null }
}

/**
 * Full-Details parity for a Local Device job (NEXT-PUSH-UX-RECONCILIATION "one
 * full Details experience"): files & priorities, episode focus, Finish in Order and
 * Remove live in canonical Details, as they do for an authenticated server job,
 * reusing the device screen's existing guarded components and exact-identity calls.
 * When [current] is false only a retained outcome is shown.
 */
@Composable
internal fun LocalDetailsOperations(
    infoHash: String,
    current: Boolean,
    /** The canonical list is out of date. The shared local lock is observed here too. */
    stale: Boolean,
    copyOwner: DetailCopyOwner? = null,
    reviewedRegistration: io.github.gamesbyian.chunks.model.UnifiedTransferObservation? = null,
    outcomeKey: String = reviewedRegistration?.key?.storedIdentity() ?: infoHash,
    /** The screen shows its own Remove for this exact job. Archive cleanup, which keeps the job, stays here. */
    removeHosted: Boolean = false,
    engine: () -> LocalDetailsPort? = { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }
) {
    val lockHeld by LocalMutationFence.revision.blockingState
    val running = LocalDetailsRuns.running[outcomeKey] == true
    val locked = !current || stale || lockHeld || running
    val swarmSource = rememberSwarmSource(reviewedRegistration)
    val outcome = LocalDetailsRuns.outcomes[outcomeKey]
    // Retained across the job leaving the list; dropped when the person leaves Details
    // (unless a change is still settling), so a later same-hash job starts clean.
    androidx.compose.runtime.DisposableEffect(outcomeKey) {
        onDispose {
            if (LocalDetailsRuns.running[outcomeKey] != true) LocalDetailsRuns.outcomes.remove(outcomeKey)
        }
    }
    fun changeSuspending(block: suspend (LocalDetailsPort) -> String?) {
        LocalDetailsRuns.run(infoHash, outcomeKey) {
            val port = engine() ?: return@run LocalDetailsRuns.ENGINE_UNAVAILABLE
            block(port)
        }
    }
    fun change(block: (LocalDetailsPort) -> String?) = changeSuspending { block(it) }
    DetailsColumn(Modifier.fillMaxWidth()) {
        if (current && reviewedRegistration != null) {
            if (!locked) InSection(DetailsSection.PEERS) { VerifiedLocalPeers(reviewedRegistration) }
            // Unfinished work of this transfer stays in sight, whichever view started it.
            OnDetailsDashboard {
                if (!locked && copyOwner != null && reviewedRegistration.localIdentityUnresolved &&
                    reviewedRegistration.metadataPending == false && reviewedRegistration.started == false) {
                    LocalDetailsDefinitionRecovery(reviewedRegistration, copyOwner)
                }
                LocalMergeStatus(reviewedRegistration, if (locked) null else copyOwner)
                LocalCandidateCopyProgress(reviewedRegistration)
                if (!locked && copyOwner != null) LocalCandidateSeedReview(reviewedRegistration, copyOwner)
            }
            InSection(DetailsSection.SPEED) {
                if (!locked && copyOwner != null) {
                    LocalDownloadCapControl(reviewedRegistration, copyOwner)
                    LocalTransferSeedingSummary(reviewedRegistration.key.storedIdentity())
                } else {
                    Text(tr("local_details_operations.speed_changes_unavailable",
                        "Speed changes are unavailable while Chunks checks or updates this transfer."),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (current && reviewedRegistration != null && reviewedRegistration.key.identity.v1 == null) {
            LocalV2DetailsOperations(infoHash, reviewedRegistration, locked, stale, engine, ::change, ::changeSuspending, copyOwner, removeHosted)
            if (!locked && copyOwner != null) {
                InSection(DetailsSection.DIAGNOSTICS) { LocalVerifiedInfohashReview(infoHash, copyOwner, engine, reviewedRegistration) }
                InSection(DetailsSection.COPY) { LocalStoppedSwarmPanel(reviewedRegistration, copyOwner, swarmSource) }
            }
        } else if (current) {
            androidx.compose.runtime.key(reviewedRegistration?.key, reviewedRegistration?.localRegistration,
                reviewedRegistration?.reportedSaveFolder) {
                InSection(DetailsSection.FILES) { LocalDetailsFiles(infoHash, locked, engine, copyOwner, reviewedRegistration, ::change) }
                LocalDetailsStatusExtras(infoHash, stale || !current, engine, allowPieceMap = !locked, expected = reviewedRegistration)
                InSection(DetailsSection.PEERS) {
                    LocalDetailsReachability(infoHash, engine, copyOwner = copyOwner, expected = reviewedRegistration)
                }
            }
            if (!locked) {
                if (reviewedRegistration == null) InSection(DetailsSection.PEERS) { LocalDetailsPeers(infoHash) }
                InSection(DetailsSection.DIAGNOSTICS) {
                    if (reviewedRegistration != null) ReviewedLocalWatchdog(reviewedRegistration, copyOwner)
                    else LocalDetailsWatchdog(infoHash, copyOwner = copyOwner)
                }
            }
            androidx.compose.runtime.key(reviewedRegistration?.key, reviewedRegistration?.localRegistration,
                reviewedRegistration?.reportedSaveFolder) {
                InSection(DetailsSection.SPEED) {
                    if (!locked && copyOwner != null) LocalDetailsStartConditions(copyOwner)
                    LocalDetailsSuperSeeding(infoHash, locked, engine, ::change, reviewedRegistration)
                    LocalDetailsUploadOnly(infoHash, locked, engine, ::change, reviewedRegistration)
                    if (reviewedRegistration?.localIdentityUnresolved != true)
                        LocalDetailsShareMode(infoHash, locked, engine, ::change, reviewedRegistration)
                }
                InSection(DetailsSection.PEERS) {
                    if (reviewedRegistration != null) VerifiedDiscoveryControl(reviewedRegistration, locked, engine, ::change)
                    else LocalDetailsDiscovery(infoHash, locked, engine, ::change)
                    if (reviewedRegistration?.localIdentityUnresolved != true) {
                        if (reviewedRegistration != null) {
                            LocalDetailsTrackers(reviewedRegistration, locked, engine, ::change, copyOwner)
                            LocalDetailsWebSeeds(reviewedRegistration, locked, engine, ::change)
                        }
                        LocalDetailsBrowserSharing(infoHash, locked, engine, ::change, reviewedRegistration)
                        if (reviewedRegistration != null)
                            LocalDetailsSslCertificate(reviewedRegistration, locked, engine, ::changeSuspending)
                    }
                }
                InSection(DetailsSection.DIAGNOSTICS) {
                    if (reviewedRegistration != null)
                        LocalDetailsCounters(reviewedRegistration, engine, if (locked) null else copyOwner)
                }
                if (!locked) InSection(DetailsSection.SHARE) {
                    LocalDetailsMetainfoReview(infoHash, engine, copyOwner = copyOwner, expected = reviewedRegistration)
                }
            }
            if (!locked && copyOwner != null) InSection(DetailsSection.DIAGNOSTICS) {
                LocalVerifiedInfohashReview(infoHash, copyOwner, engine, reviewedRegistration)
            }
            if (!locked) androidx.compose.runtime.key(infoHash, reviewedRegistration?.key, reviewedRegistration?.localRegistration, reviewedRegistration?.reportedSaveFolder) {
                InSection(DetailsSection.COPY) {
                    LocalCrossSeedDefinitionPicker(infoHash, copyOwner, reviewedRegistration, engine)
                    if (copyOwner != null && reviewedRegistration != null) LocalStoppedSwarmPanel(reviewedRegistration, copyOwner, swarmSource)
                }
            }
            androidx.compose.runtime.key(reviewedRegistration?.key, reviewedRegistration?.localRegistration,
                reviewedRegistration?.reportedSaveFolder) {
                InSection(DetailsSection.STORAGE) {
                    if (removeHosted) LocalRemoveArchiveCleanup(reviewedRegistration?.key?.identity?.legacyLocator() ?: infoHash, locked, engine)
                    else LocalDetailsRemove(infoHash, locked, engine, ::change, reviewedRegistration)
                }
            }
        }
        outcome?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag(ChunksSemantics.DETAILS_LOCAL_OUTCOME)
                    .semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/** The same operations for a transfer that has only a v2 identity, each bound to that whole registration. */
@Composable
private fun LocalV2DetailsOperations(
    infoHash: String, registration: UnifiedTransferObservation, locked: Boolean, stale: Boolean,
    engine: () -> LocalDetailsPort?, change: ((LocalDetailsPort) -> String?) -> Unit,
    changeSuspending: (suspend (LocalDetailsPort) -> String?) -> Unit, copyOwner: DetailCopyOwner?, removeHosted: Boolean
) = androidx.compose.runtime.key(registration.key, registration.localRegistration, registration.reportedSaveFolder) {
    val locator = registration.key.identity.legacyLocator()
    InSection(DetailsSection.SPEED) {
        if (!locked && copyOwner != null) LocalDetailsStartConditions(copyOwner)
        LocalDetailsSuperSeeding(infoHash, locked, engine, change, registration)
        LocalDetailsUploadOnly(infoHash, locked, engine, change, registration)
        LocalDetailsShareMode(infoHash, locked, engine, change, registration)
    }
    if (!locked && !stale && LocalDetailsNav.current != null) LocalV2Pieces(registration, engine)
    if (!locked) InSection(DetailsSection.DIAGNOSTICS) {
        if (!stale) LocalV2DiagnosticsPanel(registration, engine, copyOwner)
        ReviewedLocalWatchdog(registration, copyOwner)
    }
    InSection(DetailsSection.FILES) {
        LocalV2DetailsFiles(registration, locked, copyOwner) { row, owner ->
            MoreTools(tr("local_details_operations.more_file_tools", "More file tools")) {
                LocalArchiveInventoryPanel(row.infoHash, owner, registration, engine)
                LocalSevenZipInventoryPanel(row.infoHash, engine, owner, registration)
                LocalZipTransferPanel(row.infoHash, engine, registration)
                LocalPreviewPanel(row.infoHash, engine, registration)
                LocalFileInspectionPanel(row.infoHash, engine, owner, registration)
            }
        }
    }
    if (!locked && copyOwner != null) InSection(DetailsSection.COPY) {
        LocalCrossSeedDefinitionPicker(locator, copyOwner, registration, engine)
    }
    InSection(DetailsSection.PEERS) {
        VerifiedDiscoveryControl(registration, locked, engine, change)
        LocalDetailsTrackers(registration, locked, engine, change, copyOwner)
        LocalDetailsWebSeeds(registration, locked, engine, change)
        LocalDetailsSslCertificate(registration, locked, engine, changeSuspending)
    }
    InSection(DetailsSection.STORAGE) {
        if (!locked) LocalV2FileDelivery(registration)
        if (removeHosted) LocalRemoveArchiveCleanup(locator, locked, engine)
        else LocalDetailsRemove(infoHash, locked, engine, change, registration)
    }
}

@Composable
private fun LocalDetailsFiles(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    copyOwner: DetailCopyOwner?,
    expected: UnifiedTransferObservation?,
    change: ((LocalDetailsPort) -> String?) -> Unit
) {
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val startOpen = startsOpen()
    var expanded by rememberSaveable(infoHash) { mutableStateOf(startOpen) }
    var files by remember(infoHash) { mutableStateOf<List<LocalTransferFile>?>(null) }
    var shared by remember(infoHash) { mutableStateOf<Map<Int, io.github.gamesbyian.chunks.engine.LocalSharedPieces.Note>?>(null) }
    var readProblem by remember(infoHash) { mutableStateOf<String?>(null) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    val fence = LocalMutationFence.revision
    val readScope = copyOwner?.let { it.generation to fence.snapshot() }
    var readOwner by remember(infoHash, readScope, revision, expanded) {
        mutableStateOf<DetailCopyOwner?>(null)
    }
    // Reading writes nothing, so it is not gated on the write lock: the list stays
    // visible while a change settles and reads back after each settled change.
    LaunchedEffect(infoHash, expanded, revision, readScope) {
        if (!expanded) { files = null; readProblem = null; return@LaunchedEffect }
        val port = withContext(Dispatchers.IO) { engine() }
        if (port == null) { readProblem = LocalDetailsRuns.ENGINE_UNAVAILABLE; return@LaunchedEffect }
        val (read, nativeGeneration) = withContext(Dispatchers.IO) {
            val generation = readScope?.let { port.fileCopyGeneration(infoHash) }
            val rows = runCatching { port.files(infoHash) }.getOrNull()
            rows to generation?.takeIf { rows != null && port.fileCopyGeneration(infoHash) == it }
        }
        // An explanation only; a failed read shows no notes rather than a guess.
        shared = if (read == null) null else withContext(Dispatchers.IO) { runCatching { port.sharedPieces(infoHash) }.getOrNull() }
        files = read
        readProblem = if (read == null) tr("local_details_operations.this_transfers_files_could_not_be_read",
            "This transfer's files could not be read yet.") else null
        if (nativeGeneration != null && readScope != null) {
            readOwner = DetailCopyOwner(readScope to nativeGeneration) {
                fence.isCurrent(readScope.second) && !fence.blocksMutations() &&
                    port.fileCopyGeneration(infoHash) == nativeGeneration
            }
        }
    }
    if (!startOpen) OutlinedButton(onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_FILES)
            .semantics { stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
        Text(if (expanded) tr("common.hide_files_priorities", "Hide files & priorities") else tr("common.files_priorities", "Files & priorities…"))
    }
    if (!expanded) return
    readProblem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (readProblem != null && files == null) return
    val displayedRows = files
    if (expected != null && !displayedRows.isNullOrEmpty() &&
        !displayedRows.first().belongsTo(expected)) {
        Text(tr("local_details_operations.the_transfer_or_its_files_changed_refresh",
            "The transfer or its files changed. Refresh Details to review them again."))
        return
    }
    val fileCopyOwner = if (locked || readProblem != null || copyOwner == null) null else
        readOwner?.let { observed ->
            DetailCopyOwner(observed.generation) {
                expanded && files === displayedRows && readProblem == null &&
                    observed.current() && copyOwner.current()
            }
        }
    val fileSource = remember(app, infoHash, expected, locked) { if (locked) null else localFileSource(app, infoHash, engine, expected) }
    FileActionsHost(fileSource, infoHash) {
        LocalFileSelection(
            displayedRows, locked, transferKey = infoHash, sharedPieces = shared,
            copyOwner = fileCopyOwner,
            onBatchFileWanted = { reviewed, want ->
                change { localFileBatchFeedback(it.setFilesWantedBatch(infoHash, reviewed, want)) }
            },
            onFilePriority = { reviewed, priority ->
                change { localFilePriorityFeedback(it.setFilePriority(infoHash, reviewed, priority)) }
            },
            onFocusEpisodes = { plan -> change { port ->
                localEpisodeFocusFeedback(FinishInOrderController.focusOnce(FinishInOrderStore(app), plan) {
                    port.focusEpisodesOnce(infoHash, plan)
                })
            } },
            // Finish in Order manages its own journaled priority writes, as in the device screen.
            finishInOrder = { shownFiles ->
                FinishInOrderPanel(infoHash, shownFiles, locked, onPrioritiesChanged = {
                    LocalDetailsRuns.revisions[infoHash] = (LocalDetailsRuns.revisions[infoHash] ?: 0) + 1
                })
            },
            onFileWanted = { index, want ->
                val reviewed = displayedRows?.singleOrNull { it.index == index }
                if (reviewed != null) change { localFileWantedFeedback(it.setFileWanted(infoHash, reviewed, want)) }
            }
        )
    }
    MoreTools(tr("local_details_operations.more_file_tools", "More file tools")) {
        LocalDetailsFileTools(infoHash, locked, engine, fileCopyOwner, expected, revision, files)
    }
}

/** Every further read or export of this exact transfer's files. Each keeps its own review and consent. */
@Composable
private fun LocalDetailsFileTools(
    infoHash: String, locked: Boolean, engine: () -> LocalDetailsPort?, fileCopyOwner: DetailCopyOwner?,
    expected: UnifiedTransferObservation?, revision: Int, files: List<LocalTransferFile>?
) {
    // Exact local file inspection uses an explicit fresh native review, never
    // a pathname inferred from the list. Disposal on lock/revision cancels it.
    if (!locked) androidx.compose.runtime.key(infoHash, revision) {
        androidx.compose.runtime.key(expected?.key, expected?.localRegistration, expected?.reportedSaveFolder) {
            LocalPreviewPanel(infoHash, engine, expected)
            LocalArchiveInventoryPanel(infoHash, fileCopyOwner, expected, engine)
            LocalSevenZipInventoryPanel(infoHash, engine, fileCopyOwner, expected)
            LocalZipTransferPanel(infoHash, engine, expected)
            LocalFileInspectionPanel(infoHash, engine, fileCopyOwner, expected)
        }
    }
    // Same read-only file tools as the device screen's Files section.
    val shownFiles = files ?: return
    val savePath = savePathOf(infoHash, engine) ?: return
    LocalFilesOnDiskCheck(infoHash, savePath, shownFiles, fileCopyOwner)
    io.github.gamesbyian.chunks.media.ui.PlexNameCheck(
        infoHash, remember(shownFiles) { shownFiles.map { it.path } }, copyOwner = fileCopyOwner
    )
    if (!locked) {
        val inspectable = rememberLocalCompletedMediaFiles(savePath, shownFiles)
        io.github.gamesbyian.chunks.media.ui.LocalMediaInspectionPicker(inspectable, fileCopyOwner) {
            fileCopyOwner?.current() == true
        }
    }
}

/**
 * Device-screen parity: the plain-language tracker line (never URLs) and, for a complete
 * job, the verified copy into the device's library. Status is re-read every few seconds
 * while shown, because tracker health changes after Start.
 */
@Composable
private fun LocalDetailsStatusExtras(infoHash: String, stale: Boolean, engine: () -> LocalDetailsPort?,
                                     allowPieceMap: Boolean, expected: UnifiedTransferObservation?) {
    var status by remember(infoHash) { mutableStateOf<LocalTransferStatus?>(null) }
    var dht by remember(infoHash) { mutableStateOf(false) }
    LaunchedEffect(infoHash, expected?.started, expected?.metadataPending, expected?.localIdentityUnresolved) {
        while (true) {
            val port = withContext(Dispatchers.IO) { engine() }
            status = withContext(Dispatchers.IO) {
                try { port?.reviewedStatus(infoHash, expected) }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { null }
            }
            dht = withContext(Dispatchers.IO) { runCatching { port?.dhtEnabled() }.getOrNull() } == true
            delay(2_000)
        }
    }
    val shown = status ?: return
    shown.deferredStartNotice?.let { OnDetailsDashboard { Text(it) } }
    LocalTrackerSummaryText.describe(shown.trackers, shown.stopped, dht)?.let {
        InSection(DetailsSection.PEERS) {
            Text(it, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag(ChunksSemantics.DETAILS_LOCAL_TRACKERS))
        }
    }
    if (allowPieceMap && !stale && shown.metadataKnown && shown.nativeReviewToken.isNotBlank() &&
        shown.error == null && !shown.stopsAfterCheck && shown.state in setOf(
            io.github.gamesbyian.chunks.engine.LocalTransferState.DOWNLOADING,
            io.github.gamesbyian.chunks.engine.LocalTransferState.FINISHED,
            io.github.gamesbyian.chunks.engine.LocalTransferState.SEEDING))
        LocalPieceMapPanel(shown, engine)
    InSection(DetailsSection.NOTES) {
        LocalCompletionNoticePanel(shown, current = !stale && allowPieceMap) {
            engine()?.observeCompletion(infoHash, shown.nativeReviewToken)
        }
    }
    if (!stale && shown.metadataKnown) InSection(DetailsSection.STORAGE) {
        if (shown.progressPpm == 1_000_000) LocalLibraryCopyPanel(shown)
        if (shown.error == null) LocalFolderDeliveryPanel(shown)
    }
}

/** The job's engine-reported folder, read off the UI thread; null until known. */
@Composable
private fun savePathOf(infoHash: String, engine: () -> LocalDetailsPort?): String? {
    var path by remember(infoHash) { mutableStateOf<String?>(null) }
    LaunchedEffect(infoHash) {
        path = withContext(Dispatchers.IO) { runCatching { engine()?.status(infoHash)?.savePath }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
    }
    return path
}

@Composable
internal fun LocalDetailsRemove(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: ((LocalDetailsPort) -> String?) -> Unit,
    expected: UnifiedTransferObservation? = null
) {
    val fullReview = expected?.takeIf { it.key.identity.v2 != null }
    // The exact identity shown in the confirmation is the identity removed.
    var reviewed by remember(infoHash) { mutableStateOf<LocalTransferStatus?>(null) }
    var dataReview by remember(infoHash) { mutableStateOf<LocalDeleteDataPreview?>(null) }
    var reading by remember(infoHash) { mutableStateOf(false) }
    var problem by remember(infoHash) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val shown = reviewed
    if (shown == null) {
        val openReview = {
                reading = true
                problem = null
                scope.launch {
                    val port = withContext(Dispatchers.IO) { engine() }
                    val status = if (port == null) null
                        else withContext(Dispatchers.IO) {
                            try { port.reviewedStatus(infoHash, expected) }
                            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                            catch (_: Exception) { null }
                        }
                    dataReview = if (status != null && port != null && status.metadataKnown && status.infoHash.length == 40) {
                        withContext(Dispatchers.IO) {
                            try {
                                port.previewDeleteWithData(status)
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                LocalDeleteDataPreview.Blocked(tr("common.payload_backing_could_not_be_reviewed",
                                    "Payload backing could not be reviewed"))
                            }
                        }
                    } else null
                    reviewed = status
                    problem = when {
                        port == null -> LocalDetailsRuns.ENGINE_UNAVAILABLE
                        status == null -> tr("local_details_operations.this_transfers_current_identity_could_not_be",
                            "This transfer's current identity could not be read. Nothing was removed.")
                        else -> null
                    }
                    reading = false
                }
                Unit
            }
        OutlinedButton(
            onClick = openReview,
            enabled = !locked && !reading,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_REMOVE)
        ) { Text(tr("local_details_operations.remove_from_this_device", "Remove from this device…")) }
        problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        return
    }
    Text(tr("local_details_operations.remove_from_this_device_2", "Remove from this device: {shownName}", shown.name), style = MaterialTheme.typography.titleSmall)
    Text(tr("local_details_operations.infohash", "Infohash: {storedIdentity}", (fullReview?.key?.storedIdentity() ?: shown.infoHash)), style = MaterialTheme.typography.bodySmall)
    Text(tr("common.current_folder", "Current folder: {savePath}", shown.savePath), style = MaterialTheme.typography.bodySmall)
    Text(tr("local_details_operations.keeping_data_stops_this_torrent_in_chunks",
        "Keeping data stops this torrent in Chunks but leaves downloaded files in their current folder."),
        style = MaterialTheme.typography.bodyMedium)
    LocalTransferConfirmationActions(
        confirmLabel = tr("common.remove_transfer_keep_data", "Remove transfer, keep data"),
        cancelLabel = tr("common.cancel", "Cancel"),
        colors = RemovalColours.button(files = false),
        enabled = !locked,
        onConfirm = {
            reviewed = null
            change { port ->
                val acknowledged = runCatching {
                    if (fullReview != null) port.removeVerifiedKeepingData(shown)
                    else port.removeKeepingDataIfMatching(shown.infoHash, shown.name, shown.savePath, shown.nativeReviewToken)
                }.getOrNull()
                val stillListed = runCatching {
                    if (fullReview != null) port.exactV2Status(fullReview.key.identity) != null
                    else port.status(shown.infoHash) != null
                }.getOrNull()
                localRemoveReadbackFeedback(acknowledged, stillListed)
                    ?: tr("local_details_operations.removed_from_this_device_downloaded_files_were",
                        "Removed from this device. Downloaded files were kept.")
            }
        },
        onCancel = { reviewed = null })
    LocalRemoveArchiveCleanup(shown.infoHash, locked, engine)
    // A small, stopped and complete pure v2 transfer can be compared byte by byte before its files are deleted.
    if (fullReview != null && fullReview.key.identity.v1 == null && shown.stopped && shown.progressPpm == 1_000_000 &&
        shown.wantedBytes in 1..io.github.gamesbyian.chunks.engine.LocalVerifiedDeletion.MAX_BYTES &&
        (dataReview as? LocalDeleteDataPreview.Reviewed)?.fileCount?.let {
            it <= io.github.gamesbyian.chunks.engine.LocalVerifiedDeletion.MAX_FILES } != false) {
        VerifiedFileDeletionReview(shown, locked, engine) { reviewed = null }
        return
    }
    val dataRemovable = dataReview is LocalDeleteDataPreview.Reviewed
    val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    OutlinedButton(
        onClick = { confirmSensitive(tr("common.delete_this_transfers_files", "Delete this transfer's files")) {
            reviewed = null
            LocalDetailsRuns.run(infoHash, fullReview?.key?.storedIdentity() ?: infoHash) {
                val port = engine() ?: return@run LocalDetailsRuns.ENGINE_UNAVAILABLE
                val receipt = runCatching {
                    if (fullReview != null) port.removeFullIdentityWithData(shown)
                    else port.removeWithDataIfMatching(shown.infoHash, shown.name, shown.savePath, shown.nativeReviewToken)
                }.getOrElse { LocalDeleteDataReceipt(LocalDeleteDataDispatch.UNCERTAIN) }
                localDeleteDataFeedback(receipt, receipt.awaitReadback())
            }
        } },
        enabled = !locked && dataRemovable,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA)
    ) { Text(if (dataRemovable) tr("common.remove_transfer_and_data", "Remove transfer and data") else tr("common.remove_transfer_and_data_unavailable",
        "Remove transfer and data (unavailable)")) }
    Text(localDeleteBackingText(dataReview), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun VerifiedFileDeletionReview(
    shown: LocalTransferStatus, locked: Boolean, engine: () -> LocalDetailsPort?, dismiss: () -> Unit
) {
    val identity = shown.verifiedV2Identity ?: return
    val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var blocked by remember { mutableStateOf(false) }
    var approval by remember { mutableStateOf<LocalVerifiedDeletion?>(null) }
    var space by remember { mutableStateOf<Long?>(null) }
    val checked = approval
    if (checked == null) {
        Text(tr("local_details_operations.to_delete_data_stop_the_transfer_and",
            "To delete data, stop the transfer and verify up to 32 original files totaling up to 8 MiB. Shared or reattached files " +
            "are excluded."))
        OutlinedButton(enabled = !locked && !reading && shown.stopped, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            onClick = {
                reading = true
                scope.launch {
                    try {
                        val found = withContext(Dispatchers.IO) { engine()?.reviewVerifiedDeletion(shown)?.let { review ->
                            review to LocalDeleteSpace.allocated(review.scope.files.map { java.io.File(it.path) }) } }
                        space = found?.second
                        approval = found?.first
                        blocked = approval == null
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        blocked = true
                    } finally { reading = false }
                }
            }) { Text(if (reading) tr("local_details_operations.checking_file", "Checking file…") else tr("local_details_operations.check_file_for_deletion", "Check file for deletion")) }
        if (blocked) Text(tr("local_details_operations.could_not_verify_the_file_its_location",
            "Could not verify the file, its location and exclusive ownership. Nothing was deleted."))
        return
    }
    val multiple = checked.scope.files.size > 1
    if (multiple) {
        Text(tr("local_details_operations.permanently_delete_all_files_bytes_and_remove",
            "Permanently delete all {filesCount} files ({scopeBytes} bytes) and remove this transfer? This includes matching files " +
            "already here before Add. This cannot be undone. {space}",
            checked.scope.files.size, checked.scope.bytes, LocalDeleteSpace.describe(space)))
        checked.scope.files.forEach { Text(tr("local_details_operations.bytes", "{path} · {bytes} bytes", it.path, it.bytes)) }
    } else Text(tr("local_details_operations.permanently_delete_bytes_and_remove_this_transfer",
        "Permanently delete {path} ({scopeBytes} bytes) and remove this transfer? This also deletes a matching file that was already " +
        "here before Add. This cannot be undone. {space}",
        checked.scope.files.single().path, checked.scope.bytes, LocalDeleteSpace.describe(space)))
    Button(enabled = !locked, colors = RemovalColours.button(files = true), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .testTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA), onClick = { confirmSensitive(tr("common.delete_this_transfers_files",
            "Delete this transfer's files")) {
            dismiss()
            LocalDetailsRuns.run(requireNotNull(identity.v2)) {
                val port = engine() ?: return@run LocalDetailsRuns.ENGINE_UNAVAILABLE
                val receipt = try { port.removeVerifiedPayload(shown, checked) }
                    catch (_: Exception) { LocalDeleteDataReceipt(LocalDeleteDataDispatch.UNCERTAIN) }
                val readback = receipt.awaitReadback()
                if (readback == LocalDeleteDataReadback.ABSENT &&
                    runCatching { port.exactV2Status(identity) == null }.getOrDefault(false).not())
                    if (multiple) tr("local_details_operations.the_files_are_absent_transfer_removal_is",
                        "The files are absent. Transfer removal is unconfirmed. Refresh before any further action.")
                    else tr("local_details_operations.the_file_is_absent_transfer_removal_is",
                        "The file is absent. Transfer removal is unconfirmed. Refresh before any further action.")
                else localDeleteDataFeedback(receipt, readback)
            }
        } }) { Text(if (multiple) tr("local_details_operations.remove_transfer_and_permanently_delete_all_listed",
            "Remove transfer and permanently delete all listed files") else tr("local_details_operations.remove_transfer_and_permanently_delete_file",
            "Remove transfer and permanently delete file")) }
}

internal fun localDeleteBackingText(observation: LocalDeleteDataPreview?): String =
    when (observation) {
        is LocalDeleteDataPreview.Blocked -> tr("local_details_operations.you_can_remove_the_transfer_and_keep",
            "{reason}. You can remove the transfer and keep its data.",
            observation.reason)
        is LocalDeleteDataPreview.Reviewed -> tr("local_details_operations.reviewed_torrent_file_paths_for_shared_backing",
            "Reviewed {fileCount} torrent file paths for shared backing. {allocatedBytes} This device stops sharing them. This " +
            "deletes the torrent's files in this folder, including matching files that were already there before Add. Unrelated files " +
            "are kept. This cannot be undone. Chunks checks the result.",
            observation.fileCount, LocalDeleteSpace.describe(observation.allocatedBytes))
        null -> tr("local_details_operations.delete_data_is_unavailable_for_this_transfer",
            "Delete-data is unavailable for this transfer while its file mapping or inventory cannot be verified. Keeping data " +
            "remains available.")
    }

// One wording for the device screen and canonical Details.

internal fun localDeleteDataFeedback(receipt: LocalDeleteDataReceipt, readback: LocalDeleteDataReadback): String =
    when (receipt.dispatch) {
        LocalDeleteDataDispatch.REFUSED ->
            tr("local_details_operations.deletion_was_not_requested",
                "Deletion was not requested: {reason}",
                (receipt.reason ?: tr("local_details_operations.the_transfer_or_its_destination_needs_fresh",
                "The transfer or its destination needs fresh review.")))
        LocalDeleteDataDispatch.NOT_FOUND ->
            tr("local_details_operations.deletion_was_not_requested_this_transfer_is",
                "Deletion was not requested: this transfer is no longer in the local device engine.")
        LocalDeleteDataDispatch.REQUESTED, LocalDeleteDataDispatch.UNCERTAIN -> when (readback) {
            LocalDeleteDataReadback.ABSENT ->
                tr("local_details_operations.verified_the_reviewed_transfer_was_removed_native",
                    "Verified: the reviewed transfer was removed, native deletion completed and all its exact payload files are " +
                    "absent. Unrelated folder contents were not requested for deletion.{receipt}",
                    LocalDeleteSpace.result(receipt)?.let { "\n$it" }.orEmpty())
            LocalDeleteDataReadback.STILL_PRESENT ->
                tr("local_details_operations.native_deletion_finished_but_at_least_one",
                    "Native deletion finished but at least one reviewed payload file remains. The operation is incomplete. Recheck " +
                    "the folder before any new action.")
            LocalDeleteDataReadback.NATIVE_FAILED ->
                tr("local_details_operations.native_deletion_failed_no_retry_was_sent",
                    "Native deletion failed. No retry was sent; inspect the remaining files and transfer state before trying again.")
            LocalDeleteDataReadback.UNAVAILABLE ->
                tr("local_details_operations.deletion_outcome_is_still_uncertain_the_transfer",
                    "Deletion outcome is still uncertain. The transfer may already be removed. No automatic retry will be sent; " +
                    "refresh the folder and engine state before acting.")
        }
    }

internal fun localFileWantedFeedback(outcome: LocalCommandOutcome): String? = when (outcome) {
    LocalCommandOutcome.VERIFIED -> null
    LocalCommandOutcome.REFUSED -> tr("local_details_operations.file_selection_was_refused_inspect_the_transfer",
        "File selection was refused. Inspect the transfer before changing files.")
    LocalCommandOutcome.NOT_FOUND -> tr("local_details_operations.this_transfer_or_file_is_no_longer",
        "This transfer or file is no longer available.")
    LocalCommandOutcome.UNCERTAIN -> tr("local_details_operations.file_selection_is_unconfirmed_wait_for_fresh",
        "File selection is unconfirmed. Wait for fresh status before trying again.")
}

internal fun localFilePriorityFeedback(outcome: LocalFileBatchOutcome): String = when (outcome) {
    LocalFileBatchOutcome.VERIFIED -> tr("local_details_operations.native_file_download_priority_verified_no_downloaded",
        "Native file download priority verified. No downloaded data was deleted.")
    LocalFileBatchOutcome.UNCHANGED -> tr("local_details_operations.this_file_already_has_that_priority_nothing",
        "This file already has that priority. Nothing changed.")
    LocalFileBatchOutcome.STALE_REVIEW -> tr("local_details_operations.file_identity_or_priority_changed_during_review",
        "File identity or priority changed during review. Refresh files first.")
    LocalFileBatchOutcome.NOT_FOUND -> tr("local_details_operations.the_target_file_or_transfer_was_not",
        "The target file or transfer was not found.")
    LocalFileBatchOutcome.UNCERTAIN -> tr("local_details_operations.native_file_priority_change_not_confirmed_refresh",
        "Native file priority change not confirmed. Refresh status before another change.")
}

internal fun localFileBatchFeedback(outcome: LocalFileBatchOutcome): String = when (outcome) {
    LocalFileBatchOutcome.VERIFIED -> tr("local_details_operations.page_level_file_selection_verified_previously_downloaded",
        "Page-level file selection verified. Previously downloaded bytes were kept.")
    LocalFileBatchOutcome.UNCHANGED -> tr("local_details_operations.the_selected_files_already_have_that_priority",
        "The selected files already have that priority. Nothing was changed.")
    LocalFileBatchOutcome.STALE_REVIEW -> tr("local_details_operations.file_selection_changed_since_review_no_batch",
        "File selection changed since review. No batch write was submitted; refresh the file list.")
    LocalFileBatchOutcome.NOT_FOUND -> tr("local_details_operations.torrent_metadata_unavailable_no_file_batch_was",
        "Torrent metadata unavailable. No file batch was submitted.")
    LocalFileBatchOutcome.UNCERTAIN -> tr("local_details_operations.batch_selection_outcome_uncertain_some_priorities_may",
        "Batch selection outcome uncertain: some priorities may have changed. Wait for fresh file readback before considering another " +
        "action.")
}

internal fun localEpisodeFocusFeedback(outcome: LocalFileBatchOutcome?): String = when (outcome) {
    null -> tr("local_details_operations.one_time_focus_needs_finish_in_order",
        "One-time focus needs Finish in Order to be off and idle. No priorities changed.")
    LocalFileBatchOutcome.VERIFIED ->
        tr("local_details_operations.episode_first_priorities_verified_the_first_unfinished",
            "Episode-first priorities verified. The first unfinished episode is High; later episodes receive background priority. " +
            "This is a one-time focus, not automatic completion scheduling.")
    LocalFileBatchOutcome.UNCHANGED -> tr("local_details_operations.episodes_already_have_this_focus_no_priorities",
        "Episodes already have this focus. No priorities changed.")
    LocalFileBatchOutcome.STALE_REVIEW -> tr("local_details_operations.episode_files_or_priorities_changed_refresh_the",
        "Episode files or priorities changed. Refresh the file list and review the order again.")
    LocalFileBatchOutcome.NOT_FOUND -> tr("local_details_operations.transfer_is_no_longer_available_on_the",
        "Transfer is no longer available on the local device.")
    LocalFileBatchOutcome.UNCERTAIN -> tr("local_details_operations.some_episode_priorities_may_have_changed_refresh",
        "Some episode priorities may have changed. Refresh the exact file list before taking another action; no automatic retry.")
}
