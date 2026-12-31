package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import java.io.IOException
import org.json.JSONArray
import io.github.gamesbyian.chunks.l10n.tr

/** A point-in-time description of the jobs involved in one reviewed native slot limit. */
@ConsistentCopyVisibility
internal data class TransmissionQueueActivity private constructor(private val rows: List<Row>) : QueueLimitActivity {
    private data class Row(val id: Long, val hash: String, val position: Int, val status: Int, val name: String)

    override fun preview(field: QueueField, target: QueueTarget, reviewed: NativeQueue): List<String>? {
        if (field == QueueField.EXEMPT_SLOW || field == QueueField.STALLED_MINUTES) {
            if (reviewed.stalledMinutes == null || ClientQueueEditor.representable(reviewed, field, target) != null) return null
            val (count, involved) = sample(3..6)
            return buildList {
                add(tr("rpc.transmission_queue_activity.stalled_interval_minutes",
                    "Stalled interval · {stalledMinutes} minutes",
                    reviewed.stalledMinutes))
                if (target is QueueTarget.Minutes) add(if (reviewed.exemptSlow == true)
                    tr("rpc.transmission_queue_activity.a_shorter_interval_may_free_slots_sooner",
                        "A shorter interval may free slots sooner. A longer interval can delay waiting jobs.")
                    else tr("rpc.transmission_queue_activity.exemption_is_off_the_interval_takes_effect",
                        "Exemption is off. The interval takes effect only if exemption is enabled."))
                add(tr("rpc.transmission_queue_activity.waiting_or_active_downloads_and_seeds",
                    "Waiting or active downloads and seeds · {count}",
                    count))
                involved.forEach { add(tr("rpc.transmission_queue_activity.queue_position",
                    "Queue position {position} · {name}",
                    it.position + 1, it.name)) }
                if (count > 8) add(tr("rpc.transmission_queue_activity.showing_8_of_jobs_in_native_queue",
                    "Showing 8 of {count} jobs in native queue order.",
                    count))
            }
        }
        val mode = when (field) {
            QueueField.DOWNLOADS -> "download" to 3
            QueueField.SEEDS -> "seeding" to 5
            else -> return null
        }
        val current = ClientQueueEditor.limitOf(reviewed, field) ?: return null
        val before = if (current.limited) current.slots else Long.MAX_VALUE
        val after = when (target) {
            is QueueTarget.StoredSlots -> {
                val saved = ClientQueueEditor.storedSlots(reviewed, field) ?: return null
                return listOf(tr("rpc.transmission_queue_activity.saved_slots",
                    "Saved {modeFirst} slots · {saved} → {targetCount}",
                    mode.first, saved, target.count),
                    tr("rpc.transmission_queue_activity.the_queue_stays_unlimited_no_slots_are",
                        "The queue stays unlimited. No slots are added or removed now."))
            }
            QueueTarget.Unlimited -> Long.MAX_VALUE
            is QueueTarget.Slots -> target.count
            is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> return null
        }
        if (after == before) return listOf(tr("rpc.transmission_queue_activity.the_reviewed_limit_is_already_set",
            "The reviewed {modeFirst} limit is already set.",
            mode.first))
        val state = if (after > before) mode.second else mode.second + 1
        val (count, relevant) = sample(state..state)
        return buildList {
            if (after > before) {
                add(tr("rpc.transmission_queue_activity.waiting_for_a_slot", "Waiting for a {modeFirst} slot · {count}", mode.first, count))
                add(tr("rpc.transmission_queue_activity.transmission_can_start_eligible_waiting_jobs_when",
                    "Transmission can start eligible waiting jobs when slots become available."))
            } else {
                add(tr("rpc.transmission_queue_activity.active_jobs_in_this_read",
                    "Active {modeFirst} jobs in this read · {count}",
                    mode.first, count))
                add(tr("rpc.transmission_queue_activity.a_lower_limit_can_hold_jobs_transmission",
                    "A lower limit can hold jobs. Transmission chooses which jobs run."))
            }
            relevant.forEach { row -> add(tr("rpc.transmission_queue_activity.queue_position_2",
                "Queue position {position} · {rowName}",
                row.position + 1, row.name)) }
            if (count > 8) add(tr("rpc.transmission_queue_activity.showing_8_of_jobs_in_native_queue",
                "Showing 8 of {count} jobs in native queue order.",
                count))
        }
    }

    private fun sample(states: IntRange): Pair<Int, List<Row>> {
        val examples = ArrayList<Row>(8)
        var count = 0
        for (row in rows) if (row.status in states) {
            count++
            if (examples.size < 8) examples.add(row)
        }
        return count to examples
    }

    override fun toString() = "Transmission queue activity (redacted)"

    companion object {
        val fields = listOf("id", "hashString", "queuePosition", "status", "name")

        fun read(array: JSONArray): TransmissionQueueActivity {
            if (array.length() > ReviewedQueueRoster.MAX_ROWS) throw IOException(tr("rpc.transmission_queue_activity.transmission_queue_exceeds_the_review_limit",
                "Transmission queue exceeds the review limit"))
            val ordered = arrayOfNulls<Row>(array.length())
            val hashes = HashSet<String>()
            val ids = HashSet<Long>()
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: throw IOException(tr("rpc.transmission_queue_activity.missing_transmission_queue_row",
                    "Missing Transmission queue row"))
                val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: throw IOException(tr("rpc.transmission_queue_activity.invalid_transmission_job_id",
                    "Invalid Transmission job ID"))
                val hash = ClientHashes.requireHash(row.opt("hashString") as? String ?: throw IOException(tr("rpc.transmission_queue_activity.missing_torrent_hash",
                    "Missing torrent hash")))
                val position = row.exactFileInteger("queuePosition")?.takeIf { it in 0 until array.length().toLong() }?.toInt()
                    ?: throw IOException(tr("rpc.transmission_queue_activity.incomplete_transmission_queue_positions",
                        "Incomplete Transmission queue positions"))
                val status = row.exactFileInteger("status")?.takeIf { it in 0..6 }?.toInt()
                    ?: throw IOException(tr("rpc.transmission_queue_activity.unknown_transmission_queue_state",
                        "Unknown Transmission queue state"))
                val name = (row.opt("name") as? String)?.takeIf { text -> text.length in 1..2048 && text.none {
                    it.isISOControl() || it.isBidiFormattingOrLineSeparator()
                } } ?: tr("common.job_name_unavailable", "Job name unavailable")
                if (ordered[position] != null || !hashes.add(hash) || !ids.add(id))
                    throw IOException(tr("rpc.transmission_queue_activity.ambiguous_transmission_queue_identity",
                        "Ambiguous Transmission queue identity"))
                ordered[position] = Row(id, hash, position, status, name)
            }
            return TransmissionQueueActivity(ordered.map { requireNotNull(it) })
        }
    }
}
