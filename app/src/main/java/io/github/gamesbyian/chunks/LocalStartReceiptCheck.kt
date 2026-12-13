package io.github.gamesbyian.chunks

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
    if (selected.environment != EnvironmentSnapshots.LOCAL || selected.identity.v2 == null ||
        ticket.key != ProtocolOperationReceiptOwner.Key(selected.environment.value, selected.storedIdentity()) ||
        ticket.kind != ProtocolOperationKind.START || registration.isBlank() || !current()) return false
    return synchronized(engine) {
        val row = try { engine.exactStatus(selected.identity) } catch (_: java.io.IOException) { null }
        row != null && row.nativeReviewToken == registration && row.verifiedV2Identity == selected.identity &&
            current() && owner.reconcile(ticket, present = true)
    }
}
