package io.github.gamesbyian.chunks.add

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import android.content.ContentResolver
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.AddSourceOccupancy
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.ExternalAddSource
import io.github.gamesbyian.chunks.ExternalIntakeDelivery
import io.github.gamesbyian.chunks.IncomingDocumentSelectionWitness
import io.github.gamesbyian.chunks.LocalAddAttemptOwner
import io.github.gamesbyian.chunks.PendingLocalAdd
import io.github.gamesbyian.chunks.RemoteAddSession
import io.github.gamesbyian.chunks.RemoteSessionOwner
import io.github.gamesbyian.chunks.Section
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.UniversalAddRouteTarget
import io.github.gamesbyian.chunks.canCloseRemoteAddReview
import io.github.gamesbyian.chunks.intakeTrace
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.remoteReview
import io.github.gamesbyian.chunks.shell.AppNavigation
import io.github.gamesbyian.chunks.shouldConsumeReviewedSourceOnExit
import io.github.gamesbyian.chunks.snapshots.SnapshotAddDraft

/**
 * The one Add draft and the ways into and out of it: which client it is for, what happens to a torrent
 * that arrives from Android or another screen while one is already there, and when a finished Add makes
 * room for the next. Everything it remembers lives in [owner] and the signed-in session, so it holds no
 * state of its own and can be built again at any time. Nothing here sends a command to a client.
 */
