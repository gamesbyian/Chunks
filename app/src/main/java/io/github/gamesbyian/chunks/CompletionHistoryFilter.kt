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

internal enum class CompletionHistoryFilter(val label: String, private vararg val outcomes: Outcome) {
    ALL("All activity"), OFFERS("Awaiting review"),
    WEBHOOKS("Webhooks", Outcome.WEBHOOK_ACKNOWLEDGED, Outcome.WEBHOOK_BLOCKED,
        Outcome.WEBHOOK_UNACKNOWLEDGED, Outcome.WEBHOOK_UNCERTAIN, Outcome.WEBHOOK_REVOKED),
    APPS("App handoffs", Outcome.HANDOFF_SUBMITTED, Outcome.HANDOFF_BLOCKED,
        Outcome.HANDOFF_UNCERTAIN, Outcome.HANDOFF_REVOKED),
    COLLECTIONS("Collections", Outcome.COLLECTION_UNCONFIRMED, Outcome.COLLECTION_CONFIRMED, Outcome.COLLECTION_SKIPPED),
    ERRORS("Download error rules", Outcome.FAILURE_UNVERIFIED, Outcome.FAILURE_DELIVERED,
        Outcome.FAILURE_DELIVERY_BLOCKED, Outcome.FAILURE_CONDITION_UNMET, Outcome.FINISHED_WITHOUT_FAILURE),
    UNCERTAIN("Delivery unconfirmed", Outcome.WEBHOOK_UNCERTAIN, Outcome.WEBHOOK_UNACKNOWLEDGED,
        Outcome.HANDOFF_UNCERTAIN, Outcome.HANDOFF_SUBMITTED, Outcome.COLLECTION_UNCONFIRMED);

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
        Text(if (open) "Hide webhook event ID" else "Find this event at the receiver")
    }
    if (!open) return
    val clipboard = rememberInformationClipboard(receipt, sensitive = true) {
        open && enabled && LocalCompletionNotices.historyRevision.value == revision &&
            LocalCompletionNotices.readHistory(context)?.contains(receipt) == true
    }
    Text("Compare this ID with the receiver’s event log or Idempotency-Key. The ID alone cannot confirm delivery.")
    SelectableInformation(clipboard) { Text(id) }
    OutlinedButton(onClick = { clipboard.copy(id) }, enabled = enabled, modifier = button) { Text("Copy event ID") }
}

@Composable
internal fun CompareWebhookLog(history: List<Receipt>, enabled: Boolean): ReceiverLogComparison? {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (open) "Close receiver comparison" else "Compare receiver event IDs")
    }
    if (!open) return null
    var bodies by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var overflow by remember { mutableStateOf(false) }
    FilterChip(bodies, { bodies = !bodies; input = ""; overflow = false },
        { Text("Compare exact JSON bodies") }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp))
    Text(if (bodies) "Paste only original Chunks POST bodies, one per line. Leave out headers and signatures."
        else "Paste only event IDs or Idempotency-Key values, one per line.")
    Text("Up to 128 lines. This offline comparison cannot confirm delivery or change history.")
    OutlinedTextField(input, {
        overflow = it.length > ReceiverLogHistory.MAX_CHARS
        input = if (overflow) "" else it
    }, enabled = enabled, maxLines = 4, label = { Text(if (bodies) "Receiver JSON bodies" else "Receiver event IDs") })
    if (overflow) Text("Input too large. Paste fewer lines.")
    if (input.isEmpty()) return null
    val indexed = remember(history) { ReceiverLogHistory(history) }
    val result = remember(input, indexed, bodies) { indexed.compare(input, bodies) }
    if (result == null) {
        Text(if (bodies) "Use up to 128 original JSON bodies with no reformatting or extra fields."
            else "Use up to 128 IDs of 64 lowercase hexadecimal characters each.")
        return null
    }
    Text("${result.matchedLines.size} distinct matches in recent history")
    Text("${result.absent.size} recent webhook IDs absent from this input. History can include other receivers. Missing lines do not prove delivery failed.")
    if (result.changedLines.isNotEmpty())
        Text("Known ID with different event or time on lines ${result.changedLines.joinToString()}")
    if (result.missingLines.isNotEmpty()) Text("No local match on lines ${result.missingLines.joinToString()}")
    if (result.repeatedLines.isNotEmpty()) Text("Repeated input on lines ${result.repeatedLines.joinToString()}")
    val dates = remember { java.text.DateFormat.getDateTimeInstance() }
    for ((receipt, line) in result.matchedLines) {
        Text("Line $line · ${dates.format(java.util.Date(receipt.recordedAt))} · ${receipt.outcome.description}")
    }
    return result
}
