package io.github.gamesbyian.chunks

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
        if (session != instance) return "The client session changed. The earlier order cannot be compared."
        val status = when (observed) {
            expected -> "The full queue now matches the requested order."
            before -> "The full queue still matches the original order."
            else -> "The queue or its registrations differ from both reviewed orders."
        }
        return "Requested move · $from → $destination. $status"
    }

    override fun toString() = "Queue move comparison (redacted)"
}

internal fun queueRecoveryNotice(comparison: String?, cleared: Boolean): String =
    listOfNotNull(comparison ?: "Current order read.",
        "The earlier move remains unverified. No request was repeated.",
        if (cleared) null else "The pending record could not be cleared. Check again before making another move."
    ).joinToString(" ")
