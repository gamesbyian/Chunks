package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.Aria2Admission
import io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Details owns the Start ticket. Each confirmed hold survives subsequent failures. */
internal suspend fun applyAria2Admission(
    operations: ClientOperations, hash: String, approval: Aria2Admission, selected: List<Aria2Rpc.Torrent>,
    profile: String, generation: String, receipts: ProtocolOperationReceiptOwner, report: (List<String>) -> Unit
): ClientOperationOutcome {
    fun key(job: Aria2Rpc.Torrent) = ProtocolOperationReceiptOwner.Key(profile, job.infoHash)
    fun withheld() = ClientOperationOutcome.Refused(hash, tr("aria2_capacity_actions.start_withheld_check_the_selected_transfers",
        "Start withheld. Check the selected transfers."))
    val aria = operations.client as? Aria2LifecycleClient ?: return withheld()
    if (currentCoroutineContext()[ClientOperationWriteBoundary] == null ||
        currentCoroutineContext()[RemoteWriteOwnerFence] == null) return withheld()
    var plan = approval
    val lines = selected.map { tr("aria2_capacity_actions.pause_not_attempted", "Pause · {infoHash} · not attempted", it.infoHash) }.toMutableList()
    report(lines.toList())
    if (approval.target.infoHash != hash || approval.held.isNotEmpty() ||
        selected.distinct().size != selected.size || selected.any { job ->
            approval.startsNow || approval.candidates.none { it === job } || receipts.blocksWrite(key(job))
        }) return withheld()
    for ((index, job) in selected.withIndex()) {
        RemoteWriteOwnerFence.check()
        val ticket = receipts.begin(key(job), generation, ProtocolOperationKind.STOP) ?: return withheld()
        val label = tr("aria2_capacity_actions.pause", "Pause · {infoHash}", job.infoHash)
        try {
            val (outcome, next) = withContext(ClientOperationWriteBoundary {
                if (!receipts.possibleWrite(ticket)) throw ClientRefusedException(tr("aria2_capacity_actions.pause_unavailable",
                    "Pause unavailable"))
                lines[index] = "$label · unconfirmed"
            }) { aria.pauseForSlot(plan, plan.candidates.single { it == job }) }
            val cleared = receipts.completeAdmissionStep(ticket, outcome)
            if (receipts.receipt(ticket.key)?.clearancePending == true) {
                lines[index] = tr("aria2_capacity_actions.confirmed_by_aria2",
                    "{label} · confirmed by aria2. {receiptSAVEFAILURE}",
                    label, RECEIPT_SAVE_FAILURE)
                return ClientOperationOutcome.Refused(hash, tr("common.start_withheld",
                    "Start withheld. {receiptSAVEFAILURE}",
                    RECEIPT_SAVE_FAILURE))
            }
            if (outcome is ClientOperationOutcome.Refused) lines[index] = "$label · refused"
            if (!cleared || next == null) return withheld()
            lines[index] = "$label · confirmed"
            plan = next
        } finally {
            receipts.cancel(ticket)
            report(lines.toList())
        }
    }
    return operations.queueAria2(hash, plan)
}
