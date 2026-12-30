package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import org.json.JSONArray

/** Equality covers all observed jobs, including those outside the visible preview. */
internal sealed interface QueueLimitActivity {
    fun preview(field: QueueField, target: QueueTarget, reviewed: NativeQueue): List<String>?
}

/** Client-wide preference review only. A WebUI locator is never authority to mutate a job. */
@ConsistentCopyVisibility
internal data class QBittorrentQueueActivity private constructor(private val rows: List<Row>) : QueueLimitActivity {
    private enum class Group(val label: String, val field: QueueField?) {
        DOWNLOAD("Downloading", QueueField.DOWNLOADS), SEED("Seeding", QueueField.SEEDS),
        WAIT_DOWNLOAD("Waiting to download", QueueField.DOWNLOADS), WAIT_SEED("Waiting to seed", QueueField.SEEDS),
        CHECK("Checking", QueueField.CHECKING), METADATA("Fetching metadata", QueueField.DOWNLOADS),
        STOPPED("Stopped", null), OTHER("Other or unknown", null)
    }

    private data class Row(val locator: String, val added: Long, val state: String, val forced: Boolean,
        val priority: Long, val name: String) {
        val group get() = when (state) {
            "downloading", "stalledDL", "forcedDL" -> Group.DOWNLOAD
            "uploading", "stalledUP", "forcedUP" -> Group.SEED
            "queuedDL" -> Group.WAIT_DOWNLOAD
            "queuedUP" -> Group.WAIT_SEED
            "checkingDL", "checkingUP", "checkingResumeData" -> Group.CHECK
            "metaDL", "forcedMetaDL" -> Group.METADATA
            "stoppedDL", "stoppedUP", "pausedDL", "pausedUP" -> Group.STOPPED
            else -> Group.OTHER
        }
    }

    fun pressure(hash: String, limits: NativeQueue): Boolean {
        val target = rows.single { it.locator == hash }
        require(target.group == Group.STOPPED)
        val active = rows.filter { it.group !in setOf(Group.WAIT_DOWNLOAD, Group.WAIT_SEED, Group.STOPPED) }
        val seed = target.state.endsWith("UP")
        val cap = if (seed) limits.seeds else limits.downloads
        val field = if (seed) QueueField.SEEDS else QueueField.DOWNLOADS
        return active.any { it.group == Group.OTHER } ||
            limits.total?.let { it.limited && active.size >= it.slots } == true ||
            cap.limited && active.count { it.group.field == field } >= cap.slots
    }

    override fun preview(field: QueueField, target: QueueTarget, reviewed: NativeQueue): List<String>? {
        if (reviewed.queueing == null || ClientQueueEditor.representable(reviewed, field, target) != null) return null
        val enabled = if (field == QueueField.QUEUEING) (target as QueueTarget.Switch).on else reviewed.queueing
        val relevant = rows.filter { it.group.field == field ||
            (field.isSwitch || field.thresholdKey != null || field == QueueField.TOTAL) && it.group != Group.STOPPED }
        return buildList {
            add("Observed on qBittorrent · ${rows.size} transfers")
            for (group in Group.entries) {
                val count = rows.count { it.group == group }
                if (count > 0 || group in listOf(Group.DOWNLOAD, Group.SEED, Group.CHECK)) add("${group.label} · $count")
            }
            add("Forced across these groups · ${rows.count { it.forced }}")
            add("These are reported states, including stalled jobs. Forced and slow transfers may not count against slots.")
            when {
                field.thresholdKey != null && reviewed.exemptSlow == false ->
                    add("Saved for later. Slow transfers still count until the exemption is enabled.")
                field == QueueField.CHECKING -> add("Changing check concurrency may change how many files are verified at once.")
                !enabled -> add("With queueing off, download, seed and overall limits do not restrict activity.")
                else -> add("Download and seed limits apply alongside the overall limit. qBittorrent decides which jobs wait or resume.")
            }
            relevant.take(8).forEach { add("${it.group.label}${if (it.forced) " (forced)" else ""} · ${it.name}") }
            if (relevant.size > 8) add("Showing 8 of ${relevant.size} related transfers.")
        }
    }

    override fun toString() = "qBittorrent queue activity (redacted)"

    companion object {
        fun read(array: JSONArray): QBittorrentQueueActivity {
            require(array.length() <= ReviewedQueueRoster.MAX_ROWS)
            val seen = HashSet<String>()
            val rows = List(array.length()) { index ->
                val job = requireNotNull(array.optJSONObject(index))
                val locator = ClientHashes.requireHash(requireNotNull(job.opt("hash") as? String))
                require(seen.add(locator))
                val state = requireNotNull(job.opt("state") as? String)
                val forced = requireNotNull(job.opt("force_start") as? Boolean)
                val name = (job.opt("name") as? String)?.takeIf { text ->
                    text.length in 1..2048 && text.none { it.isISOControl() ||
                        it.isBidiFormattingOrLineSeparator() }
                } ?: "Job name unavailable"
                Row(locator, requireNotNull(job.exactFileInteger("added_on")?.takeIf { it > 0 }),
                    state, forced || state.startsWith("forced"), requireNotNull(job.exactFileInteger("priority")), name)
            }
            return QBittorrentQueueActivity(rows.sortedBy { it.locator })
        }
    }
}
