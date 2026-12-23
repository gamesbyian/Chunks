package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One tick for the authenticated profile. A caller owns the session's generation. */
internal suspend fun tickProtocolRemotePolicies(
    context: Context,
    profileId: String,
    policies: FinishInOrderStore.ScheduledPolicies,
    ownerCurrent: () -> Boolean,
    receipts: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner,
    operations: () -> ClientOperations
) = withContext(Dispatchers.IO + RemoteWriteOwnerFence(ownerCurrent)) {
    ProtocolOperationReceipts.install(context)
    val scope = FinishInOrderScopes.protocol(profileId)
    val finishInOrder = policies.mayHaveWork(scope)
    val smartSeeding = RemoteSeeding.EnforcementSwitch(context)
        .enabled(RemoteSeeding.protocolEnvironment(profileId))
    if ((!finishInOrder && !smartSeeding) || !ownerCurrent()) return@withContext

    val ops = operations()
    val session = if (finishInOrder) ops.session()
        .takeIf { ClientCapability.FILE_PRIORITIES in it.capabilities } else null
    if (!ownerCurrent()) return@withContext
    val inventory = if (session != null) ops.client.torrents() else null
    if (smartSeeding && ownerCurrent()) {
        val step = RemoteSeeding.tickProtocol(context, profileId, ops, inventory = inventory,
            ownerCurrent = ownerCurrent, receipts = receipts)
        // A cap or Stop may have changed the client since this observation.
        if (step == RemoteSeeding.Tick.STOP_ATTEMPTED) return@withContext
    }
    if (session == null || inventory == null) return@withContext
    val store = FinishInOrderStore(context, scope)
    planClientOrderRequests(store, ownerCurrent) { protocolOrderJob(ops, inventory, it) }
    // A v2 or hybrid job's policy is kept and run under its complete registration.
    val eligible = inventory.map { it to (it.reportedBep52?.receiptHash ?: it.hash) }
    if (policies.unattributed) store.rememberOwners(eligible.map { it.second }, ownerCurrent)
    val qbittorrent = ops.client as? QBittorrentClient
    for ((transfer, hash) in eligible) {
        if (!ownerCurrent()) return@withContext
        val record = store.get(hash) ?: continue
        if (transfer.runState.started != true || !record.isScheduled()) continue
        val registration = transfer.reportedBep52
        if (registration != null && qbittorrent == null) continue
        val lease = receipts.reservePolicy(profileId, hash, ProtocolOperationKind.FINISH_IN_ORDER) ?: continue
        lease.use {
            if (registration == null) stepClientFinishInOrder(ops, session.filePriorities, store, hash, ownerCurrent, profileId)
            else stepReportedFinishInOrder(requireNotNull(qbittorrent), registration, store, ownerCurrent, profileId)
        }
    }
}
