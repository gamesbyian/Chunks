package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.LocalCompletionHistoryStore.Receipt
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class CompletionDelivery(private val labelMessage: Message, val blocked: Outcome, val uncertain: Outcome) {
    APP(message("local_completion_delivery.handoff", "handoff"), Outcome.HANDOFF_BLOCKED, Outcome.HANDOFF_UNCERTAIN),
    WEBHOOK(message("local_completion_delivery.webhook", "webhook"), Outcome.WEBHOOK_BLOCKED, Outcome.WEBHOOK_UNCERTAIN);
    val label: String get() = labelMessage.text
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
    if (!current()) return tr("local_completion_delivery.review_expired_nothing_sent", "Review expired. Nothing sent.")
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
        if (!reserved) return tr("local_completion_delivery.could_not_reserve_this_nothing_sent",
            "Could not reserve this {deliveryLabel}. Nothing sent.",
            delivery.label)
        dispatch(reservation) { result = it }
    } finally {
        if (reserved) {
            confirmed = result == delivery.uncertain || withContext(NonCancellable + Dispatchers.IO) {
                LocalCompletionNotices.transitionHandoff(context, reservation, result)
            }
        }
    }
    return if (confirmed) result.description else tr("local_completion_delivery.result_could_not_be_saved_do_not",
        "{deliveryLabel} result could not be saved. Do not resend.",
        delivery.label.replaceFirstChar { it.uppercase() })
}
