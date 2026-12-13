package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONArray

/** Snapshot for an explicit Details Start only. No portable or durable hash association is made here. */
internal class QBittorrentAdmission private constructor(
    private val owner: Any,
    private val session: Any,
    val limits: NativeQueue,
    val countsSlow: Boolean,
    val jobs: List<Job>,
    val target: Job,
) {
    enum class Mode { WAIT, FORCE, MAKE_ROOM }
    enum class State { STOPPED, ACTIVE, WAITING, FORCED, TRANSITION }
    class Job(val key: Key, val state: State, val details: String) {
        val seed get() = key.priority == 0L
        val hash get() = key.hash
        val name get() = key.name
        override fun toString() = "qBittorrent job (redacted)"
    }
    data class Key(val hash: String, val name: String, val added: Long, val priority: Long,
        private val place: String, private val staging: String, private val size: Long) {
        override fun toString() = "qBittorrent registration (redacted)"
    }
    val active = jobs.filter { it.state == State.ACTIVE || it.state == State.FORCED }
    private fun NativeQueue.Limit.ceiling() = if (limited) slots else Long.MAX_VALUE
    val downloads = active.count { !it.seed }
    val seeds = active.size - downloads
    private val total = requireNotNull(limits.total).ceiling()
    private val maxDownloads = limits.downloads.ceiling()
    private val maxSeeds = limits.seeds.ceiling()
    private val categoryFull = if (target.seed) seeds.toLong() == maxSeeds else downloads.toLong() == maxDownloads
    val ready = countsSlow && total > 0 && active.size <= total && downloads <= maxDownloads && seeds <= maxSeeds &&
        (if (target.seed) maxSeeds else maxDownloads) > 0 && (categoryFull || active.size.toLong() == total) &&
        jobs.all { it.state == State.STOPPED || it.state == State.ACTIVE } && target.state == State.STOPPED

    // A download can displace an active seed at a binding overall cap, even in last position.
    val canForce = ready && !target.seed && seeds == 0
    val canWait = canForce && active.all { it.key.priority < target.key.priority }

    fun boundTo(client: Any, generation: Any) = owner === client && session === generation

    fun permits(mode: Mode, stops: Set<String>, removals: Set<String> = emptySet()) =
        ready && stops.containsAll(removals) && when (mode) {
        Mode.WAIT -> stops.isEmpty() && canWait
        Mode.FORCE -> stops.isEmpty() && canForce
        Mode.MAKE_ROOM -> stops.isNotEmpty() && active.map { it.hash }.containsAll(stops) &&
            (!categoryFull || active.any { it.hash in stops && it.seed == target.seed })
    }

    /** Readback-only. A hole left by the exact removal is never an actionable roster. */
    fun removalGap(rows: JSONArray, removed: String): Boolean {
        if (rows.length() != jobs.size - 1 || removed == jobs.last().hash || jobs.any { it.hash == removed && it.seed }) return false
        val prior = jobs.filterNot { it.hash == removed }.associate { it.hash to it.key.priority }.toMutableMap()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val position = prior.remove(row.exactFilePath("hash")) ?: return false
            if (row.exactFileInteger("priority") != position) return false
        }
        return prior.isEmpty()
    }

    fun matches(other: QBittorrentAdmission?, stopped: Set<String>, mode: Mode? = null,
        removed: Set<String> = emptySet()): Boolean {
        if (other == null || owner !== other.owner || session !== other.session || limits != other.limits ||
            countsSlow != other.countsSlow || target.hash != other.target.hash || !stopped.containsAll(removed) ||
            jobs.size - removed.size != other.jobs.size || !active.map { it.hash }.containsAll(stopped)) return false
        // qBittorrent compacts positions after deletion. Only approved absences may shift survivors.
        val survivors = jobs.filterNot { it.hash in removed }
        var rank = 0L
        return survivors.indices.all { index ->
            val old = survivors[index]
            val live = other.jobs[index]
            old.key.copy(priority = if (old.seed) 0L else ++rank) == live.key && live.state == when {
                old.hash in stopped -> State.STOPPED
                old !== target || mode == null -> old.state
                mode == Mode.FORCE -> State.FORCED
                mode == Mode.WAIT -> State.WAITING
                else -> State.ACTIVE
            }
        }
    }

    override fun toString() = "qBittorrent admission review (redacted)"

    companion object {
        /** Strict cohort: known v1 transfers, no competing waiters, no implicit slow-job exceptions. */
        fun read(owner: Any, session: Any, hash: String, limits: NativeQueue, countsSlow: Boolean,
            array: JSONArray): QBittorrentAdmission {
            require(array.length() <= ReviewedQueueRoster.MAX_ROWS)
            val downloads = JSONArray()
            for (index in 0 until array.length()) {
                val row = array.getJSONObject(index)
                if (row.exactFilePath("state").endsWith("UP")) ReviewedQueueRoster.requireSeedRegistration(row)
                else downloads.put(row)
            }
            val order = ReviewedQueueRoster.qBittorrent(owner, downloads)
            val rows = (0 until array.length()).map { i ->
                val row = array.getJSONObject(i)
                val id = row.exactFilePath("hash")
                val reported = when (row.opt("state")) {
                    "stoppedDL", "stoppedUP" -> State.STOPPED
                    "downloading", "stalledDL", "uploading", "stalledUP" -> State.ACTIVE
                    "queuedDL", "queuedUP" -> State.WAITING
                    "forcedDL", "forcedUP" -> State.FORCED
                    else -> throw IOException("This queue includes other transfer states")
                }
                // qBittorrent can update force_start before publishing its new native state.
                val forced = requireNotNull(row.opt("force_start") as? Boolean)
                val state = if (forced == (reported == State.FORCED)) reported else State.TRANSITION
                val size = requireNotNull(row.exactFileInteger("total_size")?.takeIf { it > 0 })
                val name = row.exactFilePath("name")
                require(name.length <= 2048 && name.none { it.isISOControl() || it.category in
                    setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR) })
                val key = Key(id, name, requireNotNull(row.exactFileInteger("added_on")),
                    if (row.exactFilePath("state").endsWith("UP")) 0L else requireNotNull(order.position(id)).toLong(), row.exactFilePath("save_path"),
                    row.getString("download_path"), size)
                val progress = exactProgressFraction(row.opt("progress"))?.let { "${(it * 100).toInt()}%" } ?: "Unknown progress"
                fun rate(field: String) = row.exactFileInteger(field)?.takeIf { it >= 0 }?.let { "$it B/s" } ?: "unknown"
                val ratio = exactWireDecimal(row.opt("ratio"))?.takeIf { it.signum() >= 0 }?.toString() ?: "unknown"
                Job(key, state, "$progress · Down ${rate("dlspeed")} · Up ${rate("upspeed")} · Ratio $ratio")
            }.sortedWith(compareBy<Job> { it.key.priority }.thenBy { it.hash })
            require(rows.map { it.hash }.toSet().size == rows.size)
            return QBittorrentAdmission(owner, session, limits, countsSlow, rows, rows.single { it.hash == hash })
        }
    }
}
