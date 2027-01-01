package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONArray
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

internal class UnqualifiedAdmissionVersion : IOException()

internal interface ReviewedAdmissionClient {
    /** Whether a Start on this [version] can be reviewed against the client's queue first. */
    fun reviewsStarts(version: String?): Boolean
    suspend fun reviewAdmission(hash: String): RemoteAdmission?
    suspend fun applyAdmissionStep(review: RemoteAdmission, mode: RemoteAdmission.Mode,
        selected: Set<String>, stopped: Set<String>, removals: Set<String> = emptySet()): ClientOperationOutcome
}


/** Snapshot for an explicit Details Start only. No portable or durable hash association is made here. */
internal class RemoteAdmission private constructor(
    private val owner: Any,
    private val session: Any,
    val limits: NativeQueue,
    val countsSlow: Boolean,
    val jobs: List<Job>,
    val target: Job,
    val stalledMinutes: Long? = null,
    private val version: String? = null,
) {
    enum class Mode { WAIT, FORCE, MAKE_ROOM }
    enum class State { STOPPED, ACTIVE, WAITING, FORCED, TRANSITION }
    class Job(val key: Key, val state: State, val details: String) {
        val seed get() = key.seed
        val hash get() = key.hash
        val name get() = key.name
        /** The key its receipts use, and the whole hash to show: a v2 or hybrid job's locator is shortened. */
        val receiptHash get() = key.registration?.receiptHash ?: hash
        val shownHash get() = key.registration?.identity?.v2 ?: hash
        val directory get() = key.directory
        override fun toString() = "Remote job (redacted)"
    }
    data class Key(val hash: String, val name: String, val added: Long, val priority: Long,
        private val place: String, private val staging: String, private val size: Long, private val nativeId: Long? = null,
        val seed: Boolean = priority == 0L,
        /** Set for a v2 or hybrid qBittorrent job, so every comparison covers its complete registration. */
        val registration: QBittorrentReportedIdentity? = null) {
        val directory get() = place
        override fun toString() = "Remote registration (redacted)"
    }
    val active = jobs.filter { it.state == State.ACTIVE || it.state == State.FORCED }
    private fun NativeQueue.Limit.ceiling() = if (limited) slots else Long.MAX_VALUE
    val downloads = active.count { !it.seed }
    val seeds = active.size - downloads
    val transmission get() = owner is TransmissionClient
    private val total = if (transmission) Long.MAX_VALUE else requireNotNull(limits.total).ceiling()
    private val maxDownloads = limits.downloads.ceiling()
    private val maxSeeds = limits.seeds.ceiling()
    private val categoryFull = if (target.seed) seeds.toLong() == maxSeeds else downloads.toLong() == maxDownloads
    // Registration removal needs independent evidence even when a Stop can release the same slot.
    val legacyQB = version == QBittorrentClient.LEGACY_TRANSFER_VERSION
    val stopOnly = legacyQB || version in delugeStopOnlyVersions ||
        version == TransmissionClient.NON_REMOVAL_ADMISSION_VERSION ||
        version in QBittorrentClient.stopOnlyAdmissionVersions
    val ready = countsSlow && total > 0 && active.size <= total && downloads <= maxDownloads && seeds <= maxSeeds &&
        (if (target.seed) maxSeeds else maxDownloads) > 0 && (categoryFull || active.size.toLong() == total) &&
        jobs.all { it.state == State.STOPPED || it.state == State.ACTIVE } && target.state == State.STOPPED

    // A download can displace an active seed at a binding overall cap, even in last position.
    val deluge get() = owner is DelugeClient
    private val rankedStart = ready && !deluge && (transmission || (!target.seed && seeds == 0))
    private val qualifiedQB = owner is QBittorrentClient && version in QBittorrentClient.admissionVersions
    val canForce = rankedStart || (ready && qualifiedQB)
    // With seeds present, only a full download category guarantees that a later-ranked
    // download has to wait. An overall limit alone can cause a seed to be displaced.
    private val queuedDownload = ready && categoryFull && !target.seed &&
        (qualifiedQB || deluge && jobs.last() === target)
    val canWait = (rankedStart || queuedDownload) &&
        active.all { it.seed != target.seed || it.key.priority < target.key.priority }

    fun onDelugeBuild(build: String?) = deluge && build in delugeAdmissionVersions && version == build

    fun boundTo(client: Any, generation: Any) = owner === client && session === generation

    fun permits(mode: Mode, stops: Set<String>, removals: Set<String> = emptySet()) =
        ready && (!stopOnly || removals.isEmpty()) && stops.containsAll(removals) && when (mode) {
        Mode.WAIT -> stops.isEmpty() && canWait
        Mode.FORCE -> stops.isEmpty() && canForce
        Mode.MAKE_ROOM -> stops.isNotEmpty() && active.map { it.hash }.containsAll(stops) &&
            (!categoryFull || active.any { it.hash in stops && it.seed == target.seed })
    }

    /** One Start needs at most one additional Stop on a settled, non-overcommitted roster.
     * Prefer the last eligible entry in native review order. Never propose a removal. */
    fun suggestStop(selected: Set<String>, excluded: Set<String>): Job? {
        if (!ready || selected.any { it in excluded } || permits(Mode.MAKE_ROOM, selected)) return null
        return active.lastOrNull { job ->
            job.hash !in selected && job.hash !in excluded && (!categoryFull || job.seed == target.seed)
        }?.takeIf { permits(Mode.MAKE_ROOM, selected + it.hash) }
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

    fun matches(other: RemoteAdmission?, stopped: Set<String>, mode: Mode? = null,
        removed: Set<String> = emptySet()): Boolean {
        if (other == null || version != other.version || owner !== other.owner || session !== other.session || limits != other.limits ||
            stalledMinutes != other.stalledMinutes || countsSlow != other.countsSlow || target.hash != other.target.hash || !stopped.containsAll(removed) ||
            jobs.size - removed.size != other.jobs.size || !active.map { it.hash }.containsAll(stopped)) return false
        // qBittorrent compacts positions after deletion. Only approved absences may shift survivors.
        val survivors = jobs.filterNot { it.hash in removed }
        var rank = 0L
        return survivors.indices.all { index ->
            val old = survivors[index]
            val live = other.jobs[index]
            old.key.copy(priority = if (old.seed && !transmission) 0L else ++rank) == live.key && live.state == when {
                old.hash in stopped -> State.STOPPED
                old !== target || mode == null -> old.state
                mode == Mode.FORCE && !transmission -> State.FORCED
                mode == Mode.WAIT -> State.WAITING
                else -> State.ACTIVE
            }
        }
    }

    override fun toString() = "Remote admission review (redacted)"

    companion object {
        /** Deluge 2.2.0 gives finished seeds no rank. Other positions are zero based. */
        fun deluge(owner: DelugeClient, generation: Any, hash: String, limits: NativeQueue,
            countsSlow: Boolean, roster: org.json.JSONObject, version: String): RemoteAdmission {
            require(version in delugeAdmissionVersions)
            require(limits.total != null && limits.queueing == null && limits.checking == null)
            require(roster.length() in 1..ReviewedQueueRoster.MAX_ROWS)
            val jobs = roster.keys().asSequence().map { id ->
                require(ClientHashes.requireHash(id) == id)
                val row = roster.getJSONObject(id)
                val name = row.exactFilePath("name")
                require(name.length <= 2048 && name.none { it.isISOControl() || it.category in
                    setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR) })
                val place = row.exactFilePath("download_location")
                require(place.startsWith("/") && place.length <= 4096)
                fun number(field: String) = requireNotNull(row.exactFileInteger(field))
                val size = number("total_size")
                val done = number("total_done")
                require(size > 0 && done in 0..size)
                val seed = done == size
                require(row.opt("is_finished") == seed && row.opt("is_seed") == seed &&
                    row.opt("is_auto_managed") == true && row.opt("stop_at_ratio") == false &&
                    row.opt("remove_at_ratio") == false && row.opt("move_completed") == false)
                val rank = number("queue")
                require(if (seed) rank == -1L else rank in 0 until roster.length().toLong())
                val state = when (row.opt("state")) {
                    "Paused" -> State.STOPPED
                    "Downloading" -> State.ACTIVE.also { require(!seed) }
                    "Seeding" -> State.ACTIVE.also { require(seed) }
                    "Queued" -> State.WAITING
                    else -> throw IOException(tr("rpc.remote_admission.this_deluge_queue_is_changing", "This Deluge queue is changing"))
                }
                val key = Key(id, name, number("time_added").also { require(it > 0) }, rank + 1, place, "", size)
                val ratio = exactWireDecimal(row.opt("ratio"))?.takeIf { it.signum() >= 0 } ?: tr("common.unknown", "unknown")
                fun rate(field: String) = number(field).also { require(it >= 0) }
                Job(key, state, tr("rpc.remote_admission.down_b_s_up_b_s_ratio",
                    "{value}% · Down {value2} B/s · Up {value3} B/s · Ratio {ratio}",
                    (100.0 * done / size).toInt(), rate("download_payload_rate"), rate("upload_payload_rate"), ratio))
            }.sortedWith(compareBy<Job> { it.key.priority }.thenBy { it.hash }).toList()
            jobs.filterNot { it.seed }.forEachIndexed { i, row -> require(row.key.priority == i + 1L) }
            return RemoteAdmission(owner, generation, limits, countsSlow, jobs, jobs.single { it.hash == hash }, version = version)
        }

        fun transmission(owner: TransmissionClient, generation: Any, hash: String, limits: NativeQueue,
            rows: JSONArray, pressureOnly: Boolean, stalledMinutes: Long?, version: String? = null): RemoteAdmission? {
            // Verify unique ids, hashes, statuses and contiguous global positions first.
            TransmissionQueueActivity.read(rows)
            val all = (0 until rows.length()).map { rows.getJSONObject(it) }
            fun org.json.JSONObject.number(field: String) = requireNotNull(exactFileInteger(field))
            val target = all.single { it.exactFilePath("hashString") == hash }
            if (pressureOnly) {
                require(target.number("status") == 0L)
                val seeding = target.number("leftUntilDone") == 0L
                val limit = if (seeding) limits.seeds else limits.downloads
                val running = if (seeding) 6L else 4L
                if (!limit.limited || all.count { it.number("status") == running }.toLong() < limit.slots) return null
            }
            val jobs = all.map { row ->
                val size = row.number("totalSize")
                val left = row.number("leftUntilDone")
                require(size > 0 && left in 0..size)
                val seed = left == 0L
                if (seed) require(row.number("haveValid") == size && row.number("haveUnchecked") == 0L)
                val running = if (seed) 6L else 4L
                val state = when (row.number("status")) {
                    0L -> State.STOPPED
                    running - 1 -> State.WAITING
                    running -> State.ACTIVE
                    else -> throw IOException(tr("rpc.remote_admission.inconsistent_transmission_activity",
                        "Inconsistent Transmission activity"))
                }
                // 4.0.5 reports isStalled even on a never-started stopped job. Only
                // a running download can be exempted from active slot accounting.
                val stalled = requireNotNull(row.opt("isStalled") as? Boolean)
                require(row.number("error") == 0L && (state != State.ACTIVE || !stalled) &&
                    exactProgressFraction(row.opt("metadataPercentComplete")) == 1.0 &&
                    row.number("sizeWhenDone") == size)
                val name = row.exactFilePath("name")
                val place = row.exactFilePath("downloadDir")
                require(name.length in 1..2048 && place.startsWith("/") && (name + place).none {
                    it.isISOControl() || it.category in setOf(CharCategory.FORMAT,
                        CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR) })
                val key = Key(row.exactFilePath("hashString"), name, row.number("addedDate").also { require(it > 0) },
                    row.number("queuePosition") + 1, place, "", size, row.number("id"), seed)
                val progress = 100.0 * (size - row.number("leftUntilDone")) / size
                val ratio = exactWireDecimal(row.opt("uploadRatio"))?.takeIf { it.signum() >= 0 } ?: tr("common.unknown", "unknown")
                fun rate(field: String) = row.number(field).also { require(it >= 0) }
                Job(key, state, tr("rpc.remote_admission.down_b_s_up_b_s_ratio_2",
                    "{progress}% · Down {value} B/s · Up {value2} B/s · Ratio {ratio}",
                    progress.toInt(), rate("rateDownload"), rate("rateUpload"), ratio))
            }.sortedBy { it.key.priority }
            return RemoteAdmission(owner, generation, limits, true, jobs, jobs.single { it.hash == hash }, stalledMinutes, version)
        }

        /** Strict cohort: every transfer under its complete identity, no competing waiters, no implicit slow-job exceptions. */
        fun read(owner: Any, session: Any, hash: String, limits: NativeQueue, countsSlow: Boolean,
            array: JSONArray, version: String? = null): RemoteAdmission {
            require(array.length() <= ReviewedQueueRoster.MAX_ROWS)
            val full = QBittorrentReportedIdentity.roster(array)
            ReviewedQueueRoster.validateQBittorrentAdmissionOrder(array, full)
            val rows = (0 until array.length()).map { i ->
                val row = array.getJSONObject(i)
                val id = row.exactFilePath("hash")
                val reported = when (row.opt("state")) {
                    "pausedDL", "pausedUP" -> {
                        require(version == QBittorrentClient.LEGACY_TRANSFER_VERSION)
                        State.STOPPED
                    }
                    "stoppedDL", "stoppedUP" -> {
                        require(version != QBittorrentClient.LEGACY_TRANSFER_VERSION)
                        State.STOPPED
                    }
                    "downloading", "stalledDL", "uploading", "stalledUP" -> State.ACTIVE
                    "queuedDL", "queuedUP" -> State.WAITING
                    "forcedDL", "forcedUP" -> State.FORCED
                    else -> throw IOException(tr("rpc.remote_admission.this_queue_includes_other_transfer_states",
                        "This queue includes other transfer states"))
                }
                // qBittorrent can update force_start before publishing its new native state.
                val forced = requireNotNull(row.opt("force_start") as? Boolean)
                val state = if (forced == (reported == State.FORCED)) reported else State.TRANSITION
                val size = requireNotNull(row.exactFileInteger("total_size")?.takeIf { it > 0 })
                val name = row.exactFilePath("name")
                require(name.length <= 2048 && name.none { it.isISOControl() || it.category in
                    setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR) })
                val seed = row.exactFilePath("state").endsWith("UP")
                if (!seed) require(ClientHashes.requireHash(id) == id)
                val key = Key(id, name, requireNotNull(row.exactFileInteger("added_on")),
                    requireNotNull(row.exactFileInteger("priority")), row.exactFilePath("save_path"),
                    row.getString("download_path"), size, registration = full[id])
                val progress = exactProgressFraction(row.opt("progress"))?.let { "${(it * 100).toInt()}%" } ?: tr("rpc.remote_admission.unknown_progress",
                    "Unknown progress")
                fun rate(field: String) = row.exactFileInteger(field)?.takeIf { it >= 0 }?.let { "$it B/s" } ?: "unknown"
                val ratio = exactWireDecimal(row.opt("ratio"))?.takeIf { it.signum() >= 0 }?.toString() ?: tr("common.unknown", "unknown")
                Job(key, state, tr("rpc.remote_admission.down_up_ratio",
                    "{progress} · Down {value} · Up {value2} · Ratio {ratio}",
                    progress, rate("dlspeed"), rate("upspeed"), ratio))
            }.sortedWith(compareBy<Job> { it.key.priority }.thenBy { it.hash })
            require(rows.map { it.hash }.toSet().size == rows.size)
            return RemoteAdmission(owner, session, limits, countsSlow, rows, rows.single { it.hash == hash }, version = version)
        }
    }
}

