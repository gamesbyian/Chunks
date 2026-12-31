package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalCompletionHistoryStore.Receipt
import io.github.gamesbyian.chunks.l10n.tr

/** Exact matches only. A receiver log is user input, never a delivery acknowledgment. */
internal class ReceiverLogComparison(
    val matchedLines: Map<Receipt, Int>, val missingLines: List<Int>, val repeatedLines: List<Int>,
    val changedLines: List<Int>, private val changed: Map<Receipt, Int>, val absent: Set<Receipt>
) {
    fun note(receipt: Receipt): String? {
        val line = matchedLines[receipt]
        val different = changed[receipt]
        return when {
            line != null && different != null -> tr("receiver_log_comparison.matches_line_another_body_differs_on_line",
                "Matches line {line}. Another body differs on line {different}.",
                line, different)
            line != null -> tr("receiver_log_comparison.matches_line_of_the_pasted_log", "Matches line {line} of the pasted log.", line)
            different != null -> tr("receiver_log_comparison.same_event_id_on_line_but_the",
                "Same event ID on line {different}, but the body differs.",
                different)
            receipt in absent -> tr("receiver_log_comparison.event_id_absent_from_the_pasted_log", "Event ID absent from the pasted log.")
            else -> null
        }
    }
}

/** One read-only receipt snapshot reused when a receiver log is edited. */
internal class ReceiverLogHistory(history: List<Receipt>) {
    private class Entry(val receipt: Receipt) {
        val body by lazy(LazyThreadSafetyMode.NONE) { CompletionWebhook.preview(receipt) }
    }

    private val local = buildMap {
        for (receipt in history) CompletionWebhook.receiptId(receipt)?.let { put(it, Entry(receipt)) }
    }

    companion object {
        private val id = Regex("[0-9a-f]{64}")
        // Only original unmodified Chunks JSON bodies can match.
        private val body = Regex("""\{"event":"[a-z_]{1,64}"(?:,"time":"[0-9T:.Z+-]{20,32}")?,"id":"([0-9a-f]{64})"\}""")
        const val MAX_CHARS = 200 * 128
    }

    fun compare(input: String, bodies: Boolean = false): ReceiverLogComparison? {
        if (input.length !in 1..MAX_CHARS) return null
        val lines = input.trimEnd('\r', '\n').lines()
        if (lines.size !in 1..128) return null
        val seen = mutableSetOf<String>()
        val matches = linkedMapOf<Receipt, Int>()
        val missing = mutableListOf<Int>()
        val repeated = mutableListOf<Int>()
        val changed = mutableListOf<Int>()
        val changedEvents = mutableMapOf<Receipt, Int>()
        lines.forEachIndexed { index, line ->
            val value = if (bodies) body.matchEntire(line)?.groupValues?.get(1) ?: return null
                else line.takeIf(id::matches) ?: return null
            val localEntry = local[value]
            val number = index + 1
            when {
                bodies && localEntry != null && localEntry.body != line -> {
                    changed += number
                    changedEvents.putIfAbsent(localEntry.receipt, number)
                }
                !seen.add(value) -> repeated += number
                localEntry == null -> missing += number
                else -> matches[localEntry.receipt] = number
            }
        }
        val absent = buildSet {
            for ((id, entry) in local) {
                if (id !in seen && entry.receipt !in changedEvents) add(entry.receipt)
            }
        }
        return ReceiverLogComparison(matches, missing, repeated, changed, changedEvents, absent)
    }
}
