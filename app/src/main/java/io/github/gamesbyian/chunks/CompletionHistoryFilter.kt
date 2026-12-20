package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalCompletionHistoryStore.Receipt
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome

internal enum class CompletionHistoryFilter(val label: String) {
    ALL("All activity"), OFFERS("Awaiting review"), WEBHOOKS("Webhooks"),
    APPS("App handoffs"), COLLECTIONS("Collections"),
    ERRORS("Download error rules"), UNCERTAIN("Delivery unconfirmed");

    fun accepts(receipt: Receipt): Boolean = when (this) {
        ALL -> true
        OFFERS -> LocalCompletionNotices.pendingHandoff(receipt)
        WEBHOOKS -> receipt.outcome in setOf(Outcome.WEBHOOK_ACKNOWLEDGED, Outcome.WEBHOOK_BLOCKED,
            Outcome.WEBHOOK_UNACKNOWLEDGED, Outcome.WEBHOOK_UNCERTAIN, Outcome.WEBHOOK_REVOKED)
        APPS -> receipt.outcome in setOf(Outcome.HANDOFF_SUBMITTED, Outcome.HANDOFF_BLOCKED,
            Outcome.HANDOFF_UNCERTAIN, Outcome.HANDOFF_REVOKED)
        COLLECTIONS -> receipt.outcome in setOf(Outcome.COLLECTION_UNCONFIRMED, Outcome.COLLECTION_CONFIRMED,
            Outcome.COLLECTION_SKIPPED)
        ERRORS -> receipt.outcome in setOf(Outcome.FAILURE_UNVERIFIED, Outcome.FAILURE_DELIVERED,
            Outcome.FAILURE_DELIVERY_BLOCKED, Outcome.FAILURE_CONDITION_UNMET, Outcome.FINISHED_WITHOUT_FAILURE)
        UNCERTAIN -> receipt.outcome in setOf(Outcome.WEBHOOK_UNCERTAIN, Outcome.WEBHOOK_UNACKNOWLEDGED,
            Outcome.HANDOFF_UNCERTAIN, Outcome.HANDOFF_SUBMITTED, Outcome.COLLECTION_UNCONFIRMED)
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

/** Exact matches only. A receiver log is user input, never a delivery acknowledgment. */
internal class ReceiverLogComparison private constructor(
    val matches: List<Pair<Int, Receipt>>, val missingLines: List<Int>, val repeatedLines: List<Int>,
    val changedLines: List<Int>, private val changed: Map<Receipt, Int>, val absent: List<Receipt>
) {
    fun note(receipt: Receipt): String? {
        val line = matches.firstOrNull { it.second == receipt }?.first
        val different = changed[receipt]
        return when {
            line != null && different != null -> "Matches line $line. Another body differs on line $different."
            line != null -> "Matches line $line of the pasted log."
            different != null -> "Same event ID on line $different, but the body differs."
            receipt in absent -> "Event ID absent from the pasted log."
            else -> null
        }
    }

    companion object {
        private val id = Regex("[0-9a-f]{64}")
        // Match the bounded wire shape only. Compare the whole line against the original serializer below.
        private val body = Regex("""\{"event":"[a-z_]{1,64}"(?:,"time":"[0-9T:.Z+-]{20,32}")?,"id":"([0-9a-f]{64})"\}""")
        const val MAX_CHARS = 200 * 128

        fun compare(input: String, history: List<Receipt>, bodies: Boolean = false): ReceiverLogComparison? {
            if (input.length !in 1..MAX_CHARS) return null
            val lines = input.trimEnd('\r', '\n').lines()
            if (lines.size !in 1..128) return null
            val local = history.mapNotNull { row -> CompletionWebhook.receiptId(row)?.let { it to row } }.toMap()
            val seen = mutableSetOf<String>()
            val matches = mutableListOf<Pair<Int, Receipt>>()
            val missing = mutableListOf<Int>()
            val repeated = mutableListOf<Int>()
            val changed = mutableListOf<Int>()
            val changedEvents = mutableMapOf<Receipt, Int>()
            lines.forEachIndexed { index, line ->
                val value = if (bodies) body.matchEntire(line)?.groupValues?.get(1) ?: return null
                    else line.takeIf(id::matches) ?: return null
                val receipt = local[value]
                when {
                    bodies && receipt != null && CompletionWebhook.preview(receipt) != line -> {
                        changed.add(index + 1)
                        changedEvents.putIfAbsent(receipt, index + 1)
                    }
                    !seen.add(value) -> repeated.add(index + 1)
                    receipt == null -> missing.add(index + 1)
                    else -> matches.add(index + 1 to receipt)
                }
            }
            val absent = local.filter { (key, row) -> key !in seen && row !in changedEvents }.values.toList()
            return ReceiverLogComparison(matches, missing, repeated, changed, changedEvents, absent)
        }
    }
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
    androidx.compose.material3.OutlinedTextField(input, {
        overflow = it.length > ReceiverLogComparison.MAX_CHARS
        input = if (overflow) "" else it
    }, enabled = enabled, maxLines = 4, label = { Text(if (bodies) "Receiver JSON bodies" else "Receiver event IDs") })
    if (overflow) Text("Input too large. Paste fewer lines.")
    if (input.isEmpty()) return null
    val result = remember(input, history, bodies) { ReceiverLogComparison.compare(input, history, bodies) }
    if (result == null) {
        Text(if (bodies) "Use up to 128 original JSON bodies with no reformatting or extra fields."
            else "Use up to 128 IDs of 64 lowercase hexadecimal characters each.")
        return null
    }
    Text("${result.matches.size} distinct matches in recent history")
    Text("${result.absent.size} recent webhook IDs absent from this input. History can include other receivers. Missing lines do not prove delivery failed.")
    if (result.changedLines.isNotEmpty())
        Text("Known ID with different event or time on lines ${result.changedLines.joinToString()}")
    if (result.missingLines.isNotEmpty()) Text("No local match on lines ${result.missingLines.joinToString()}")
    if (result.repeatedLines.isNotEmpty()) Text("Repeated input on lines ${result.repeatedLines.joinToString()}")
    val dates = remember { java.text.DateFormat.getDateTimeInstance() }
    for ((line, receipt) in result.matches) {
        Text("Line $line · ${dates.format(java.util.Date(receipt.recordedAt))} · ${receipt.outcome.description}")
    }
    return result
}
