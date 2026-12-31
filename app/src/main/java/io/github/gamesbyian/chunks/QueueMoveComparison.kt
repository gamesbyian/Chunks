package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.tr

/** Screen-local context only. Never persisted or used to grant another write. */
internal class QueueMoveComparison<R : Any>(
    private val ticket: ProtocolOperationReceiptOwner.Ticket,
    private val binding: Any,
    private val instance: String,
    private val before: R,
    private val expected: R,
    private val from: Int,
    private val destination: Int
) {
    fun describe(receipt: ProtocolOperationReceiptOwner.Ticket, owner: Any, session: String, observed: R): String? {
        if (ticket !== receipt || binding !== owner || ticket.kind != ProtocolOperationKind.QUEUE_ORDER) return null
        if (session != instance) return tr("queue_move_comparison.the_client_session_changed_the_earlier_order",
            "The client session changed. The earlier order cannot be compared.")
        val status = when (observed) {
            expected -> tr("queue_move_comparison.the_full_queue_now_matches_the_requested",
                "The full queue now matches the requested order.")
            before -> tr("queue_move_comparison.the_full_queue_still_matches_the_original",
                "The full queue still matches the original order.")
            else -> tr("queue_move_comparison.the_queue_or_its_registrations_differ_from",
                "The queue or its registrations differ from both reviewed orders.")
        }
        return tr("queue_move_comparison.requested_move", "Requested move · {from} → {destination}. {status}", from, destination, status)
    }

    override fun toString() = "Queue move comparison (redacted)"
}

internal fun queueRecoveryNotice(comparison: String?, cleared: Boolean): String =
    listOfNotNull(comparison ?: tr("queue_move_comparison.current_order_read", "Current order read."),
        tr("queue_move_comparison.the_earlier_move_remains_unverified_no_request",
            "The earlier move remains unverified. No request was repeated."),
        if (cleared) null else tr("queue_move_comparison.the_pending_record_could_not_be_cleared",
            "The pending record could not be cleared. Check again before making another move.")
    ).joinToString(" ")
