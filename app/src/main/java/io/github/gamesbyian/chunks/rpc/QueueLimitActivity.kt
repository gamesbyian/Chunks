package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import org.json.JSONArray
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Equality covers all observed jobs, including those outside the visible preview. */
internal sealed interface QueueLimitActivity {
    fun preview(field: QueueField, target: QueueTarget, reviewed: NativeQueue): List<String>?
}

/** Client-wide preference review only. A WebUI locator is never authority to mutate a job. */
@ConsistentCopyVisibility
internal data class QBittorrentQueueActivity private constructor(private val rows: List<Row>) : QueueLimitActivity {
    private enum class Group(private val labelMessage: Message, val field: QueueField?) {
        DOWNLOAD(message("common.downloading", "Downloading"), QueueField.DOWNLOADS), SEED(message("common.seeding", "Seeding"), QueueField.SEEDS),
        WAIT_DOWNLOAD(message("common.waiting_to_download", "Waiting to download"), QueueField.DOWNLOADS), WAIT_SEED(message("common.waiting_to_seed", "Waiting to seed"), QueueField.SEEDS),
        CHECK(message("common.checking_2", "Checking"), QueueField.CHECKING), METADATA(message("common.fetching_metadata", "Fetching metadata"), QueueField.DOWNLOADS),
        STOPPED(message("common.stopped_2", "Stopped"), null), OTHER(message("rpc.queue_limit_activity.other_or_unknown", "Other or unknown"), null);
        val label: String get() = labelMessage.text
    }

    private data class Row(val locator: String, val added: Long, val state: String, val forced: Boolean,
        val priority: Long, val name: String) {
        val group = when (state) {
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
        val seed = target.state.endsWith("UP")
        val cap = if (seed) limits.seeds else limits.downloads
        val field = if (seed) QueueField.SEEDS else QueueField.DOWNLOADS
        var active = 0
        var relevant = 0
        for (row in rows) {
            when (row.group) {
                Group.WAIT_DOWNLOAD, Group.WAIT_SEED, Group.STOPPED -> continue
                Group.OTHER -> return true
                else -> Unit
            }
            active++
            if (row.group.field == field) relevant++
        }
        return limits.total?.let { it.limited && active >= it.slots } == true || cap.limited && relevant >= cap.slots
    }

    override fun preview(field: QueueField, target: QueueTarget, reviewed: NativeQueue): List<String>? {
        if (reviewed.queueing == null || ClientQueueEditor.representable(reviewed, field, target) != null) return null
        val enabled = if (field == QueueField.QUEUEING) (target as QueueTarget.Switch).on else reviewed.queueing
        val counts = IntArray(Group.entries.size)
        val examples = ArrayList<Row>(8)
        val broad = field.isSwitch || field.thresholdKey != null || field == QueueField.TOTAL
        var relevant = 0
        var forced = 0
        for (row in rows) {
            counts[row.group.ordinal]++
            if (row.forced) forced++
            if (row.group.field == field || broad && row.group != Group.STOPPED) {
                relevant++
                if (examples.size < 8) examples.add(row)
            }
        }
        return buildList {
            add(tr("rpc.queue_limit_activity.observed_on_qbittorrent_transfers",
                "Observed on qBittorrent · {rowsCount} transfers",
                rows.size))
            for (group in Group.entries) {
                val count = counts[group.ordinal]
                if (count > 0 || group == Group.DOWNLOAD || group == Group.SEED || group == Group.CHECK)
                    add("${group.label} · $count")
            }
            add(tr("rpc.queue_limit_activity.forced_across_these_groups", "Forced across these groups · {forced}", forced))
            add(tr("rpc.queue_limit_activity.these_are_reported_states_including_stalled_jobs",
                "These are reported states, including stalled jobs. Forced and slow transfers may not count against slots."))
            when {
                field.thresholdKey != null && reviewed.exemptSlow == false ->
                    add(tr("rpc.queue_limit_activity.saved_for_later_slow_transfers_still_count",
                        "Saved for later. Slow transfers still count until the exemption is enabled."))
                field == QueueField.CHECKING -> add(tr("rpc.queue_limit_activity.changing_check_concurrency_may_change_how_many",
                    "Changing check concurrency may change how many files are verified at once."))
                !enabled -> add(tr("rpc.queue_limit_activity.with_queueing_off_download_seed_and_overall",
                    "With queueing off, download, seed and overall limits do not restrict activity."))
                else -> add(tr("rpc.queue_limit_activity.download_and_seed_limits_apply_alongside_the",
                    "Download and seed limits apply alongside the overall limit. qBittorrent decides which jobs wait or resume."))
            }
            examples.forEach { add("${it.group.label}${if (it.forced) " (forced)" else ""} · ${it.name}") }
            if (relevant > 8) add(tr("rpc.queue_limit_activity.showing_8_of_related_transfers",
                "Showing 8 of {relevant} related transfers.",
                relevant))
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
                } ?: tr("common.job_name_unavailable", "Job name unavailable")
                Row(locator, requireNotNull(job.exactFileInteger("added_on")?.takeIf { it > 0 }),
                    state, forced || state.startsWith("forced"), requireNotNull(job.exactFileInteger("priority")), name)
            }
            return QBittorrentQueueActivity(rows.sortedBy { it.locator })
        }
    }
}
