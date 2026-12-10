package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ReviewedQueueClient
import kotlinx.coroutines.CancellationException

/** Result of one explicit read-only check of a retained typed-client receipt. */
internal enum class ProtocolReceiptCheck { RELEASED, READ_FAILED, SAVE_FAILED, OWNER_CHANGED, NOT_CHECKABLE }

internal const val PROTOCOL_RECEIPT_SAVE_FAILED =
    "The transfer was checked, but its receipt could not be saved. The previous request still blocks changes."

internal const val PROTOCOL_RECEIPT_SETTLEMENT_PENDING =
    "The receipt could not be saved. Check the previous request before making another change."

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
    operations: ClientOperations,
    isOwnerCurrent: () -> Boolean
): ProtocolReceiptCheck {
    if (!receipt.canReconcile || !isOwnerCurrent()) return ProtocolReceiptCheck.NOT_CHECKABLE
    val policyEpoch = TransferPrivacyPolicyStore.revision
    val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
    val credentialEpoch = RemoteCredentialLock.capture()
    val hash = receipt.ticket.key.hash
    val present = try {
        if (receipt.ticket.kind == ProtocolOperationKind.QUEUE_ORDER) {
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
    return when (owner.reconcile(receipt.ticket, present)) {
        ProtocolOperationReceiptOwner.Reconciliation.RELEASED -> ProtocolReceiptCheck.RELEASED
        ProtocolOperationReceiptOwner.Reconciliation.SAVE_FAILED -> ProtocolReceiptCheck.SAVE_FAILED
        ProtocolOperationReceiptOwner.Reconciliation.NOT_CHECKABLE -> ProtocolReceiptCheck.NOT_CHECKABLE
    }
}
