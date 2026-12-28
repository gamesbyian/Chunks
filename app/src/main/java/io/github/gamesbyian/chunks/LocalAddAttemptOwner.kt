package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.gamesbyian.chunks.create.SharedCreateDocument
import io.github.gamesbyian.chunks.snapshots.SnapshotAddDraft

internal sealed interface ExternalIntakeDelivery {
    class Add(val source: ExternalAddSource) : ExternalIntakeDelivery
    class Create(val request: SharedCreateDocument.Request) : ExternalIntakeDelivery
}

/** One retained source event. Its bytes and original-document authority travel together. */
internal class PreparedRemoteTorrent(bytes: ByteArray, val reviewed: PendingLocalAdd?) {
    val bytes = bytes.copyOf()
    val originalDocument get() = reviewed?.originalDocument
}

internal class LocalAddAttemptOwner : ViewModel() {
    val session = LocalAddAttemptSession()
    // Retain private Add drafts through configuration changes in RAM only.
    // Never serialize magnet passkeys, document bytes or account scope.
    val sourceDraft = mutableStateOf("")
    // The optional Chunks-only label belongs to the single in-RAM Add draft.
    val aliasDraft = mutableStateOf("")
    val transferSearch = UniversalAddNavigationSearch()
    val reviewedTorrent = mutableStateOf<PendingLocalAdd?>(null)
    val pendingSharedMagnet = mutableStateOf<String?>(null)
    val pendingSharedDocument = mutableStateOf<ExternalAddSource.TorrentDocument?>(null)
    val readingSharedDocument = mutableStateOf<ExternalAddSource.TorrentDocument?>(null)
    val artworkChoices = AddArtworkDraftChoices()
    val addDestination = mutableStateOf<UniversalAddRouteTarget>(UniversalAddRouteTarget.Local)
    val routingAutoAppliedFor = mutableStateOf<String?>(null)
    val routingPersonChoiceFor = mutableStateOf<String?>(null)
    val disclosures = UniversalAddDisclosures()
    val sharedTorrentError = mutableStateOf<String?>(null)
    var remoteHandoff by mutableStateOf<PreparedRemoteTorrent?>(null)
        private set
    val remoteSessions = RemoteAddSessions()
    // Only the return to this draft survives rotation. No login job or password.
    val savedAddReconnect = SavedAddProfileReconnect()
    /** The server-job magnet waiting for the Local Add review (RAM only; A2611-02). */
    val handoff = AddHandoffState()
    /** The last verified Add and the exact session it belongs to (RAM only). */
    val postAdd = PostAddFocus()
    // One Transmission/qBittorrent/Deluge Add attempt; RAM only, never persisted.
    val protocolAttempt = ProtocolAddAttempt()
    // One process-only delivery slot. Identical shares are still distinct events.
    var incomingDelivery by mutableStateOf<ExternalIntakeDelivery?>(null)
        private set

    private fun snapshotSlotOccupied() =
        incomingDelivery != null || pendingSharedDocument.value != null || readingSharedDocument.value != null ||
            pendingSharedMagnet.value != null || handoff.staged != null || remoteHandoff != null ||
            sourceDraft.value.isNotBlank() || reviewedTorrent.value != null || aliasDraft.value.isNotBlank() ||
            protocolAttempt.profileId != null || session.attemptedTicket != null ||
            session.originalDocument.deleting || session.originalDocument.deletion != null

    fun stageSnapshotSource(source: SnapshotAddDraft): Boolean = when (source) {
        is SnapshotAddDraft.Definition -> stageSnapshotSource(source.reviewed).also { staged ->
            if (staged) aliasDraft.value = source.alias.orEmpty()
        }
        is SnapshotAddDraft.Magnet -> if (snapshotSlotOccupied()) false else {
            remoteSessions.clearPendingSourceSelection()
            sourceDraft.value = source.link
            aliasDraft.value = source.alias.orEmpty()
            routingPersonChoiceFor.value = source.hash
            addDestination.value = UniversalAddRouteTarget.Local
            true
        }
    }

    /** An archive entry carries no grant to archive or delete the containing snapshot. */
    fun stageSnapshotSource(source: PendingLocalAdd): Boolean {
        if (source.originalDocument != null || source.watchedOrigin != null || source.proposedFiles != null ||
            snapshotSlotOccupied()) return false
        adoptSharedDocument(source, forAuthenticatedRemote = false)
        routingPersonChoiceFor.value = source.preview.routingKey()
        addDestination.value = UniversalAddRouteTarget.Local
        return true
    }

    fun offerAdd(candidate: ExternalAddSource?) {
        if (candidate == null) return
        // The person has gone on to another torrent, and stays with it.
        reveal.cancel()
        // Until a consumer claims this exact event, this slot is its only
        // authority. A second provisional copy in pendingSharedDocument could
        // survive a newer Create delivery and unexpectedly resurface as Add.
        // The retained slot already survives disposal of the earlier reader.
        incomingDelivery = ExternalIntakeDelivery.Add(candidate)
    }

    fun offerCreate(request: SharedCreateDocument.Request) {
        incomingDelivery = ExternalIntakeDelivery.Create(request)
    }

    /** Claim before adopting a captured event. A stale consumer cannot erase a newer share. */
    fun claimIncoming(expected: ExternalIntakeDelivery?): Boolean {
        if (expected == null || incomingDelivery !== expected) return false
        incomingDelivery = null
        return true
    }

