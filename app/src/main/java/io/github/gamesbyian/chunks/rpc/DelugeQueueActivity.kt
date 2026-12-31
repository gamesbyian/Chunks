package io.github.gamesbyian.chunks.rpc

import java.util.PriorityQueue
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** The daemon's configured management preference is distinct from a job's current state. */
@ConsistentCopyVisibility
internal data class DelugeQueueActivity private constructor(private val rows: List<Row>) : QueueLimitActivity {
    private data class Row(val locator: String, val added: Long, val position: Long, val state: String,
        val finished: Boolean, val automatic: Boolean, val name: String) {
        override fun toString() = "Deluge queue observation (redacted)"
    }

    override fun toString() = "Deluge queue activity (redacted)"

    fun pressure(hash: String, limits: NativeQueue): Boolean {
        val target = rows.single { it.locator == hash }
        require(target.state == "Paused")
        var active = 0
        var relevant = 0
        for (row in rows) if (row.state != "Paused") {
            active++
            if (row.finished == target.finished) relevant++
        }
        fun full(limit: NativeQueue.Limit, count: Int) = limit.limited && count >= limit.slots
        return full(requireNotNull(limits.total), active) ||
            full(if (target.finished) limits.seeds else limits.downloads, relevant)
    }

    override fun preview(field: QueueField, target: QueueTarget, reviewed: NativeQueue): List<String>? {
        if (reviewed.queueing != null || reviewed.total == null || reviewed.checking != null ||
            ClientQueueEditor.representable(reviewed, field, target) != null) return null
        val counts = mutableMapOf<String, Int>()
        val examples = PriorityQueue(previewCount, previewOrder.reversed())
        var automatic = 0
        for (row in rows) {
            counts[row.state] = (counts[row.state] ?: 0) + 1
            if (row.automatic) automatic++
            if (examples.size < previewCount) examples.add(row)
            else if (previewOrder.compare(row, examples.element()) < 0) {
                examples.remove()
                examples.add(row)
            }
        }
        return buildList {
            add(tr("rpc.deluge_queue_activity.observed_on_deluge_transfers", "Observed on Deluge · {rowsCount} transfers", rows.size))
            for (state in states) {
                val count = counts[state] ?: 0
                if (count > 0 || state in listOf("Downloading", "Seeding", "Queued")) add("$state · $count")
            }
            add(tr("rpc.deluge_queue_activity.automatic_management_configured", "Automatic management configured · {automatic}", automatic))
            add(tr("rpc.deluge_queue_activity.download_and_seed_limits_interact_with_the",
                "Download and seed limits interact with the overall limit. Deluge may pause or admit jobs. Slow or manually managed " +
                "transfers may be exempt. Reported states do not establish slot use."))
            if (target == QueueTarget.Slots(0)) add(tr("rpc.deluge_queue_activity.zero_is_a_numeric_limit_unlimited_is",
                "Zero is a numeric limit. Unlimited is a separate choice."))
            examples.sortedWith(previewOrder).forEach { row ->
                val group = if (row.state == "Queued") {
                    if (row.finished) tr("rpc.deluge_queue_activity.queued_reported_finished", "Queued, reported finished") else tr("rpc.deluge_queue_activity.queued_reported_unfinished",
                        "Queued, reported unfinished")
                } else row.state
                val management = if (row.automatic) "automatic" else "manual"
                add("$group · $management · ${row.name}")
            }
            if (rows.size > previewCount) add(tr("rpc.deluge_queue_activity.showing_of_transfers_all_are_checked_again",
                "Showing {previewCount} of {rowsCount} transfers. All are checked again before Apply.",
                previewCount, rows.size))
        }
    }

    companion object {
        private const val previewCount = 12
        private val previewOrder = compareBy<Row> { it.state == "Paused" }
            .thenBy { if (it.position < 0) Long.MAX_VALUE else it.position }
            .thenBy { it.locator }
        private val states = listOf("Downloading", "Seeding", "Queued", "Checking", "Paused", "Moving", "Error")
        fun read(roster: JSONObject): DelugeQueueActivity {
            require(roster.length() <= ReviewedQueueRoster.MAX_ROWS)
            val seen = mutableSetOf<String>()
            val rows = roster.keys().asSequence().map { key ->
                val locator = ClientHashes.requireHash(key)
                require(seen.add(locator))
                val job = requireNotNull(roster.optJSONObject(key))
                val name = requireNotNull(job.opt("name") as? String)
                require(name.isNotBlank() && name.length <= 256 && name.none {
                    it.isISOControl() || it.category in setOf(CharCategory.FORMAT,
                        CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)
                })
                Row(locator, requireNotNull(job.exactFileInteger("time_added")?.takeIf { it > 0 }),
                    requireNotNull(job.exactFileInteger("queue")?.takeIf { it in -1L..Int.MAX_VALUE.toLong() }),
                    requireNotNull((job.opt("state") as? String)?.takeIf { it in states }),
                    requireNotNull(job.opt("is_finished") as? Boolean),
                    requireNotNull(job.opt("is_auto_managed") as? Boolean), name)
            }.sortedBy { it.locator }.toList()
            return DelugeQueueActivity(rows)
        }
    }
}
