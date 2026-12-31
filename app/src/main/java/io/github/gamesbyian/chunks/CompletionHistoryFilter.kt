package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalCompletionHistoryStore.Receipt
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class CompletionHistoryFilter(private val labelMessage: Message, private vararg val outcomes: Outcome) {
    ALL(message("completion_history_filter.all_activity", "All activity")), OFFERS(message("completion_history_filter.awaiting_review", "Awaiting review")),
    WEBHOOKS(message("completion_history_filter.webhooks", "Webhooks"), Outcome.WEBHOOK_ACKNOWLEDGED, Outcome.WEBHOOK_BLOCKED,
        Outcome.WEBHOOK_UNACKNOWLEDGED, Outcome.WEBHOOK_UNCERTAIN, Outcome.WEBHOOK_REVOKED),
    APPS(message("completion_history_filter.app_handoffs", "App handoffs"), Outcome.HANDOFF_SUBMITTED, Outcome.HANDOFF_BLOCKED,
        Outcome.HANDOFF_UNCERTAIN, Outcome.HANDOFF_REVOKED),
    COLLECTIONS(message("common.collections", "Collections"), Outcome.COLLECTION_UNCONFIRMED, Outcome.COLLECTION_CONFIRMED, Outcome.COLLECTION_SKIPPED),
    ERRORS(message("completion_history_filter.download_error_rules", "Download error rules"), Outcome.FAILURE_UNVERIFIED, Outcome.FAILURE_DELIVERED,
        Outcome.FAILURE_DELIVERY_BLOCKED, Outcome.FAILURE_CONDITION_UNMET, Outcome.FINISHED_WITHOUT_FAILURE),
    UNCERTAIN(message("completion_history_filter.delivery_unconfirmed", "Delivery unconfirmed"), Outcome.WEBHOOK_UNCERTAIN, Outcome.WEBHOOK_UNACKNOWLEDGED,
        Outcome.HANDOFF_UNCERTAIN, Outcome.HANDOFF_SUBMITTED, Outcome.COLLECTION_UNCONFIRMED);
    val label: String get() = labelMessage.text

    fun accepts(receipt: Receipt): Boolean = when (this) {
        ALL -> true
        OFFERS -> LocalCompletionNotices.pendingHandoff(receipt)
        else -> receipt.outcome in outcomes
    }
}

@Composable
internal fun HistoryFilterChoices(filter: CompletionHistoryFilter, enabled: Boolean, select: (CompletionHistoryFilter) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CompletionHistoryFilter.entries.forEach { choice ->
            FilterChip(filter == choice, { select(choice) }, { Text(choice.label) },
                enabled = enabled, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
}

@Composable
internal fun WebhookReceiptDetails(receipt: Receipt, revision: Long, enabled: Boolean) {
    val id = remember(receipt) { CompletionWebhook.receiptId(receipt) } ?: return
    val context = LocalContext.current.applicationContext
    var open by remember(receipt, revision) { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { open = !open }, enabled = enabled, modifier = button) {
        Text(if (open) tr("completion_history_filter.hide_webhook_event_id", "Hide webhook event ID") else tr("completion_history_filter.find_this_event_at_the_receiver",
            "Find this event at the receiver"))
    }
    if (!open) return
    val clipboard = rememberInformationClipboard(receipt, sensitive = true) {
        open && enabled && LocalCompletionNotices.historyRevision.value == revision &&
            LocalCompletionNotices.readHistory(context)?.contains(receipt) == true
    }
    Text(tr("completion_history_filter.compare_this_id_with_the_receivers_event",
        "Compare this ID with the receiver’s event log or Idempotency-Key. The ID alone cannot confirm delivery."))
    SelectableInformation(clipboard) { Text(id) }
    OutlinedButton(onClick = { clipboard.copy(id) }, enabled = enabled, modifier = button) { Text(tr("completion_history_filter.copy_event_id",
        "Copy event ID")) }
}

@Composable
internal fun CompareWebhookLog(history: List<Receipt>, enabled: Boolean): ReceiverLogComparison? {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (open) tr("completion_history_filter.close_receiver_comparison", "Close receiver comparison") else tr("completion_history_filter.compare_receiver_event_ids",
            "Compare receiver event IDs"))
    }
    if (!open) return null
    var bodies by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var overflow by remember { mutableStateOf(false) }
    FilterChip(bodies, { bodies = !bodies; input = ""; overflow = false },
        { Text(tr("completion_history_filter.compare_exact_json_bodies", "Compare exact JSON bodies")) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp))
    Text(if (bodies) tr("completion_history_filter.paste_only_original_chunks_post_bodies_one",
        "Paste only original Chunks POST bodies, one per line. Leave out headers and signatures.")
        else tr("completion_history_filter.paste_only_event_ids_or_idempotency_key",
            "Paste only event IDs or Idempotency-Key values, one per line."))
    Text(tr("completion_history_filter.up_to_128_lines_this_offline_comparison",
        "Up to 128 lines. This offline comparison cannot confirm delivery or change history."))
    OutlinedTextField(input, {
        overflow = it.length > ReceiverLogHistory.MAX_CHARS
        input = if (overflow) "" else it
    }, enabled = enabled, maxLines = 4, label = { Text(if (bodies) tr("completion_history_filter.receiver_json_bodies",
        "Receiver JSON bodies") else tr("completion_history_filter.receiver_event_ids",
        "Receiver event IDs")) })
    if (overflow) Text(tr("completion_history_filter.input_too_large_paste_fewer_lines", "Input too large. Paste fewer lines."))
    if (input.isEmpty()) return null
    val indexed = remember(history) { ReceiverLogHistory(history) }
    val result = remember(input, indexed, bodies) { indexed.compare(input, bodies) }
    if (result == null) {
        Text(if (bodies) tr("completion_history_filter.use_up_to_128_original_json_bodies",
            "Use up to 128 original JSON bodies with no reformatting or extra fields.")
            else tr("completion_history_filter.use_up_to_128_ids_of_64", "Use up to 128 IDs of 64 lowercase hexadecimal characters each."))
        return null
    }
    Text(tr("completion_history_filter.distinct_matches_in_recent_history",
        "{matchedLinesCount} distinct matches in recent history",
        result.matchedLines.size))
    Text(tr("completion_history_filter.recent_webhook_ids_absent_from_this_input",
        "{absentCount} recent webhook IDs absent from this input. History can include other receivers. Missing lines do not prove " +
        "delivery failed.",
        result.absent.size))
    if (result.changedLines.isNotEmpty())
        Text(tr("completion_history_filter.known_id_with_different_event_or_time",
            "Known ID with different event or time on lines {changedLines}",
            result.changedLines.joinToString()))
    if (result.missingLines.isNotEmpty()) Text(tr("completion_history_filter.no_local_match_on_lines",
        "No local match on lines {missingLines}",
        result.missingLines.joinToString()))
    if (result.repeatedLines.isNotEmpty()) Text(tr("completion_history_filter.repeated_input_on_lines",
        "Repeated input on lines {repeatedLines}",
        result.repeatedLines.joinToString()))
    val dates = remember { java.text.DateFormat.getDateTimeInstance() }
    for ((receipt, line) in result.matchedLines) {
        Text(tr("completion_history_filter.line",
            "Line {line} · {datesFormat} · {outcomeDescription}",
            line, dates.format(java.util.Date(receipt.recordedAt)), receipt.outcome.description))
    }
    return result
}