/** Exactly one native mutation per journal ticket. The whole queue must match on both sides. */
internal suspend fun applyReviewedAdmissionStep(review: RemoteAdmission, mode: RemoteAdmission.Mode,
    selected: Set<String>, stopped: Set<String>, removals: Set<String>,
    snapshot: suspend (Pair<RemoteAdmission, String>?) -> RemoteAdmission?,
    send: suspend (String, Boolean, Boolean, () -> Unit) -> Unit): ClientOperationOutcome {
    val remove = removals.toSet()
    val completed = stopped.toSet()
    val targets = review.active.filter { it.hash in selected }.map { it.hash }
    val next = targets.getOrNull(completed.size)
    val hash = next ?: review.target.hash
    val boundary = kotlinx.coroutines.currentCoroutineContext()[ClientOperationWriteBoundary]
    if (boundary == null || !review.permits(mode, selected, remove) || targets.take(completed.size).toSet() != completed)
        return ClientOperationOutcome.Refused(hash, tr("rpc.remote_admission.review_all_selected_jobs_again",
            "Review all selected jobs again"))
    var sent = false
    return try {
        val beforeStep = snapshot(null)
        if (beforeStep == null || !review.matches(beforeStep, completed, removed = remove.intersect(completed)))
            return ClientOperationOutcome.Refused(hash, tr("rpc.remote_admission.queue_or_account_changed_review_again",
                "Queue or account changed. Review again"))
        send(hash, next != null, next != null && next in remove) {
            boundary.beforeWrite()
            sent = true
        }
        val held = if (next == null) completed else completed + next
        val pendingRemoval = if (next != null && next in remove) beforeStep to next else null
        var consecutive = 0
        for (attempt in 0..8) {
            if (attempt > 0) kotlinx.coroutines.delay(500)
            val observed = snapshot(pendingRemoval)
            consecutive = if (review.matches(observed, held, mode.takeIf { next == null }, remove.intersect(held))) consecutive + 1 else 0
            if (consecutive == 2) return ClientOperationOutcome.Verified(hash, null)
        }
        ClientOperationOutcome.Pending(hash, null, tr("rpc.remote_admission.queue_outcome_unconfirmed", "Queue outcome unconfirmed"))
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) {
        if (sent) ClientOperationOutcome.Uncertain(hash, tr("rpc.remote_admission.refresh_the_full_queue_before_continuing",
            "Refresh the full queue before continuing"))
        else ClientOperationOutcome.Refused(hash, tr("rpc.remote_admission.could_not_confirm_the_complete_reviewed_queue",
            "Could not confirm the complete reviewed queue"))
    }
}
