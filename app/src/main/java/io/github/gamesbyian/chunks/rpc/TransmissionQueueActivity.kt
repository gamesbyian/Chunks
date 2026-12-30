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
            val involved = rows.filter { it.status in 3..6 }
            return buildList {
                add("Stalled interval · ${reviewed.stalledMinutes} minutes")
                if (target is QueueTarget.Minutes) add(if (reviewed.exemptSlow == true)
                    "A shorter interval may free slots sooner. A longer interval can delay waiting jobs."
                    else "Exemption is off. The interval takes effect only if exemption is enabled.")
                add("Waiting or active downloads and seeds · ${involved.size}")
                involved.take(8).forEach { add("Queue position ${it.position + 1} · ${it.name}") }
                if (involved.size > 8) add("Showing 8 of ${involved.size} jobs in native queue order.")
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
                return listOf("Saved $mode slots · $saved → ${target.count}",
                    "The queue stays unlimited. No slots are added or removed now.")
            }
            QueueTarget.Unlimited -> Long.MAX_VALUE
            is QueueTarget.Slots -> target.count
            is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> return null
        }
        val relevant = if (after > before) rows.filter { it.status == mode.second }
            else rows.filter { it.status == mode.second + 1 }
        return buildList {
            if (after == before) {
                add("The reviewed ${mode.first} limit is already set.")
                return@buildList
            }
            if (after > before) {
                add("Waiting for a ${mode.first} slot · ${relevant.size}")
                add("Transmission can start eligible waiting jobs when slots become available.")
            } else {
                add("Active ${mode.first} jobs in this read · ${relevant.size}")
                add("A lower limit can hold jobs. Transmission chooses which jobs run.")
            }
            relevant.take(8).forEach { row -> add("Queue position ${row.position + 1} · ${row.name}") }
            if (relevant.size > 8) add("Showing 8 of ${relevant.size} jobs in native queue order.")
        }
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
