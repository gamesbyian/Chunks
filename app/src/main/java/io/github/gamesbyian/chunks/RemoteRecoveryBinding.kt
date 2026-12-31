package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import io.github.gamesbyian.chunks.rpc.RTorrentFolder
import io.github.gamesbyian.chunks.rpc.RTorrentFolderEditor
import io.github.gamesbyian.chunks.rpc.RTorrentPieceStates
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteHashRecheckOutcome
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.TimeSource
import io.github.gamesbyian.chunks.l10n.tr

internal data class RecoveryRegistration(val directory: String, val multiFile: Boolean, val witness: Any)

internal interface RemoteRecoveryBinding {
    val engineName: String
    val definition: suspend () -> ByteArray?
    suspend fun stopped(multiFile: Boolean, name: String): RecoveryRegistration?
    fun layoutMatches(registration: RecoveryRegistration, name: String, layout: List<Pair<List<String>, Long>>): Boolean = true
    suspend fun restore(old: RecoveryRegistration, folder: String, pieces: Int, missing: List<String>, start: Boolean,
                        authorized: () -> Boolean, progress: (String) -> Unit): RemoteMovedFileRecovery.RestoreResult
}

internal class RTorrentRecoveryBinding(private val remote: RTorrentRemote, private val row: RemoteTransfer) : RemoteRecoveryBinding {
    private val editor = RTorrentFolderEditor(remote, row)
    override val engineName = "rTorrent"
    override val definition: suspend () -> ByteArray? = { remote.readOriginalMetainfo(row.hash) }

    override suspend fun stopped(multiFile: Boolean, name: String): RecoveryRegistration? {
        if (remote.version() !in RTorrentPieceStates.versions) return null
        val current = editor.read()?.takeIf { it.stopped && it.multiFile == multiFile } ?: return null
        return RecoveryRegistration(current.directory, current.multiFile, current)
    }

    override suspend fun restore(old: RecoveryRegistration, folder: String, pieces: Int, missing: List<String>, start: Boolean,
                                 authorized: () -> Boolean, progress: (String) -> Unit): RemoteMovedFileRecovery.RestoreResult {
        val reviewed = old.witness as RTorrentFolder
        // A stopped rTorrent job can still be open after a previous check. Its directory setter refuses then.
        if (!authorized() || editor.read() != reviewed) return RemoteMovedFileRecovery.RestoreResult(tr("common.the_stopped_transfer_changed_search_again",
            "The stopped transfer changed. Search again."))
        when (remote.call("d.is_open", listOf(row.hash))) {
            0L -> Unit
            1L -> {
                if (!authorized() || editor.read() != reviewed) return RemoteMovedFileRecovery.RestoreResult(tr("common.the_stopped_transfer_changed_search_again",
                    "The stopped transfer changed. Search again."))
                progress(tr("remote_recovery_binding.closing_the_stopped_transfer_before_changing_its",
                    "Closing the stopped transfer before changing its folder"))
                if (remote.setStarted(row.hash, false) != LifecycleOutcome.Verified(false) ||
                    editor.read() != reviewed || remote.call("d.is_open", listOf(row.hash)) != 0L)
                    return RemoteMovedFileRecovery.RestoreResult(tr("remote_recovery_binding.could_not_confirm_that_the_stopped_transfer",
                        "Could not confirm that the stopped transfer closed. Refresh before trying again."))
            }
            else -> return RemoteMovedFileRecovery.RestoreResult(tr("remote_recovery_binding.could_not_read_the_stopped_transfers_open",
                "Could not read the stopped transfer’s open state. Refresh before trying again."))
        }
        progress(tr("common.updating_the_transfers_folder", "Updating the transfer’s folder"))
        val moved = when (val result = editor.set(reviewed, folder, recovery = true, authorized = authorized)) {
            is SettingEditOutcome.Verified -> result.observed
            is SettingEditOutcome.Refused -> return RemoteMovedFileRecovery.RestoreResult(result.reason)
            is SettingEditOutcome.ChangedSinceReview -> return RemoteMovedFileRecovery.RestoreResult(tr("remote_recovery_binding.the_transfer_changed_search_again",
                "The transfer changed. Search again."))
            else -> return RemoteMovedFileRecovery.RestoreResult(tr("common.folder_change_unconfirmed_refresh_the_transfer_before",
                "Folder change unconfirmed. Refresh the transfer before taking further action."))
        }
        if (!authorized()) return RemoteMovedFileRecovery.RestoreResult(tr("remote_recovery_binding.folder_changed_file_verification_was_interrupted",
            "Folder changed. File verification was interrupted."))
        // The new directory must have invalidated the old hash check before an idle bitfield can prove anything.
        val unchecked = remote.call("d.is_hash_checked", listOf(row.hash)) == 0L
        progress(tr("remote_recovery_binding.waiting_for_rtorrent_to_verify_the_files", "Waiting for rTorrent to verify the files"))
        if (!authorized()) return RemoteMovedFileRecovery.RestoreResult(tr("remote_recovery_binding.folder_changed_file_access_permission_ended_before",
            "Folder changed. File-access permission ended before recheck."))
        val submitted = remote.requestHashRecheck(row.hash, row.name, moved.directory)
        if (submitted is RemoteHashRecheckOutcome.Uncertain)
            return RemoteMovedFileRecovery.RestoreResult(tr("remote_recovery_binding.folder_changed_recheck_outcome_is_uncertain_inspect",
                "Folder changed. Recheck outcome is uncertain. Inspect Recheck status before starting."))
        val verified = awaitVerifiedMap(moved, pieces, missing.isEmpty(), authorized,
            unchecked || submitted is RemoteHashRecheckOutcome.HashingObserved, progress)
        if (verified == null) return RemoteMovedFileRecovery.RestoreResult(tr("common.folder_changed_verification_is_unconfirmed_check_the",
            "Folder changed. Verification is unconfirmed. Check the transfer before starting."))
        if (!authorized()) return RemoteMovedFileRecovery.RestoreResult(tr("common.file_access_permission_ended_refresh_before_starting",
            "File-access permission ended. Refresh before starting."))
        if (missing.isNotEmpty()) return RemoteMovedFileRecovery.RestoreResult(
            tr("remote_recovery_binding.partial_restore_kept_stopped_rtorrent_verified_pieces",
                "Partial restore kept stopped. rTorrent verified {verified} pieces. Still missing or unverified: " +
                "{missing}{missingCount, select, yes { and others.} other {.}}",
                verified, missing.take(8).joinToString(), missing.size > 8), partial = true)
        if (!start) return RemoteMovedFileRecovery.RestoreResult(tr("common.files_verified_transfer_kept_stopped",
            "Files verified. Transfer kept stopped."), complete = true)
        if (!authorized() || remote.transferFolder(row) != moved || !authorized())
            return RemoteMovedFileRecovery.RestoreResult(tr("common.files_verified_start_permission_or_registration_changed",
                "Files verified. Start permission or registration changed."))
        return when (remote.setStarted(row.hash, true)) {
            LifecycleOutcome.Verified(true) -> RemoteMovedFileRecovery.RestoreResult(tr("common.files_verified_and_transfer_started",
                "Files verified and transfer started."), complete = true)
            else -> RemoteMovedFileRecovery.RestoreResult(tr("common.files_verified_start_is_unconfirmed_refresh_before",
                "Files verified. Start is unconfirmed. Refresh before taking further action."))
        }
    }

