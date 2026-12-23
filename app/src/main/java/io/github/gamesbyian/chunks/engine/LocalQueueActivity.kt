package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.engine.LocalTransferState as State
import io.github.gamesbyian.chunks.model.TorrentIdentity
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack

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
            val activity = if (job.paused) "Waiting" else "Unpaused"
            val topics = identity?.let { listOfNotNull(it.v1, it.v2).joinToString(" · ") } ?: job.hash
            "$activity · ${job.state.name.lowercase().replace('_', ' ')} · ${job.title} · $topics"
        }
    }

    override fun toString() = "Local queue activity (redacted)"

    fun report(): List<String> = buildList {
        fun cap(value: Int, category: Boolean = false) = when {
            value == -1 -> "unlimited"
            value < 0 -> "unknown"
            value == 0 && category -> "no automatic slots"
            value == 0 -> "zero reported · effect unconfirmed"
            else -> value.toString()
        }
        add("Native automatic limits on this device")
        add("Downloads · ${cap(downloads, true)}")
        add("Seeds · ${cap(seeds, true)}")
        add("Overall · ${cap(overall, true)}")
        add("Checking · ${cap(checking)}")
        add("Slow transfers · " + if (ignoreSlow) "may be exempt" else "counted")
        add("Automatic management · ${jobs.count { it.managed }} of ${jobs.size} transfers")
        add("Manual starts can exceed automatic limits. These settings do not enforce a hard cap.")
        if (sessionHeld) add("Session paused. Unpaused transfer flags do not mean transfers are running.")
        val unpaused = jobs.filter { !it.paused && !it.error }
        add("Unpaused without a native error · ${unpaused.size}")
        fun count(vararg states: State) = unpaused.count { it.state in states }
        add("Downloading · ${count(State.DOWNLOADING)}")
        add("Fetching metadata · ${count(State.DOWNLOADING_METADATA)}")
        add("Checking files or resume data · ${count(State.CHECKING)}")
        add("Finished selected files · ${count(State.FINISHED)}")
        add("Seeding · ${count(State.SEEDING)}")
        add("Unknown state · ${count(State.UNKNOWN)}")
        add("Paused under automatic management · ${jobs.count { it.paused && it.managed }}")
        add("Paused outside automatic management · ${jobs.count { it.paused && !it.managed }}")
        add("Native errors across all groups · ${jobs.count { it.error }}")
    }
}
