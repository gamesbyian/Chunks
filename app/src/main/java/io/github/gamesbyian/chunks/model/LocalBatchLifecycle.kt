package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Reviewed bulk Start/Stop on the local device engine, one transfer at a time.
 * Anything other than a verified readback (uncertain, missing, failure)
 * halts the batch; nothing after it runs and nothing is retried.
 */
internal object LocalBatchLifecycle {
    const val MAX_ITEMS = 512

    data class Target(val infoHash: String, val stopped: Boolean)

    data class Report(
        val start: Boolean,
        val verified: Int,
        val skipped: Int,
        val haltedOn: String?,
        val notAttempted: Int,
        val haltedOutcome: LocalCommandOutcome? = null
    )

    fun run(targets: List<Target>, start: Boolean, command: (String, Boolean) -> LocalCommandOutcome): Report {
        val ids = targets.map { it.infoHash.lowercase(Locale.ROOT) }
        require(targets.isNotEmpty() && targets.size <= MAX_ITEMS) { tr("common.select_1_to_transfers",
            "Select 1 to {maxITEMS} transfers",
            MAX_ITEMS) }
        require(ids.all { Regex("[0-9a-f]{40}([0-9a-f]{24})?").matches(it) }) { tr("model.local_batch_lifecycle.unsupported_identity",
            "Unsupported identity") }
        require(ids.size == ids.toSet().size) { tr("model.local_batch_lifecycle.duplicate_identities", "Duplicate identities") }
        var verified = 0
        var skipped = 0
        for ((index, target) in targets.withIndex()) {
            if (target.stopped == !start) { skipped++; continue }
            val outcome = try { command(target.infoHash, start) } catch (_: RuntimeException) { null }
            if (outcome == LocalCommandOutcome.VERIFIED) verified++
            else return Report(start, verified, skipped, target.infoHash, targets.size - index - 1, outcome)
        }
        return Report(start, verified, skipped, null, 0)
    }

    fun describe(report: Report): String {
        val verb = if (report.start) tr("common.started_2", "started") else tr("common.stopped_3", "stopped")
        var text = tr("model.local_batch_lifecycle.confirmed_on_this_device",
            "{verified} confirmed {verb} on this device{detail}.",
            report.verified, verb, (if (report.skipped > 0) tr("model.local_batch_lifecycle.already", ", {skipped} already {verb}", report.skipped, verb) else ""))
        if (report.haltedOn != null) text += if (report.haltedOutcome == LocalCommandOutcome.REFUSED)
            tr("model.local_batch_lifecycle.halted_a_transfer_refused_start_were_not",
                " Halted: a transfer refused {start, select, yes {Start} other {Stop}}. {notAttempted} were not attempted. Review the " +
                "current registration and destination.",
                report.start, report.notAttempted)
        else tr("model.local_batch_lifecycle.halted_one_transfers_state_could_not_be",
            " Halted: one transfer's state could not be confirmed, so {notAttempted} were not attempted. Wait for a fresh list before " +
            "trying again.",
            report.notAttempted)
        return text
    }
}
