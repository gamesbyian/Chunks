package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/** Transmission's move=false changes the existing registration without relocating data. */
internal class TransmissionRecoveryBinding(
    private val client: TransmissionClient,
    private val hash: String,
    private val reportedFolder: String,
    override val definition: suspend () -> ByteArray?
) : RemoteRecoveryBinding {
    override val engineName = "Transmission"

    override suspend fun stopped(multiFile: Boolean, name: String): RecoveryRegistration? {
        val native = client.recoveryState(hash) ?: return null
        if (native.status != 0L || native.directory != reportedFolder || native.name != name ||
            !client.admitsRecovery()) return null
        val effective = if (multiFile) native.directory.trimEnd('/') + "/" + name else native.directory
        return RecoveryRegistration(effective, multiFile, native)
    }

    override fun layoutMatches(registration: RecoveryRegistration, name: String,
                               layout: List<Pair<List<String>, Long>>): Boolean {
        val witness = registration.witness as? TransmissionClient.RecoveryState ?: return false
        val prefix = listOfNotNull(name.takeIf { registration.multiFile })
        return witness.files == layout.map { (path, length) -> (prefix + path).joinToString("/") to length }
    }

    override suspend fun restore(old: RecoveryRegistration, folder: String, pieces: Int, missing: List<String>,
                                 start: Boolean, authorized: () -> Boolean,
                                 progress: (String) -> Unit): RemoteMovedFileRecovery.RestoreResult {
        val original = old.witness as? TransmissionClient.RecoveryState ?: return result(tr("transmission_recovery_binding.the_reviewed_registration_is_unavailable",
            "The reviewed registration is unavailable."))
        val target = if (old.multiFile) folder.substringBeforeLast('/') else folder
        val base = RemotePaths.normalRoot(target) ?: return result(tr("common.this_folder_cannot_be_used", "This folder cannot be used."))
        val backing = if (old.multiFile) folder else "$base/${original.name}"
        if (!authorized() || !client.recoveryPathIsIndependent(hash, backing) || !client.admitsRecovery())
            return result(tr("transmission_recovery_binding.the_target_could_not_be_shown_to",
                "The target could not be shown to be independent of other transfers."))
        progress(tr("common.updating_the_transfers_folder", "Updating the transfer’s folder"))
        if (!authorized() || client.recoveryState(hash) != original || !authorized())
            return result(tr("common.the_stopped_transfer_changed_search_again", "The stopped transfer changed. Search again."))
        client.rebindRecovery(hash, original, base)
        val expected = original.copy(directory = base)
        if (!authorized() || client.recoveryState(hash) != expected)
            return result(tr("common.folder_change_unconfirmed_refresh_the_transfer_before",
                "Folder change unconfirmed. Refresh the transfer before taking further action."))

        progress(tr("transmission_recovery_binding.waiting_for_transmission_to_verify_the_files",
            "Waiting for Transmission to verify the files"))
        if (!authorized() || client.recoveryState(hash) != expected || !authorized())
            return result(tr("transmission_recovery_binding.folder_changed_verification_did_not_start",
                "Folder changed. Verification did not start."))
        client.recheckRecovery(hash, expected)
        val verified = awaitVerifiedMap(expected, pieces, missing.isEmpty(), authorized, progress)
            ?: return result(tr("common.folder_changed_verification_is_unconfirmed_check_the",
                "Folder changed. Verification is unconfirmed. Check the transfer before starting."))
        if (!authorized()) return result(tr("common.file_access_permission_ended_refresh_before_starting",
            "File-access permission ended. Refresh before starting."))
        if (missing.isNotEmpty()) return result(tr("transmission_recovery_binding.partial_restore_kept_stopped_transmission_verified_piece",
            "Partial restore kept stopped. Transmission verified {verified} pieces. Still missing or unverified: " +
            "{missing}{missingCount, select, yes { and others.} other {.}}",
            verified, missing.take(8).joinToString(), missing.size > 8), partial = true)
        if (!start) return result(tr("common.files_verified_transfer_kept_stopped", "Files verified. Transfer kept stopped."), complete = true)
        if (!client.admitsRecovery() || client.recoveryState(hash) != expected || !authorized())
            return result(tr("common.files_verified_start_permission_or_registration_changed",
                "Files verified. Start permission or registration changed."))
        client.startRecovered(hash, expected)
        val started = withTimeoutOrNull(4_000) {
            while (authorized()) {
                val state = client.recoveryState(hash) ?: break
                if (state.copy(status = expected.status) != expected) break
                if (state.status == 6L) return@withTimeoutOrNull true
                if (state.status !in setOf(0L, 5L)) break
                delay(80)
            }
            false
        }
        return if (started == true && authorized()) result(tr("common.files_verified_and_transfer_started",
            "Files verified and transfer started."), complete = true)
        else result(tr("common.files_verified_start_is_unconfirmed_refresh_before",
            "Files verified. Start is unconfirmed. Refresh before taking further action."))
    }

    private suspend fun awaitVerifiedMap(expected: TransmissionClient.RecoveryState, pieces: Int, complete: Boolean,
                                         authorized: () -> Boolean, progress: (String) -> Unit): Int? {
        val watch = RecoveryVerificationWatch(progress)
        var checking = false
        while (authorized()) {
            val status = client.recoveryStatus(hash, expected) ?: return null
            when (status) {
                1L -> watch.queued()
                2L -> {
                    checking = true
                    watch.checking()
                }
                0L -> if (checking) {
                    if (client.recoveryState(hash) != expected) return null
                    val map = client.readPieceMap(hash, io.github.gamesbyian.chunks.rpc.TransmissionPieceStates.VERSION) ?: return null
                    if (!authorized() || client.recoveryState(hash) != expected) return null
                    val verifiedPieces = map.ranges.sumOf { it.downloaded }
                    return verifiedPieces.takeIf { it == pieces && (!complete || map.pieceCount == pieces) }
                } else if (!watch.awaitingEvidence()) return null
                else -> return null
            }
            // Observe the transition for small transfers too. An idle bitfield alone cannot prove a fresh check.
            delay(if (checking) 750 else 30)
        }
        return null
    }

    private fun result(message: String, complete: Boolean = false, partial: Boolean = false) =
        RemoteMovedFileRecovery.RestoreResult(message, complete, partial)
}
