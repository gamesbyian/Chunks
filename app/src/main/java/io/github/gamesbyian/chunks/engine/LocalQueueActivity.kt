package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.engine.LocalTransferState as State
import io.github.gamesbyian.chunks.model.TorrentIdentity
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack
import io.github.gamesbyian.chunks.l10n.tr

internal enum class LocalSlot(val key: String) {
    DOWNLOADS("queue-downloads"), SEEDS("queue-seeds"), OVERALL("queue-overall"), CHECKING("queue-checking");

    private fun id() = when (this) {
        DOWNLOADS -> settings_pack.int_types.active_downloads
        SEEDS -> settings_pack.int_types.active_seeds
        OVERALL -> settings_pack.int_types.active_limit
        CHECKING -> settings_pack.int_types.active_checking
    }.swigValue()

    fun accepts(count: Int) = count in -1..10_000 && (this != CHECKING || count != 0)

    fun put(pack: SettingsPack, count: Int) { pack.setInteger(id(), count) }
    fun read(pack: SettingsPack) = pack.getInteger(id())
}

/** One read of the session settings and every registered job. Only managed jobs carry labels for impact review. */
internal data class LocalQueueActivity(
    val downloads: Int, val seeds: Int, val overall: Int, val checking: Int,
    val ignoreSlow: Boolean, val sessionHeld: Boolean, val jobs: List<Job>, val session: Any? = null
) {
    data class Job(val state: State, val paused: Boolean, val managed: Boolean, val error: Boolean,
        val registration: String = "", val title: String = "", val hash: String = "",
        val verifiedV2Identity: TorrentIdentity? = null, val position: Int = -1) {
        override fun toString() = "Local queue job (redacted)"
    }

    /** Never truncate the roster, silently drop an uncertain job or imply scheduler order. */
    fun managedImpact(): List<String>? {
        val automatic = jobs.filter { it.managed }
        if (automatic.isEmpty()) return emptyList()
        if (sessionHeld || automatic.size > 20 ||
            automatic.map { it.hash }.distinct().size != automatic.size ||
            automatic.map { it.registration }.distinct().size != automatic.size) return null
        return automatic.map { job ->
            val identity = job.verifiedV2Identity
            if (identity != null && (identity.v2 == null || identity.legacyLocator() != job.hash)) return null
            if (job.error || job.state == State.UNKNOWN || job.registration.isBlank() ||
                !job.hash.matches(Regex("[0-9a-f]{40}")) || job.title.isBlank() ||
                job.title.length > 200 || job.title.any {
                    it.isISOControl() || it.category in setOf(CharCategory.FORMAT,
                        CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)
                }) return null
            val activity = if (job.paused) tr("common.waiting", "Waiting") else "Unpaused"
            val topics = identity?.let { listOfNotNull(it.v1, it.v2).joinToString(" · ") } ?: job.hash
            "$activity · ${job.state.name.lowercase().replace('_', ' ')} · ${job.title} · $topics"
        }
    }

    override fun toString() = "Local queue activity (redacted)"

    fun report(): List<String> = buildList {
        fun cap(value: Int, category: Boolean = false) = when {
            value == -1 -> tr("common.unlimited_2", "unlimited")
            value < 0 -> "unknown"
            value == 0 && category -> tr("engine.local_queue_activity.no_automatic_slots", "no automatic slots")
            value == 0 -> tr("engine.local_queue_activity.zero_reported_effect_unconfirmed", "zero reported · effect unconfirmed")
            else -> value.toString()
        }
        add(tr("engine.local_queue_activity.native_automatic_limits_on_this_device", "Native automatic limits on this device"))
        add("Downloads · ${cap(downloads, true)}")
        add("Seeds · ${cap(seeds, true)}")
        add("Overall · ${cap(overall, true)}")
        add("Checking · ${cap(checking)}")
        add(tr("engine.local_queue_activity.slow_transfers_may_be_exempt",
            "Slow transfers · {ignoreSlow, select, yes {may be exempt} other {counted}}",
            ignoreSlow))
        val unpausedByState = IntArray(State.entries.size)
        var managed = 0
        var pausedManaged = 0
        var pausedManual = 0
        var errors = 0
        var unpausedWithoutError = 0
        for (job in jobs) {
            if (job.managed) managed++
            if (job.error) errors++
            if (job.paused) {
                if (job.managed) pausedManaged++ else pausedManual++
            } else if (!job.error) {
                unpausedWithoutError++
                unpausedByState[job.state.ordinal]++
            }
        }
        add(tr("engine.local_queue_activity.automatic_management_of_transfers",
            "Automatic management · {managed} of {jobsCount} transfers",
            managed, jobs.size))
        add(tr("engine.local_queue_activity.manual_starts_can_exceed_automatic_limits_these",
            "Manual starts can exceed automatic limits. These settings do not enforce a hard cap."))
        if (sessionHeld) add(tr("engine.local_queue_activity.session_paused_unpaused_transfer_flags_do_not",
            "Session paused. Unpaused transfer flags do not mean transfers are running."))
        add(tr("engine.local_queue_activity.unpaused_without_a_native_error",
            "Unpaused without a native error · {unpausedWithoutError}",
            unpausedWithoutError))
        fun count(state: State) = unpausedByState[state.ordinal]
        add("Downloading · ${count(State.DOWNLOADING)}")
        add(tr("engine.local_queue_activity.fetching_metadata",
            "Fetching metadata · {downloadingMETADATA}",
            count(State.DOWNLOADING_METADATA)))
        add(tr("engine.local_queue_activity.checking_files_or_resume_data",
            "Checking files or resume data · {checking}",
            count(State.CHECKING)))
        add(tr("engine.local_queue_activity.finished_selected_files", "Finished selected files · {finished}", count(State.FINISHED)))
        add("Seeding · ${count(State.SEEDING)}")
        add(tr("engine.local_queue_activity.unknown_state", "Unknown state · {unknown}", count(State.UNKNOWN)))
        add(tr("engine.local_queue_activity.paused_under_automatic_management",
            "Paused under automatic management · {pausedManaged}",
            pausedManaged))
        add(tr("engine.local_queue_activity.paused_outside_automatic_management",
            "Paused outside automatic management · {pausedManual}",
            pausedManual))
        add(tr("engine.local_queue_activity.native_errors_across_all_groups", "Native errors across all groups · {errors}", errors))
    }
}