internal class AddWorkflow(
    private val owner: LocalAddAttemptOwner,
    private val session: RemoteSessionOwner,
    private val navigation: AppNavigation,
    snapshotReview: MutableState<Boolean>,
    private val mayActOnThisDevice: () -> Boolean = {
        TransferPrivacyRuntime.session.mayAct(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    }
) {
    /** The form is reviewing an entry chosen from an inventory snapshot, so routing leaves its target alone. */
    var reviewingSnapshotSource by snapshotReview
        private set

    var destination by owner.addDestination
    val remoteSessions get() = owner.remoteSessions
    private var draft by owner.sourceDraft
    private var reviewedFile by owner.reviewedTorrent
    private var waitingText by owner.pendingSharedMagnet
    private var waitingDocument by owner.pendingSharedDocument
    private var readingDocument by owner.readingSharedDocument
    private var sharedError by owner.sharedTorrentError
    private val account: String get() = session.aliasScope.value
    private val protocolTargetId: String? get() = (destination as? UniversalAddRouteTarget.Protocol)?.profileId

    fun endSnapshotReview() { reviewingSnapshotSource = false }

    /** A recovery review of an earlier request, on this device and without Add's own source handoff. */
    fun reviewOnThisDeviceForRecovery() {
        reviewingSnapshotSource = true
        destination = UniversalAddRouteTarget.Local
        navigation.section = Section.ADD_CHOOSE
    }

    fun chooseProtocolClient(profileId: String) {
        destination = UniversalAddRouteTarget.Protocol(profileId)
        navigation.section = Section.ADD_CHOOSE
    }

    // Switching the target never authorizes or starts an engine operation: the source text, the reviewed
    // metainfo, the account's own Add session, Place and Start all stay where they are.
    fun chooseThisDevice() {
        val remoteReview = account.takeIf {
            it.isNotBlank() && destination == UniversalAddRouteTarget.RTorrent(it) && owner.remoteHandoff == null
        }?.let { owner.remoteSessions.forAccount(it) }
        // The explicit remote file choice may supersede text that remains in
        // its source field. Transfer that chosen file, not the inactive text,
        // into the one local draft. A later text edit revokes the file choice.
        if (owner.session.attemptedTicket == null &&
            remoteReview?.alreadyAttempted == false && remoteReview.useFile &&
            remoteReview.textAtFileSelection == draft &&
            remoteReview.selectedTorrent != null && remoteReview.selectedBytes != null) {
            val bytes = requireNotNull(remoteReview.selectedBytes)
            // Preserve an Android document's original URI/handling authority
            // when this is already the very same reviewed source.
            reviewedFile = remoteReview.selectedLocalReview()
                ?: PendingLocalAdd(requireNotNull(remoteReview.selectedTorrent), bytes.copyOf())
            draft = ""
            remoteReview.textAtFileSelection = ""
        }
        reviewingSnapshotSource = false
        destination = UniversalAddRouteTarget.Local
        navigation.section = Section.ADD_CHOOSE
    }

    /** The signed-in rTorrent account becomes the target. Does nothing without a verified account. */
    fun chooseSignedInClient() {
        if (session.server.value == null || account.isBlank() ||
            RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(account) == null) return
        val remoteReview = owner.remoteSessions.forAccount(account)
        // The person explicitly chose this account's .torrent while the current text
        // was already present (the Add screen's own `.torrent file` choice). A target
        // switch is not a newer source and must not revert that choice to the magnet.
        val fileChosenOverCurrentText = remoteReview.useFile &&
            remoteReview.selectedBytes != null && remoteReview.textAtFileSelection == draft
        if (MagnetDraftCheck.inspect(draft) is MagnetDraftCheck.Valid &&
            !remoteReview.alreadyAttempted && !fileChosenOverCurrentText) {
            owner.clearRemoteHandoff()
            reviewedFile = null
            remoteReview.preferMagnet()
        }
        if (draft.isBlank() && !remoteReview.alreadyAttempted && reviewedFile != null) {
            owner.prepareCurrentReviewForRemote()
        } else if (draft.isNotBlank() && !fileChosenOverCurrentText) {
            remoteReview.preferMagnet()
        }
        destination = UniversalAddRouteTarget.RTorrent(account)
        navigation.section = Section.ADD_CHOOSE
    }

    fun prepareRemoteMagnet(source: String) {
        draft = source
        owner.remoteSessions.selectMagnet(account)
    }

    /**
     * An explicitly chosen .torrent is the newest source and replaces any older typed magnet:
     * Universal Add holds one source, and a stale valid magnet would otherwise make
     * [chooseSignedInClient] discard the document the user just picked.
     */
    fun prepareRemoteTorrent(document: ByteArray, reviewed: PendingLocalAdd? = null): Boolean =
        owner.stageRemoteTorrentHandoff(document, reviewed)

    /**
     * A new explicit Android Share/Open With source after a FULLY VERIFIED Add begins the
     * next Add, exactly like the person's own "Start another Add" / "Review another local
     * Add". Without this, the finished attempt latch hid the new source and the Add action
     * (#1650 follow-up: second Open With reached Add with no usable submit). Pending,
     * uncertain or merely session-confirmed attempts are never released here; they keep
     * their explicit acknowledgement and no write is ever replayed.
     */
    fun releaseVerifiedAttempts() {
        releaseVerifiedLocalAttempt()
        releaseVerifiedAccountAttempt()
        releaseVerifiedProtocolAttempt()
    }

    private fun releaseVerifiedLocalAttempt() {
        val attempt = owner.session
        if (AddSourceOccupancy.localVerifiedAttemptReleasable(
                localSelected = destination == UniversalAddRouteTarget.Local,
                attemptSubmitted = attempt.attemptedTicket != null,
                newReviewedDocumentPresent = reviewedFile?.originalDocument != null,
                originalDocumentDeletionPending = attempt.originalDocument.deletion != null,
                originalDocumentDeleting = attempt.originalDocument.deleting,
                verified = attempt.coordinator.phase == UniversalAddCoordinator.Phase.VERIFIED) &&
            attempt.finishReviewedAttempt()) {
            // The finished source is one shared document: clear both of its halves.
            reviewedFile = null
            owner.clearRemoteHandoff()
        }
    }

    private fun releaseVerifiedAccountAttempt() {
        val remoteDraft = account.takeIf { it.isNotBlank() }?.let { owner.remoteSessions.forAccount(it) }
        if (destination != UniversalAddRouteTarget.RTorrent(account) ||
            remoteDraft == null || !remoteDraft.alreadyAttempted || remoteDraft.submitting ||
            remoteDraft.originalDocumentStatus.deletion != null ||
            remoteDraft.coordinator.phase != UniversalAddCoordinator.Phase.VERIFIED ||
            !canCloseRemoteAddReview(remoteDraft.coordinator.phase, remoteDraft.verifiedHash, remoteDraft.uncertain)) return
        val oldSource = remoteDraft.attemptSource
        val oldDocument = remoteDraft.selectedLocalReview()
        val currentDocument = reviewedFile
        val sameDraft = draft == oldSource && owner.remoteHandoff == null &&
            (currentDocument == null || currentDocument === oldDocument)
        if (remoteDraft.beginNextDraft() && sameDraft) {
            draft = ""
            owner.retireCompletedRemoteReview(oldDocument)
            owner.artworkChoices.onRemoteClient(account).value = true
        }
    }

    private fun releaseVerifiedProtocolAttempt() {
        val protocolId = protocolTargetId ?: return
        val attempt = owner.protocolAttempt
        if (attempt.profileId != protocolId ||
            attempt.coordinator(protocolId).phase != UniversalAddCoordinator.Phase.VERIFIED ||
            attempt.originalDocument.deleting) return
        val sameDraft = attempt.submittedDraftStillSelected(draft, reviewedFile)
        if (attempt.clearSettled(protocolId) && sameDraft) {
            reviewedFile = null
            draft = ""
            owner.artworkChoices.onProtocol(protocolId).value = true
        }
    }

    fun selectedRemoteSession(): RemoteAddSession? {
        val selected = destination as? UniversalAddRouteTarget.RTorrent
        return owner.remoteSessions.existingForAccount(selected?.accountScope ?: account)
    }

    /** An unsubmitted draft or a not-yet-releasable attempt holds a new shared source. */
    fun sourceOccupied(incomingText: String? = null): Boolean {
        val remoteDraft = selectedRemoteSession()
        val protocolId = protocolTargetId
        // A first Android document being read is an occupied draft even
        // before the new .torrent metainfo is visible on the Add form.
        return AddSourceOccupancy.occupied(
            sharedTorrentReading = readingDocument != null,
            draftText = draft, incomingText = incomingText,
            localReviewedFilePresent = reviewedFile != null,
            serverHandoffPresent = owner.remoteHandoff != null,
            remoteFileChosen = remoteDraft?.useFile == true && remoteDraft.selectedBytes != null,
            localAttemptSubmitted = owner.session.attemptedTicket != null,
            remoteAlreadyAttempted = remoteDraft?.alreadyAttempted == true,
            protocolAttemptHeldForSelectedClient =
                protocolId != null && owner.protocolAttempt.profileId == protocolId)
    }

    fun reviewSnapshotSource(source: SnapshotAddDraft): Boolean {
        if (navigation.section != Section.SNAPSHOT_INSPECT || sourceOccupied() || !mayActOnThisDevice() ||
            !owner.stageSnapshotSource(source)) return false
        reviewingSnapshotSource = true
        navigation.section = Section.ADD_CHOOSE
        return true
    }

    fun readSharedDocument(document: ExternalAddSource.TorrentDocument) {
        if (waitingDocument == document) waitingDocument = null
        sharedError = null
        readingDocument = document
    }

    /** External intake adopts one exact delivery; an occupied form holds it for the person to decide. */
    fun acceptDelivery(source: ExternalAddSource) {
        val document = source as? ExternalAddSource.TorrentDocument
        val text = when (source) {
            is ExternalAddSource.Magnet -> source.value
            is ExternalAddSource.TorrentLink -> source.value
            else -> null
        }
        releaseVerifiedAttempts()
        sharedError = null
        waitingDocument = null
        if (document != null) {
            waitingText = null
            if (sourceOccupied()) { waitingDocument = document; intakeTrace("claimed_document_held_occupied") }
            else { readSharedDocument(document); intakeTrace("claimed_document_read_started") }
        } else if (text != null) {
            if (sourceOccupied(incomingText = text)) {
                waitingText = text
                intakeTrace("claimed_magnet_held_occupied")
            } else {
                intakeTrace("claimed_magnet_adopted")
                waitingText = null
                adoptText(text)
            }
        }
        navigation.section = Section.ADD_CHOOSE
    }

    private fun adoptText(text: String) {
        draft = text
        owner.handoff.drop()
        owner.remoteSessions.selectMagnet(account)
    }

    /** A held source goes on once a verified attempt has settled, only if there is no competing draft. */
    fun promoteWaitingSource() {
        val document = waitingDocument
        val text = waitingText
        // An unclaimed delivery (Add or Create) outranks promotion of an
        // already-held source. Read the current owner, not a captured Compose
        // value: a later Android event may have arrived since composition.
        if (owner.incomingDelivery != null || readingDocument != null || (document == null && text == null)) return
        releaseVerifiedAttempts()
        if (sourceOccupied()) return
        waitingDocument = null
        waitingText = null
        sharedError = null
        if (document != null) readSharedDocument(document)
        else if (text != null) adoptText(text)
    }

    /** The person's own replacement of the draft with the waiting source. Keeps the target, Place and Start. */
    fun replaceDraftWithWaitingSource() {
        val document = waitingDocument
        val text = waitingText
        waitingDocument = null
        waitingText = null
        sharedError = null
        if (document != null) {
            readSharedDocument(document)
        } else if (text != null) {
            reviewedFile = null
            owner.clearRemoteHandoff()
            draft = text
            owner.remoteSessions.selectMagnet(account)
        }
    }

    fun keepDraft() {
        waitingDocument = null
        waitingText = null
        sharedError = null
    }

    /**
     * The all-clients list's "add to this device". Only this explicit action hands the waiting source to
     * the local review, which reads an explicitly chosen document under its own privacy gate.
     */
    fun addWaitingToThisDevice(delivery: ExternalIntakeDelivery?) {
        val document = (delivery as? ExternalIntakeDelivery.Add)?.source as? ExternalAddSource.TorrentDocument
        if (document != null && readingDocument == null) {
            if (!owner.claimIncoming(delivery)) return
            readSharedDocument(document)
        } else if (document == null) {
            waitingText?.let { source ->
                owner.handoff.stage(source)
                waitingText = null
            }
        }
        navigation.enteringLocalFromCombined()
        chooseThisDevice()
    }

    /** The all-clients list's "add to the signed-in client". */
    fun addWaitingToSignedInClient(delivery: ExternalIntakeDelivery?) {
        val document = (delivery as? ExternalIntakeDelivery.Add)?.source as? ExternalAddSource.TorrentDocument
        if (document != null && readingDocument == null) {
            if (RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(account) != null) {
                // The same retained reader validates the document and only
                // adopts it if this exact draft hasn't since changed.
                if (!owner.claimIncoming(delivery)) return
                destination = UniversalAddRouteTarget.RTorrent(account)
                readSharedDocument(document)
                navigation.section = Section.ADD_CHOOSE
            } else {
                sharedError = tr("main_activity.this_rtorrent_account_is_no_longer_verified",
                    "This rTorrent account is no longer verified. Reconnect before reviewing this .torrent.")
            }
        } else if (document == null) {
            waitingText?.let { source ->
                prepareRemoteMagnet(source)
                waitingText = null
            }
            chooseSignedInClient()
        }
    }

    /**
     * Android's granted document URI is read only in this process, validated by the bounded 10 MiB
     * bencode intake. A failed or late read keeps the draft that is there and reaches no Add executor.
     */
    suspend fun reviewSharedDocument(
        resolver: ContentResolver, protocolProfiles: List<CombinedReadOnlyProtocolProfile>
    ) {
        val document = readingDocument ?: return
        val witness = IncomingDocumentSelectionWitness(
            text = draft,
            localDocument = reviewedFile,
            remoteHandoff = owner.remoteHandoff?.bytes,
            remoteSession = account.takeIf { it.isNotBlank() }?.let(owner.remoteSessions::forAccount)
        )
        sharedError = null
        var cancelledByLifecycle = false
        try {
            val selected = destination
            val localSelected = selected == UniversalAddRouteTarget.Local
            val qBittorrentSelected = selected is UniversalAddRouteTarget.Protocol &&
                protocolProfiles.any { it.id == selected.profileId && it.addOperations != null &&
                    it.backend == RemoteBackendKind.QBITTORRENT }
            val reviewed = document.review(resolver, localSelected, qBittorrentSelected)
            val currentRemoteDraft = account.takeIf { it.isNotBlank() }?.let(owner.remoteSessions::forAccount)
            if (readingDocument == document && reviewed.preview.infoHashV1 == null &&
                ((!localSelected && !qBittorrentSelected) || destination != selected)) {
                sharedError = tr("main_activity.choose_this_device_or_a_supported_qbittorrent",
                    "Choose This device or a supported qBittorrent client and open the v2 file again. The previous draft was kept.")
            } else if (readingDocument == document && witness.canApply(
                    draft, reviewedFile, owner.remoteHandoff?.bytes, currentRemoteDraft)) {
                owner.adoptSharedDocument(
                    reviewed,
                    forAuthenticatedRemote = destination == UniversalAddRouteTarget.RTorrent(account) &&
                        session.server.value != null &&
                        RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(account) != null
                )
                intakeTrace("document_read_adopted")
            } else if (readingDocument == document) {
                sharedError = tr("main_activity.the_draft_changed_while_reading_the_shared",
                    "The draft changed while reading the shared document. Your newer source was kept.")
                intakeTrace("document_read_draft_changed")
            } else intakeTrace("document_read_superseded")
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // Rotation cancels the old composition's coroutine. The new
            // Activity still owns this RAM-only URI and must get a chance
            // to validate it; cancellation cannot consume that handoff.
            cancelledByLifecycle = true
            intakeTrace("document_read_cancelled")
            throw cancel
        } catch (_: Exception) {
            intakeTrace("document_read_failed")
            if (readingDocument == document) sharedError =
                tr("main_activity.the_shared_torrent_could_not_be_verified",
                    "The shared .torrent could not be verified (maximum 10 MiB). Choose This device or a supported qBittorrent client " +
                    "for v2. The previous draft was kept.")
        } finally {
            if (shouldConsumeReviewedSourceOnExit(
                    isCurrentDocument = readingDocument == document,
                    lifecycleCancelled = cancelledByLifecycle)) {
                readingDocument = null
            }
        }
    }
}
