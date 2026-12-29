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
import kotlinx.coroutines.withTimeoutOrNull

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
        if (!authorized() || editor.read() != reviewed) return RemoteMovedFileRecovery.RestoreResult("The stopped transfer changed. Search again.")
        when (remote.call("d.is_open", listOf(row.hash))) {
            0L -> Unit
            1L -> {
                if (!authorized() || editor.read() != reviewed) return RemoteMovedFileRecovery.RestoreResult("The stopped transfer changed. Search again.")
                progress("Closing the stopped transfer before changing its folder")
                if (remote.setStarted(row.hash, false) != LifecycleOutcome.Verified(false) ||
                    editor.read() != reviewed || remote.call("d.is_open", listOf(row.hash)) != 0L)
                    return RemoteMovedFileRecovery.RestoreResult("Could not confirm that the stopped transfer closed. Refresh before trying again.")
            }
            else -> return RemoteMovedFileRecovery.RestoreResult("Could not read the stopped transfer’s open state. Refresh before trying again.")
        }
        progress("Updating the transfer’s folder")
        val moved = when (val result = editor.set(reviewed, folder, recovery = true, authorized = authorized)) {
            is SettingEditOutcome.Verified -> result.observed
            is SettingEditOutcome.Refused -> return RemoteMovedFileRecovery.RestoreResult(result.reason)
            is SettingEditOutcome.ChangedSinceReview -> return RemoteMovedFileRecovery.RestoreResult("The transfer changed. Search again.")
            else -> return RemoteMovedFileRecovery.RestoreResult("Folder change unconfirmed. Refresh the transfer before taking further action.")
        }
        if (!authorized()) return RemoteMovedFileRecovery.RestoreResult("Folder changed. File verification was interrupted.")
        // The new directory must have invalidated the old hash check before an idle bitfield can prove anything.
        val unchecked = remote.call("d.is_hash_checked", listOf(row.hash)) == 0L
        progress("Waiting for rTorrent to verify the files")
        if (!authorized()) return RemoteMovedFileRecovery.RestoreResult("Folder changed. File-access permission ended before recheck.")
        val submitted = remote.requestHashRecheck(row.hash, row.name, moved.directory)
        if (submitted is RemoteHashRecheckOutcome.Uncertain)
            return RemoteMovedFileRecovery.RestoreResult("Folder changed. Recheck outcome is uncertain. Inspect Recheck status before starting.")
        val verified = withTimeoutOrNull(120_000) {
            awaitVerifiedMap(moved, pieces, missing.isEmpty(), authorized,
                unchecked || submitted is RemoteHashRecheckOutcome.HashingObserved)
        }
        if (verified == null) return RemoteMovedFileRecovery.RestoreResult("Folder changed. Verification is unconfirmed. Check the transfer before starting.")
        if (!authorized()) return RemoteMovedFileRecovery.RestoreResult("File-access permission ended. Refresh before starting.")
        if (missing.isNotEmpty()) return RemoteMovedFileRecovery.RestoreResult(
            "Partial restore kept stopped. rTorrent verified $verified pieces. Still missing or unverified: " +
                missing.take(8).joinToString() + if (missing.size > 8) " and others." else ".")
        if (!start) return RemoteMovedFileRecovery.RestoreResult("Files verified. Transfer kept stopped.", complete = true)
        if (!authorized() || remote.transferFolder(row) != moved) return RemoteMovedFileRecovery.RestoreResult("Files verified. Start permission or registration changed.")
        return when (remote.setStarted(row.hash, true)) {
            LifecycleOutcome.Verified(true) -> RemoteMovedFileRecovery.RestoreResult("Files verified and transfer started.", complete = true)
            else -> RemoteMovedFileRecovery.RestoreResult("Files verified. Start is unconfirmed. Refresh before taking further action.")
        }
    }

    private suspend fun awaitVerifiedMap(moved: RTorrentFolder, pieces: Int, complete: Boolean, authorized: () -> Boolean, freshBitfield: Boolean): Int? {
        var witnessed = freshBitfield
        while (authorized()) {
            currentCoroutineContext().ensureActive()
            when (remote.observeHashRecheck(row.hash, row.name, moved.directory)) {
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.Checking -> witnessed = true
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.Queued -> Unit
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.NotChecking -> {
                    if (witnessed && remote.transferFolder(row) == moved) {
                        val map = remote.readPieceMap(row.hash)
                        if (map != null && remote.transferFolder(row) == moved) {
                            val downloaded = map.ranges.sumOf { it.downloaded }
                            return downloaded.takeIf { it == pieces && (!complete || map.pieceCount == pieces) }
                        }
                    }
                }
                else -> return null
            }
            delay(750)
        }
        return null
    }

}
