package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.conflictsWithLocal
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey

/** Presence is all this read can establish. It never infers delivery from a running transfer. */
internal fun checkLocalStartReceipt(
    owner: ProtocolOperationReceiptOwner,
    ticket: ProtocolOperationReceiptOwner.Ticket,
    selected: UnifiedTransferKey,
    registration: String,
    engine: LocalTorrentEngine,
    current: () -> Boolean
): Boolean {
    if (selected.environment != EnvironmentSnapshots.LOCAL ||
        ticket.key != ProtocolOperationReceiptOwner.Key(selected.environment.value, selected.storedIdentity()) ||
        !ticket.kind.checkedInLocalDetails || registration.isBlank() || !current()) return false
    return synchronized(engine) {
        val identity = selected.identity
        val row = try {
            if (identity.v2 == null) engine.exactStatus(requireNotNull(identity.v1)) else engine.exactStatus(identity)
        } catch (_: java.io.IOException) { null } ?: return false
        if (!row.metadataKnown || row.identityUnresolved || row.nativeReviewToken != registration ||
            row.verifiedV2Identity != identity.takeIf { it.v2 != null }) return false
        val native = engine.readVerifiedInfohashes(row.infoHash) ?: return false
        native.identity == identity && native.nativeRegistration == registration &&
            current() && owner.reconcile(ticket, present = true)
    }
}

/** Only registration membership. A retired handle, unbound metadata or competing locator vetoes absence. */
internal fun readLocalQueueMembership(engine: LocalTorrentEngine, stored: String): Boolean = synchronized(engine) {
    val identity = UnifiedTransferKey.restore(EnvironmentSnapshots.LOCAL, stored).identity
    val inventory = requireNotNull(engine.completeIdentityInventory())
    val queue = requireNotNull(engine.queueActivity())
    check(queue.jobs.size == inventory.size)
    val row = if (identity.v2 != null) engine.exactStatus(identity)
        else engine.exactStatus(requireNotNull(identity.v1))
    if (row != null) {
        check(row.nativeReviewToken.isNotBlank() && row.infoHash in inventory && !row.identityUnresolved)
        if (identity.v2 != null) check(row.verifiedV2Identity == identity)
        else {
            // An old 40-digit receipt cannot settle from a hybrid, a wire prefix or pending metadata.
            val native = requireNotNull(engine.readVerifiedInfohashes(row.infoHash))
            check(native.identity == identity && native.nativeRegistration == row.nativeReviewToken)
        }
        true
    } else {
        for (key in inventory) {
            val other = requireNotNull(engine.readVerifiedInfohashes(key))
            check(!other.identity.conflictsWithLocal(identity))
        }
        false
    }
}