    private suspend fun awaitVerifiedMap(moved: RTorrentFolder, pieces: Int, complete: Boolean, authorized: () -> Boolean,
                                         freshBitfield: Boolean, progress: (String) -> Unit): Int? {
        var witnessed = freshBitfield
        val watch = RecoveryVerificationWatch(progress)
        while (authorized()) {
            currentCoroutineContext().ensureActive()
            when (remote.observeHashRecheck(row.hash, row.name, moved.directory)) {
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.Checking -> {
                    witnessed = true
                    watch.checking()
                }
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.Queued -> watch.queued()
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.NotChecking -> {
                    if (witnessed && remote.transferFolder(row) == moved) {
                        val map = remote.readPieceMap(row.hash)
                        if (map != null && remote.transferFolder(row) == moved) {
                            val downloaded = map.ranges.sumOf { it.downloaded }
                            return downloaded.takeIf { it == pieces && (!complete || map.pieceCount == pieces) }
                        }
                    }
                    if (!watch.awaitingEvidence()) return null
                }
                else -> return null
            }
            delay(750)
        }
        return null
    }

}

/** Bound time without check evidence, rather than the duration of an actual native check. */
internal class RecoveryVerificationWatch(private val progress: (String) -> Unit,
                                         private val clock: TimeSource = TimeSource.Monotonic) {
    private var lastActive = clock.markNow()
    private var lastMessage: String? = null

    fun queued() {
        lastActive = clock.markNow()
        report(tr("remote_recovery_binding.queued_on_the_client", "Queued on the client"))
    }

    fun checking() {
        lastActive = clock.markNow()
        report(tr("remote_recovery_binding.files_are_being_checked_on_the_client", "Files are being checked on the client"))
    }

    fun awaitingEvidence(): Boolean {
        report(tr("remote_recovery_binding.waiting_for_the_client_to_report_a", "Waiting for the client to report a fresh check"))
        return lastActive.elapsedNow().inWholeSeconds < 10
    }

    private fun report(message: String) {
        if (lastMessage == message) return
        lastMessage = message
        progress(PREFIX + message)
    }

    companion object { const val PREFIX = "Verification: " }
}
