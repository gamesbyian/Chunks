package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject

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
        val active = rows.filter { it.state != "Paused" }
        fun full(limit: NativeQueue.Limit, count: Int) = limit.limited && count >= limit.slots
        return full(requireNotNull(limits.total), active.size) ||
            full(if (target.finished) limits.seeds else limits.downloads, active.count { it.finished == target.finished })
    }

    override fun preview(field: QueueField, target: QueueTarget, reviewed: NativeQueue): List<String>? {
        if (reviewed.queueing != null || reviewed.total == null || reviewed.checking != null ||
            ClientQueueEditor.representable(reviewed, field, target) != null) return null
        return buildList {
            add("Observed on Deluge · ${rows.size} transfers")
            for (state in states) {
                val count = rows.count { it.state == state }
                if (count > 0 || state in listOf("Downloading", "Seeding", "Queued")) add("$state · $count")
            }
            add("Automatic management configured · ${rows.count { it.automatic }}")
            add("Download and seed limits interact with the overall limit. Deluge may pause or admit jobs. " +
                "Slow or manually managed transfers may be exempt. Reported states do not establish slot use.")
            if (target == QueueTarget.Slots(0)) add("Zero is a numeric limit. Unlimited is a separate choice.")
            val ordered = rows.sortedWith(compareBy<Row> { it.state == "Paused" }
                .thenBy { if (it.position < 0) Long.MAX_VALUE else it.position })
            ordered.take(12).forEach { row ->
                val group = if (row.state == "Queued") {
                    if (row.finished) "Queued, reported finished" else "Queued, reported unfinished"
                } else row.state
                val management = if (row.automatic) "automatic" else "manual"
                add("$group · $management · ${row.name}")
            }
            if (rows.size > 12) add("Showing 12 of ${rows.size} transfers. All are checked again before Apply.")
        }
    }

    companion object {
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