    // Create's read-only shared document scan is cancellable on rotation.
    // Retain both the unacknowledged request and an adopted source in RAM,
    // so recreation neither loses a half-read share nor replays a finished one.
    val createReviewRequest = mutableStateOf<ExternalIntakeDelivery.Create?>(null)
    val createSource = mutableStateOf<io.github.gamesbyian.chunks.create.CreateTorrentSource?>(null)
    // The one-shot remote Add and exact readback outlive both the Add route and
    // Activity recreation, but are cancelled when this app-owned ViewModel is
    // finally cleared. No source, account or private tracker enters SavedState.
    // One app-owned Add lifetime spans Local native writes and rTorrent RPC.
    // This never persists an attempted command across process death.
    val addAttemptScope get() = viewModelScope
    // The one app-owned execution/observation owner for every client's Add
    // write and read-only recheck: Local, rTorrent and the protocol clients.
    val attempts = UniversalAddAttemptController(
        // Only the Add of the open form is the person's own; feeds and watched folders use the same controller.
        onSent = { coordinator, ticket -> if (coordinator === openCoordinator()) {
            openOriginal()?.problem = false
            reveal.sent(ticket)
        } },
        onObserved = { reveal.observed(it) }) { viewModelScope }
    /** The one-time way from a verified Add to its card in Transfers. */
    val reveal = AddReveal()

    private fun openCoordinator() = when (val target = addDestination.value) {
        UniversalAddRouteTarget.Local -> session.coordinator
        is UniversalAddRouteTarget.RTorrent -> remoteSessions.existingForAccount(target.accountScope)?.coordinator
        is UniversalAddRouteTarget.Protocol -> protocolAttempt.coordinator(target.profileId)
    }

    private fun openOriginal() = when (val target = addDestination.value) {
        UniversalAddRouteTarget.Local -> session.originalDocument
        is UniversalAddRouteTarget.RTorrent -> remoteSessions.existingForAccount(target.accountScope)?.originalDocumentStatus
        is UniversalAddRouteTarget.Protocol -> protocolAttempt.originalDocument
    }

    /** Nothing about this client's last Add is still running, asked or worth reading in Add itself. */
    fun addFinished(environment: io.github.gamesbyian.chunks.model.EnvironmentId): Boolean {
        val original = openOriginal() ?: return false
        if (attempts.isSubmitting(environment) || original.deletion != null || original.deleting || original.problem) return false
        return when (val target = addDestination.value) {
            UniversalAddRouteTarget.Local -> !session.working && !session.attention
            is UniversalAddRouteTarget.RTorrent -> remoteSessions.existingForAccount(target.accountScope)?.submitting == false
            is UniversalAddRouteTarget.Protocol -> !protocolAttempt.busy
        }
    }

    /**
     * Stage exactly one explicitly chosen remote review source. Only the current
     * reviewed Android document may carry original-document handling authority;
     * a transfer export or archive entry has none, even for byte-identical metainfo.
     * Refuse a stale reviewed-source callback before changing any draft.
     */
    fun stageRemoteTorrentHandoff(bytes: ByteArray, reviewed: PendingLocalAdd?): Boolean {
        // Do not discard a source that a retained Local attempt or its original
        // document handling still owns. Finish that review explicitly first.
        if ((session.attemptedTicket != null && reviewedTorrent.value != null) ||
            session.originalDocument.deleting || session.originalDocument.deletion != null) return false
        if (reviewed != null &&
            (reviewedTorrent.value !== reviewed || !reviewed.stillMatchesReviewedSource(bytes) ||
                !reviewed.stillMatchesReviewedSource(reviewed.bytes))) return false
        remoteSessions.clearPendingSourceSelection()
        sourceDraft.value = ""
        if (reviewed == null) reviewedTorrent.value = null
        remoteHandoff = PreparedRemoteTorrent(bytes, reviewed)
        return true
    }

    /** Redirect the current review as a whole, with no new document grant or Add authority. */
    fun prepareCurrentReviewForRemote() {
        val reviewed = reviewedTorrent.value ?: return
        if (remoteHandoff?.reviewed !== reviewed && reviewed.stillMatchesReviewedSource(reviewed.bytes)) {
            remoteHandoff = PreparedRemoteTorrent(reviewed.bytes, reviewed)
        }
    }

    fun claimRemoteHandoff(expected: PreparedRemoteTorrent?): Boolean {
        if (expected == null || remoteHandoff !== expected) return false
        clearRemoteHandoff()
        return expected.reviewed === reviewedTorrent.value
    }

    fun clearRemoteHandoff() { remoteHandoff = null }

    fun adoptSharedDocument(reviewed: PendingLocalAdd, forAuthenticatedRemote: Boolean) {
        reviewedTorrent.value = reviewed
        remoteHandoff = if (forAuthenticatedRemote) PreparedRemoteTorrent(reviewed.bytes, reviewed) else null
        sourceDraft.value = ""
        remoteSessions.clearPendingSourceSelection()
    }

    fun retireCompletedRemoteReview(completed: PendingLocalAdd?) {
        if (completed == null) return
        if (reviewedTorrent.value === completed) reviewedTorrent.value = null
        if (remoteHandoff?.reviewed === completed) clearRemoteHandoff()
    }

    fun hasDocumentReview(): Boolean =
        (incomingDelivery as? ExternalIntakeDelivery.Add)?.source is ExternalAddSource.TorrentDocument ||
            pendingSharedDocument.value != null ||
            readingSharedDocument.value != null || reviewedTorrent.value?.originalDocument != null
}

internal fun io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview.routingKey(): String? =
    v2InfoHash?.let { "$infoHashV1/$it" } ?: infoHashV1
