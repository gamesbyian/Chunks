package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only exact-hash diagnostics for the owner-observed Chunks Add stall.
 * d.message is UNTRUSTED: it may embed private tracker URLs, passkeys,
 * account names or payload paths. The caller receives only a fixed category,
 * never a raw server message. No auto-fix, Add, Start, retry or Erase occurs.
 */
internal data class RemoteStallEvidence(
    val hash: String,
    val started: Boolean,
    val active: Boolean,
    val open: Boolean,
    val hashingPhase: Int?,
    val hashCheckFailed: Boolean?,
    val hashChecking: Boolean?,
    val awaitingMetadata: Boolean?,
    val messageClass: MessageClass
) {
    enum class MessageClass { NONE, STORAGE, TRACKER_OR_NETWORK, HASH_CHECK, OTHER, UNKNOWN }

    fun explanation(): String = when {
        messageClass == MessageClass.STORAGE ->
            tr("rpc.remote_stall_evidence.the_remote_client_reports_a_storage_related",
                "The remote client reports a storage-related problem. Inspect the exact destination, available space and account " +
                "permissions in ruTorrent.")
        hashCheckFailed == true && !open ->
            "rTorrent could not open or hash-check this transfer. Check the destination's permissions, available space and file access in ruTorrent. Start, Stop and Recheck cannot repair unavailable storage."
        hashCheckFailed == true || messageClass == MessageClass.HASH_CHECK ->
            tr("rpc.remote_stall_evidence.the_remote_client_reports_a_hash_check",
                "The remote client reports a hash-check problem. Inspect this transfer's recheck state in ruTorrent.")
        hashingPhase != null && hashingPhase > 0 || hashChecking == true ->
            "rTorrent is checking pieces. This read alone does not establish when activation will complete."
        awaitingMetadata == true ->
            if (active) tr("rpc.remote_stall_evidence.magnet_metadata_is_still_pending_the_engine",
                "Magnet metadata is still pending. The engine is active; wait for peers and metadata before verifying the payload " +
                "folder.")
            else tr("rpc.remote_stall_evidence.this_transfer_is_still_a_metadata_placeholder",
                "This transfer is still a metadata placeholder. Its inactive engine cannot retrieve magnet metadata.")
        started && !active ->
            tr("rpc.remote_stall_evidence.start_is_requested_but_this_exact_torrent",
                "Start is requested but this exact torrent engine remains inactive. Inspect the remote client's storage, queue and " +
                "per-transfer error state.")
        !open -> tr("rpc.remote_stall_evidence.this_torrent_is_not_open_check_the",
            "This torrent is not open. Check the remote destination and storage conditions.")
        active -> tr("rpc.remote_stall_evidence.this_torrent_engine_is_active_confirm_actual",
            "This torrent engine is active. Confirm actual received and hash-verified byte growth separately.")
        else -> tr("rpc.remote_stall_evidence.this_torrent_is_stopped_no_start_or",
            "This torrent is stopped. No Start or download activity is implied.")
    }
}

/** Strictly a newly initiated read-only inspection of ONE explicitly selected hash. */
internal object RemoteStallInspector {
    private val identity = Regex("[0-9a-fA-F]{40}")

    suspend fun inspect(remote: RTorrentRemote, hash: String): RemoteStallEvidence {
        require(identity.matches(hash)) { tr("rpc.remote_stall_evidence.invalid_v1_transfer_identity", "Invalid v1 transfer identity") }
        suspend fun guard() {
            check((remote.call("d.hash", listOf(hash)) as? String)
                ?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.remote_stall_evidence.selected_transfer_identity_changed_during_inspection",
                    "Selected transfer identity changed during inspection")
            }
        }
        fun flag(value: Any?, field: String): Boolean {
            val n = value as? Long
            require(n != null && n in 0L..1L) { tr("rpc.remote_stall_evidence.invalid_remote_flag", "Invalid remote {field} flag", field) }
            return n == 1L
        }
        suspend fun optional(method: String): Any? = try {
            remote.call(method, listOf(hash))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (fault: RpcFault) {
            // Unsupported older-build getters are unknown. Auth rejection,
            // vanished target, permission and server-busy faults stop the
            // entire probe, rather than generating a misleading partial result.
            val reason = fault.message.orEmpty().lowercase(Locale.ROOT)
            if (fault.code in setOf("-32601", "-506") && "method" in reason &&
                listOf("not found", "not defined", "unknown", "unsupported").any { it in reason }) {
                null
            } else throw fault
        }
        suspend fun optionalFlag(method: String): Boolean? =
            optional(method)?.let { flag(it, method) }
        guard()
        val started = flag(remote.call("d.state", listOf(hash)), "state")
        val active = flag(remote.call("d.is_active", listOf(hash)), "active")
        val open = flag(remote.call("d.is_open", listOf(hash)), "open")
        val phase = optional("d.hashing")?.let {
            val n = it as? Long
            require(n != null && n in 0L..3L) { tr("rpc.remote_stall_evidence.invalid_remote_hashing_phase", "Invalid remote hashing phase") }
            n.toInt()
        }
        val hashFailure = optionalFlag("d.hashing_failed")
        val checking = optionalFlag("d.is_hash_checking")
        val metadata = optionalFlag("d.is_meta")
        val message = optional("d.message")
        val category = when (message) {
            null -> RemoteStallEvidence.MessageClass.UNKNOWN
            is String -> classify(message)
            else -> error(tr("rpc.remote_stall_evidence.invalid_remote_message_reply", "Invalid remote message reply"))
        }
        guard()
        return RemoteStallEvidence(hash, started, active, open, phase, hashFailure,
            checking, metadata, category)
    }

    /** No raw message, snippet, URL, path or tracker error is returned/logged. */
    internal fun classify(raw: String): RemoteStallEvidence.MessageClass {
        if (raw.isBlank()) return RemoteStallEvidence.MessageClass.NONE
        val s = raw.take(4096).lowercase(Locale.ROOT)
        val trackerContext = listOf("tracker", "announce", "http://", "https://")
            .any { it in s }
        val storageContext = listOf("file", "directory", "disk", "storage", "filesystem")
            .any { it in s }
        return when {
            // A tracker can itself reply "permission denied". That must not
            // falsely indict the owner's download directory or file rights.
            trackerContext -> RemoteStallEvidence.MessageClass.TRACKER_OR_NETWORK
            listOf("no space left", "disk full", "read-only file system",
                "read only file system", "could not create", "failed to open file",
                "file open failed", "storage error").any { it in s } ||
                (storageContext && listOf("permission denied", "access denied").any { it in s }) ->
                RemoteStallEvidence.MessageClass.STORAGE
            listOf("hash check", "hashing failed", "hash check failed", "piece hash").any { it in s } ->
                RemoteStallEvidence.MessageClass.HASH_CHECK
            listOf("connection refused", "timed out", "timeout",
                "host not found", "could not resolve").any { it in s } ->
                RemoteStallEvidence.MessageClass.TRACKER_OR_NETWORK
            else -> RemoteStallEvidence.MessageClass.OTHER
        }
    }
}
