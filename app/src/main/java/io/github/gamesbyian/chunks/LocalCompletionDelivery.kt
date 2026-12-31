package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.LocalCompletionHistoryStore.Receipt
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class CompletionDelivery(val label: String, val blocked: Outcome, val uncertain: Outcome) {
    APP("handoff", Outcome.HANDOFF_BLOCKED, Outcome.HANDOFF_UNCERTAIN),
    WEBHOOK("webhook", Outcome.WEBHOOK_BLOCKED, Outcome.WEBHOOK_UNCERTAIN)
}

/** Consume one reviewed live offer, then settle it even if its screen leaves during delivery. */
internal suspend fun settleCompletionDelivery(
    context: Context,
    receipt: Receipt,
    delivery: CompletionDelivery,
    current: () -> Boolean,
    omitTime: Boolean = receipt.omitTime,
    dispatch: suspend (Receipt, settle: (Outcome) -> Unit) -> Unit
): String {
    if (!current()) return "Review expired. Nothing sent."
    val reservation = receipt.copy(outcome = delivery.uncertain, omitTime = omitTime)
    var reserved = false
    var result = delivery.blocked
    var confirmed = false
    try {
        withContext(Dispatchers.IO) {
            ensureActive()
            if (current()) {
                reserved = LocalCompletionNotices.transitionHandoff(context, receipt, reservation.outcome, omitTime)
            }
        }
        if (!reserved) return "Could not reserve this ${delivery.label}. Nothing sent."
        dispatch(reservation) { result = it }
    } finally {
        if (reserved) {
            confirmed = result == delivery.uncertain || withContext(NonCancellable + Dispatchers.IO) {
                LocalCompletionNotices.transitionHandoff(context, reservation, result)
            }
        }
    }
    return if (confirmed) result.description else "${delivery.label.replaceFirstChar { it.uppercase() }} result could not be saved. Do not resend."
}
