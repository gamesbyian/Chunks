package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ReviewedQueueClient
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/** Result of one explicit read-only check of a retained typed-client receipt. */
internal enum class ProtocolReceiptCheck { RELEASED, READ_FAILED, SAVE_FAILED, OWNER_CHANGED, NOT_CHECKABLE }

internal val RECEIPT_SAVE_FAILURE: String get() =
    tr("protocol_receipt_check.could_not_save_the_result_on_this",
        "Could not save the result on this device. Commands remain paused. Check again without repeating the request.")

/**
 * The ONE read-only reconciliation of a retained receipt (#2026), shared by
 * Details and the Transfers card for receipts whose job is no longer listed.
 * It reads the receipt's own hash or the complete queue for a reorder, and never writes. It
 * releases only that receipt, only while the same owner, credentials,
 * privacy policy and lifecycle are still current.
 */
internal suspend fun checkRetainedProtocolReceipt(
    owner: ProtocolOperationReceiptOwner,
    receipt: ProtocolOperationReceiptOwner.Receipt,
    operations: ClientOperations?,
    aria: io.github.gamesbyian.chunks.rpc.Aria2Rpc.RegistrationRead? = null,
    bigly: io.github.gamesbyian.chunks.rpc.BiglyBtRpc.Reports? = null,
    isOwnerCurrent: () -> Boolean
): ProtocolReceiptCheck {
    if (!receipt.canReconcile || !isOwnerCurrent()) return ProtocolReceiptCheck.NOT_CHECKABLE
    val policyEpoch = TransferPrivacyPolicyStore.revision
    val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
    val credentialEpoch = RemoteCredentialLock.capture()
    val hash = receipt.ticket.key.hash
    val localProfile = receipt.ticket.key.profileId == io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value
    if (localProfile != (operations?.client is LocalTorrentClient)) return ProtocolReceiptCheck.NOT_CHECKABLE
    val present = try {
        if (receipt.ticket.kind.reportedQBittorrent || receipt.ticket.kind.fullJob && !localProfile) {
            val client = operations?.client as? io.github.gamesbyian.chunks.rpc.QBittorrentClient
                ?: return ProtocolReceiptCheck.NOT_CHECKABLE
            if (aria != null || bigly != null || !client.ownsProfile(receipt.ticket.key.profileId))
                return ProtocolReceiptCheck.NOT_CHECKABLE
            client.reportedMembership(hash, lookup = receipt.ticket.kind == ProtocolOperationKind.QBITTORRENT_METADATA_STOP ||
                receipt.ticket.kind == ProtocolOperationKind.QBITTORRENT_START)
        } else if (receipt.ticket.kind.ariaMagnet && aria == null) {
            if (bigly != null) return ProtocolReceiptCheck.NOT_CHECKABLE
            when (val client = operations?.client) {
                is io.github.gamesbyian.chunks.rpc.Aria2Rpc.AddClient -> {
                    if (client.profileId != receipt.ticket.key.profileId) return ProtocolReceiptCheck.NOT_CHECKABLE
                    client.metadataMembership(hash)
                }
                is io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient -> client.torrent(hash) != null
                else -> return ProtocolReceiptCheck.NOT_CHECKABLE
            }
        } else if (bigly != null) {
            if (operations != null || aria != null || receipt.ticket.kind !in setOf(ProtocolOperationKind.REMOVE,
                    ProtocolOperationKind.START, ProtocolOperationKind.STOP, ProtocolOperationKind.FILE_PRIORITIES,
                    ProtocolOperationKind.RECHECK, ProtocolOperationKind.BIGLY_SEQUENTIAL))
                return ProtocolReceiptCheck.NOT_CHECKABLE
            bigly.containsTransfer(hash)
        } else if (hash.length != 40 && receipt.ticket.key.profileId ==
            io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value) {
            val local = operations?.client as? LocalTorrentClient ?: return ProtocolReceiptCheck.NOT_CHECKABLE
            if (aria != null || !receipt.ticket.kind.localQueueReadback && !receipt.ticket.kind.fullJob)
                return ProtocolReceiptCheck.NOT_CHECKABLE
            local.queueMembership(hash)
        } else if (aria != null) {
            // An absent job has no registration from which to construct operations.
            // Rechallenge this same daemon. Only report current hash membership.
            if (operations != null || !receipt.ticket.kind.ariaMagnet && receipt.ticket.kind !in setOf(ProtocolOperationKind.REMOVE, ProtocolOperationKind.TRANSFER_LIMIT,
                    ProtocolOperationKind.START, ProtocolOperationKind.STOP, ProtocolOperationKind.FILE_PRIORITIES))
                return ProtocolReceiptCheck.NOT_CHECKABLE
            aria.refresh().torrents.any { it.infoHash == hash }
        } else if (operations == null) return ProtocolReceiptCheck.NOT_CHECKABLE
        else if (localProfile) {
            val local = operations.client as? LocalTorrentClient ?: return ProtocolReceiptCheck.NOT_CHECKABLE
            val member = local.queueMembership(hash)
            if (receipt.ticket.kind == ProtocolOperationKind.QUEUE_ORDER &&
                (local.queueRoster().position(hash) != null) != member) return ProtocolReceiptCheck.READ_FAILED
            member
        } else if (receipt.ticket.kind == ProtocolOperationKind.QUEUE_ORDER) {
            val client = operations.client as? ReviewedQueueClient ?: return ProtocolReceiptCheck.READ_FAILED
            client.queueRoster().position(hash) != null
        } else {
            val row = operations.client.torrent(hash)
            if (row != null && !row.hash.equals(hash, ignoreCase = true)) return ProtocolReceiptCheck.READ_FAILED
            row != null
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        return ProtocolReceiptCheck.READ_FAILED
    }
    if (!isOwnerCurrent() || !RemoteCredentialLock.current(credentialEpoch) ||
        policyEpoch != TransferPrivacyPolicyStore.revision ||
        lifecycleEpoch != TransferPrivacyRuntime.lifecycleRevision) return ProtocolReceiptCheck.OWNER_CHANGED
    return owner.reconcileAfterRead(receipt.ticket, present)
}
