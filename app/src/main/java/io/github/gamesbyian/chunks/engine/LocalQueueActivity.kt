package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.engine.LocalTransferState as State

/** One read of the session settings and every registered job. No paths or transfer names. */
internal data class LocalQueueActivity(
    val downloads: Int, val seeds: Int, val overall: Int, val checking: Int,
    val ignoreSlow: Boolean, val sessionHeld: Boolean, val jobs: List<Job>
) {
    data class Job(val state: State, val paused: Boolean, val managed: Boolean, val error: Boolean)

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
        add("Overall · ${cap(overall)}")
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
