package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import java.io.IOException
import org.json.JSONArray

/** A point-in-time description of the jobs involved in one reviewed native slot limit. */
@ConsistentCopyVisibility
internal data class TransmissionQueueActivity private constructor(private val rows: List<Row>) : QueueLimitActivity {
    private data class Row(val id: Long, val hash: String, val position: Int, val status: Int, val name: String)

    override fun preview(field: QueueField, target: QueueTarget, reviewed: NativeQueue): List<String>? {
        if (field == QueueField.EXEMPT_SLOW || field == QueueField.STALLED_MINUTES) {
            if (reviewed.stalledMinutes == null || ClientQueueEditor.representable(reviewed, field, target) != null) return null
            val (count, involved) = sample(3..6)
            return buildList {
                add("Stalled interval · ${reviewed.stalledMinutes} minutes")
                if (target is QueueTarget.Minutes) add(if (reviewed.exemptSlow == true)
                    "A shorter interval may free slots sooner. A longer interval can delay waiting jobs."
                    else "Exemption is off. The interval takes effect only if exemption is enabled.")
                add("Waiting or active downloads and seeds · $count")
                involved.forEach { add("Queue position ${it.position + 1} · ${it.name}") }
                if (count > 8) add("Showing 8 of $count jobs in native queue order.")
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
                return listOf("Saved ${mode.first} slots · $saved → ${target.count}",
                    "The queue stays unlimited. No slots are added or removed now.")
            }
            QueueTarget.Unlimited -> Long.MAX_VALUE
            is QueueTarget.Slots -> target.count
            is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> return null
        }
        if (after == before) return listOf("The reviewed ${mode.first} limit is already set.")
        val state = if (after > before) mode.second else mode.second + 1
        val (count, relevant) = sample(state..state)
        return buildList {
            if (after > before) {
                add("Waiting for a ${mode.first} slot · $count")
                add("Transmission can start eligible waiting jobs when slots become available.")
            } else {
                add("Active ${mode.first} jobs in this read · $count")
                add("A lower limit can hold jobs. Transmission chooses which jobs run.")
            }
            relevant.forEach { row -> add("Queue position ${row.position + 1} · ${row.name}") }
            if (count > 8) add("Showing 8 of $count jobs in native queue order.")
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
            if (array.length() > ReviewedQueueRoster.MAX_ROWS) throw IOException("Transmission queue exceeds the review limit")
            val ordered = arrayOfNulls<Row>(array.length())
            val hashes = HashSet<String>()
            val ids = HashSet<Long>()
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: throw IOException("Missing Transmission queue row")
                val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: throw IOException("Invalid Transmission job ID")
                val hash = ClientHashes.requireHash(row.opt("hashString") as? String ?: throw IOException("Missing torrent hash"))
                val position = row.exactFileInteger("queuePosition")?.takeIf { it in 0 until array.length().toLong() }?.toInt()
                    ?: throw IOException("Incomplete Transmission queue positions")
                val status = row.exactFileInteger("status")?.takeIf { it in 0..6 }?.toInt()
                    ?: throw IOException("Unknown Transmission queue state")
                val name = (row.opt("name") as? String)?.takeIf { text -> text.length in 1..2048 && text.none {
                    it.isISOControl() || it.isBidiFormattingOrLineSeparator()
                } } ?: "Job name unavailable"
                if (ordered[position] != null || !hashes.add(hash) || !ids.add(id))
                    throw IOException("Ambiguous Transmission queue identity")
                ordered[position] = Row(id, hash, position, status, name)
            }
            return TransmissionQueueActivity(ordered.map { requireNotNull(it) })
        }
    }
}
