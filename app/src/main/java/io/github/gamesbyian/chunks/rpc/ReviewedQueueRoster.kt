package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.TorrentIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

internal sealed interface QueueOrderTarget
internal data class QueuePositionTarget(val position: Int) : QueueOrderTarget
internal enum class QueueOrderMove : QueueOrderTarget { FRONT, EARLIER, LATER, BACK }

internal interface ReviewedQueueClient {
    val queueReviewLimit: Int get() = ReviewedQueueRoster.MAX_ROWS
    /** Whether the order of this [version]'s queue can be changed. */
    fun ordersQueue(version: String?): Boolean
    suspend fun queueRoster(): ReviewedQueueRoster
    suspend fun moveInStoppedQueue(
        hash: String, reviewed: ReviewedQueueRoster, direction: QueueOrderMove
    ): ClientOperationOutcome
}

/** A queue that also takes an exact place, not only one step or an end. */
internal interface NumberedQueueClient : ReviewedQueueClient {
    suspend fun moveToStoppedPosition(
        hash: String, reviewed: ReviewedQueueRoster, target: QueuePositionTarget
    ): ClientOperationOutcome
}

/** One bounded, complete, ordered observation from a single authenticated client instance. */
@ConsistentCopyVisibility
internal data class ReviewedQueueRoster private constructor(
    private val owner: Any, private val rows: List<Row>,
    private val localSeeds: List<LocalRow> = emptyList(),
    private val seeds: List<Row> = emptyList()
) {
    val excludedSeeds get() = localSeeds.size + seeds.size
    fun outsideDownloadOrder(hash: String) = localSeeds.any { it.hash == hash } || seeds.any { it.hash == hash }
    override fun toString() = "Reviewed queue (${rows.size} positions, $excludedSeeds seeds outside)"

    private data class Row(
        val hash: String,
        val nativeId: Long,
        val state: String,
        val stopped: Boolean,
        val place: String,
        val stagedPath: String? = null,
        val completedBytes: Long? = null,
        val totalBytes: Long? = null,
        val nativeGeneration: String? = null,
        val localIdentity: TorrentIdentity? = null
    )

    val size get() = rows.size
    val allStopped get() = rows.all { it.stopped } && seeds.all { it.stopped } && localSeeds.all { it.stopped }
    /** Jobs this client has not reported as stopped, including seeds outside the order. */
    val notStopped get() = rows.count { !it.stopped } + seeds.count { !it.stopped } + localSeeds.count { !it.stopped }

    /**
     * A running job keeps its registration and Place, while its bytes, size and activity move by themselves.
     * A stopped job must stay stopped, so nobody's hold is lost with the move.
     */
    private fun comparableWhileRunning(): ReviewedQueueRoster {
        if (allStopped) return this
        fun Row.settled() = copy(state = if (stopped) "stopped" else tr("rpc.reviewed_queue_roster.not_stopped", "not stopped"), completedBytes = null, totalBytes = null)
        return copy(rows = rows.map { it.settled() }, seeds = seeds.map { it.settled() },
            localSeeds = localSeeds.map { it.copy(state = "", completedBytes = 0) })
    }

    fun position(hash: String): Int? = rows.indexOfFirst { it.hash == hash }
        .takeIf { it >= 0 }?.plus(1)

    /** Bare locators can move v1-only jobs. A BEP 52 target needs its complete reviewed registration. */
    fun targetProblem(hash: String, generation: String, owner: LocalFolderOwner? = null): String? {
        val row = rows.singleOrNull { it.hash == hash } ?: return null
        return when {
            row.localIdentity?.v2 != null && owner == null ->
                tr("rpc.reviewed_queue_roster.review_this_transfer_under_its_full_identity",
                    "Review this transfer under its full identity.")
            row.nativeGeneration != null && row.nativeGeneration != generation ->
                tr("rpc.reviewed_queue_roster.this_registration_changed_refresh_transfers_before_revie",
                    "This registration changed. Refresh Transfers before reviewing its order.")
            owner != null && (row.localIdentity != owner.identity || row.place != owner.place ||
                row.nativeGeneration != owner.token || owner.token != generation) ->
                tr("rpc.reviewed_queue_roster.the_transfer_identity_registration_or_folder_changed",
                    "The transfer identity, registration or folder changed. Refresh Transfers.")
            else -> null
        }
    }

    fun targetPosition(current: Int, direction: QueueOrderTarget): Int = when (direction) {
        is QueuePositionTarget -> direction.position
        is QueueOrderMove -> when (direction) {
            QueueOrderMove.FRONT -> 1
            QueueOrderMove.EARLIER -> maxOf(1, current - 1)
            QueueOrderMove.LATER -> minOf(size, current + 1)
            QueueOrderMove.BACK -> size
        }
    }

    fun move(hash: String, direction: QueueOrderTarget, local: LocalFolderOwner? = null): ReviewedQueueRoster? {
        val current = position(hash) ?: return null
        if (local != null) {
            if (local.identity.v2 == null || targetProblem(hash, local.token, local) != null) return null
        } else if (rows[current - 1].localIdentity?.v2 != null) return null
        val target = targetPosition(current, direction)
        if (current == target || target !in 1..size) return null
        val reordered = rows.toMutableList()
        val selected = reordered.removeAt(current - 1)
        reordered.add(target - 1, selected)
        return copy(rows = reordered.toList())
    }

    data class LocalRow(
        val position: Int,
        val hash: String,
        val generation: String,
        val state: String,
        val place: String,
        val completedBytes: Long,
        val stopped: Boolean,
        val identity: TorrentIdentity
    )

    companion object {
        const val MAX_ROWS = 512

        fun local(owner: Any, jobs: List<LocalRow>): ReviewedQueueRoster {
            if (jobs.size > MAX_ROWS) throw IOException(tr("rpc.reviewed_queue_roster.this_devices_queue_exceeds_the_review_limit",
                "This device's queue exceeds the review limit"))
            val (seeds, ranked) = jobs.partition { it.position == -1 && it.state == "SEEDING" }
            val ordered = ranked.sortedBy(LocalRow::position)
            if (jobs.any { it.identity.legacyLocator() != it.hash || it.generation.isBlank() } ||
                ordered.indices.any { ordered[it].position != it } ||
                jobs.map { it.hash }.toSet().size != jobs.size || jobs.map { it.generation }.toSet().size != jobs.size)
                throw IOException(tr("rpc.reviewed_queue_roster.this_device_could_not_confirm_the_complete",
                    "This device could not confirm the complete native queue order"))
            return ReviewedQueueRoster(owner, ordered.map { job ->
                Row(job.hash, 0, job.state, job.stopped, job.place, completedBytes = job.completedBytes,
                    nativeGeneration = job.generation, localIdentity = job.identity)
            }, seeds.sortedBy(LocalRow::hash)).comparableWhileRunning()
        }

        fun transmission(owner: Any, torrents: JSONArray): ReviewedQueueRoster {
            val ids = HashSet<Long>()
            return read(owner, torrents, "queuePosition", 0) { row ->
                val id = row.exactFileInteger("id")?.takeIf { it > 0 && ids.add(it) }
                    ?: throw IOException(tr("rpc.reviewed_queue_roster.invalid_or_duplicate_transmission_job_id",
                        "Invalid or duplicate Transmission job ID"))
                val status = row.exactFileInteger("status")?.takeIf { it in 0..6 }
                    ?: throw IOException(tr("rpc.reviewed_queue_roster.unknown_transmission_job_state", "Unknown Transmission job state"))
                Row(row.exactQueueHash("hashString"), id, status.toString(), status == 0L,
                    row.exactFilePath("downloadDir"))
            }.comparableWhileRunning()
        }

        private enum class QBittorrentQueueMode { ORDER, LEGACY_ORDER, ADMISSION }

        private data class QBittorrentLayout(val downloads: List<Row>, val seeds: List<Row>)

        /** Keep every seed in equality checks even though only downloads have positions. */
        fun qBittorrentOrder(owner: Any, torrents: JSONArray, legacy: Boolean = false): ReviewedQueueRoster {
            if (torrents.length() > MAX_ROWS) throw IOException(tr("rpc.reviewed_queue_roster.client_queue_exceeds_review_limit",
                "Client queue exceeds review limit"))
            val full = QBittorrentReportedIdentity.roster(torrents)
            val mode = if (legacy) QBittorrentQueueMode.LEGACY_ORDER else QBittorrentQueueMode.ORDER
            val layout = qBittorrentLayout(torrents, full, mode)
            return ReviewedQueueRoster(owner, layout.downloads, seeds = layout.seeds.sortedBy(Row::hash))
                .comparableWhileRunning()
        }

        /** Admission distinguishes intended seed activity from a priority-zero row. */
        fun validateQBittorrentAdmissionOrder(torrents: JSONArray, full: Map<String, QBittorrentReportedIdentity>) {
            qBittorrentLayout(torrents, full, QBittorrentQueueMode.ADMISSION)
        }

        private fun qBittorrentLayout(
            torrents: JSONArray, full: Map<String, QBittorrentReportedIdentity>, mode: QBittorrentQueueMode
        ): QBittorrentLayout {
            if (torrents.length() > MAX_ROWS) throw IOException(tr("rpc.reviewed_queue_roster.client_queue_exceeds_review_limit",
                "Client queue exceeds review limit"))
            val ordered = arrayOfNulls<Row>(torrents.length())
            val seeds = mutableListOf<Row>()
            for (index in 0 until torrents.length()) {
                val row = torrents.optJSONObject(index) ?: throw IOException(tr("rpc.reviewed_queue_roster.invalid_client_queue_row",
                    "Invalid client queue row"))
                val registration = qBittorrentRow(row, full)
                val position = row.exactFileInteger("priority") ?: throw IOException(tr("rpc.reviewed_queue_roster.incomplete_client_queue_order",
                    "Incomplete client queue order"))
                val seed = if (mode == QBittorrentQueueMode.ADMISSION) registration.state.endsWith("UP") else position == 0L
                if (seed) {
                    val total = row.exactFileInteger("total_size")
                    if (position != 0L || total == null || row.exactFileInteger("amount_left") != 0L ||
                        registration.completedBytes != total || exactProgressFraction(row.opt("progress")) != 1.0)
                        throw IOException(tr("rpc.reviewed_queue_roster.unconfirmed_qbittorrent_seed", "Unconfirmed qBittorrent seed"))
                    val legacy = mode == QBittorrentQueueMode.LEGACY_ORDER
                    val stopped = registration.state == if (legacy) "pausedUP" else "stoppedUP"
                    if (total <= 0L || legacy && stopped && row.opt("force_start") != false)
                        throw IOException(tr("rpc.reviewed_queue_roster.unconfirmed_qbittorrent_seed", "Unconfirmed qBittorrent seed"))
                    seeds += registration.copy(totalBytes = total, stopped = stopped)
                } else {
                    if (position !in 1L..ordered.size.toLong() || registration.state == "stoppedUP")
                        throw IOException(tr("rpc.reviewed_queue_roster.incomplete_client_queue_order", "Incomplete client queue order"))
                    val slot = position.toInt() - 1
                    if (ordered[slot] != null) throw IOException(tr("rpc.reviewed_queue_roster.ambiguous_client_queue_position",
                        "Ambiguous client queue position"))
                    val model = if (mode == QBittorrentQueueMode.LEGACY_ORDER) {
                        val paused = registration.state == "pausedDL"
                        if (registration.state == "pausedUP" || registration.state.startsWith("stopped") ||
                            paused && row.opt("force_start") != false)
                            throw IOException(tr("rpc.reviewed_queue_roster.unexpected_qbittorrent_4_6_3_download_state",
                                "Unexpected qBittorrent 4.6.3 download state"))
                        registration.copy(stopped = paused)
                    } else registration
                    ordered[slot] = model
                }
            }
            val downloads = List(ordered.size - seeds.size) { index ->
                ordered[index] ?: throw IOException(tr("rpc.reviewed_queue_roster.incomplete_client_queue_order",
                    "Incomplete client queue order"))
            }
            return QBittorrentLayout(downloads, seeds)
        }

        /** [full] holds the v2 and hybrid registrations the caller can keep apart. Without it, only v1 rows are accepted. */
        private fun qBittorrentRow(row: JSONObject, full: Map<String, QBittorrentReportedIdentity> = emptyMap()): Row {
            val hash = row.exactQueueHash("hash")
            val registration = full[hash]
            // TorrentID is a truncated v2 digest for hybrid/v2 rows. Require explicit v1 proof or both whole digests.
            if (registration == null && (row.opt("infohash_v1") != hash || row.opt("infohash_v2") != ""))
                throw IOException(tr("rpc.reviewed_queue_roster.queue_contains_a_transfer_without_an_exact",
                    "Queue contains a transfer without an exact v1 identity"))
            val added = row.exactFileInteger("added_on")?.takeIf { it > 0 }
                ?: throw IOException(tr("rpc.reviewed_queue_roster.unknown_qbittorrent_registration_time",
                    "Unknown qBittorrent registration time"))
            val state = row.exactFilePath("state")
            val stagedPath = row.opt("download_path") as? String
                ?: throw IOException(tr("rpc.reviewed_queue_roster.unknown_qbittorrent_staging_path", "Unknown qBittorrent staging path"))
            val completed = row.exactFileInteger("completed")?.takeIf { it >= 0 }
                ?: throw IOException(tr("rpc.reviewed_queue_roster.unknown_qbittorrent_completed_bytes",
                    "Unknown qBittorrent completed bytes"))
            return Row(hash, added, state, state == "stoppedDL" || state == "stoppedUP",
                row.exactFilePath("save_path"), stagedPath, completed,
                nativeGeneration = registration?.queueOwner?.token, localIdentity = registration?.identity)
        }

        fun deluge(owner: Any, torrents: JSONObject): ReviewedQueueRoster {
            if (torrents.length() > MAX_ROWS) throw IOException(tr("rpc.reviewed_queue_roster.deluge_queue_exceeds_review_limit",
                "Deluge queue exceeds review limit"))
            val ordered = arrayOfNulls<Row>(torrents.length())
            val seeds = mutableListOf<Row>()
            for (reported in torrents.keys()) {
                val hash = ClientHashes.requireHash(reported)
                if (hash != reported) throw IOException(tr("rpc.reviewed_queue_roster.invalid_deluge_queue_identifier",
                    "Invalid Deluge queue identifier"))
                val row = torrents.opt(reported) as? JSONObject ?: throw IOException(tr("rpc.reviewed_queue_roster.unknown_deluge_queue_row",
                    "Unknown Deluge queue row"))
                val position = row.exactFileInteger("queue")?.takeIf { it in -1L until ordered.size.toLong() }
                    ?.toInt() ?: throw IOException(tr("rpc.reviewed_queue_roster.incomplete_deluge_queue_order",
                        "Incomplete Deluge queue order"))
                val added = row.exactFileInteger("time_added")?.takeIf { it > 0 }
                    ?: throw IOException(tr("rpc.reviewed_queue_roster.unknown_deluge_registration_time",
                        "Unknown Deluge registration time"))
                val state = row.exactFilePath("state")
                // A magnet without its metadata has no size yet, running or stopped. It keeps its place in the order.
                val size = row.exactFileInteger("total_size")?.takeIf { it >= 0 }
                    ?: throw IOException(tr("rpc.reviewed_queue_roster.deluge_metadata_size_is_unavailable",
                        "Deluge metadata size is unavailable"))
                val completed = row.exactFileInteger("total_done")?.takeIf { it in 0..size }
                    ?: throw IOException(tr("rpc.reviewed_queue_roster.unknown_deluge_completed_bytes", "Unknown Deluge completed bytes"))
                val registration = Row(hash, added, state, state == "Paused",
                    row.exactFilePath("download_location"), completedBytes = completed, totalBytes = size)
                if (position == -1) {
                    // Seeding with some files skipped is finished without being a complete seed.
                    if (size == 0L || row.opt("is_finished") != true || row.opt("is_seed") != (completed == size))
                        throw IOException(tr("rpc.reviewed_queue_roster.unconfirmed_deluge_seed", "Unconfirmed Deluge seed"))
                    seeds += registration
                } else {
                    if (ordered[position] != null || row.opt("is_seed") != false || row.opt("is_finished") != false)
                        throw IOException(tr("rpc.reviewed_queue_roster.ambiguous_deluge_download_position",
                            "Ambiguous Deluge download position"))
                    ordered[position] = registration
                }
            }
            val downloads = ordered.take(ordered.size - seeds.size).map {
                it ?: throw IOException(tr("rpc.reviewed_queue_roster.incomplete_deluge_queue_order", "Incomplete Deluge queue order"))
            }
            return ReviewedQueueRoster(owner, downloads, seeds = seeds.sortedBy(Row::hash)).comparableWhileRunning()
        }

        fun hasOnlyReportedV1Topic(hash: String, magnet: String): Boolean =
            runCatching { io.github.gamesbyian.chunks.model.TorrentMagnetTopics.parse(magnet) }.getOrNull()
                ?.let { it.btih == hash && it.btmh == null } == true

        private fun JSONObject.exactQueueHash(field: String): String = ClientHashes.requireHash(
            opt(field) as? String ?: throw IOException(tr("rpc.reviewed_queue_roster.invalid_queue_hash", "Invalid queue hash")))

        private fun read(
            owner: Any, torrents: JSONArray, positionField: String, positionBase: Int, decode: (JSONObject) -> Row
        ): ReviewedQueueRoster {
            if (torrents.length() > MAX_ROWS) throw IOException(tr("rpc.reviewed_queue_roster.client_queue_exceeds_review_limit",
                "Client queue exceeds review limit"))
            val ordered = arrayOfNulls<Row>(torrents.length())
            val hashes = HashSet<String>()
            for (i in 0 until torrents.length()) {
                val source = torrents.optJSONObject(i) ?: throw IOException(tr("rpc.reviewed_queue_roster.invalid_client_queue_row",
                    "Invalid client queue row"))
                val position = source.exactFileInteger(positionField)
                    ?.takeIf { it >= positionBase && it < positionBase + ordered.size }
                    ?.toInt()?.minus(positionBase) ?: throw IOException(tr("rpc.reviewed_queue_roster.incomplete_client_queue_order",
                        "Incomplete client queue order"))
                val row = decode(source)
                if (ordered[position] != null || !hashes.add(row.hash))
                    throw IOException(tr("rpc.reviewed_queue_roster.ambiguous_client_queue_identity", "Ambiguous client queue identity"))
                ordered[position] = row
            }
            return ReviewedQueueRoster(owner, ordered.map { requireNotNull(it) })
        }
    }
}

/** One journaled attempt after exact preflight. Additional acknowledgements are never requested. */
internal suspend fun ReviewedQueueClient.moveReviewedStoppedQueue(
    hash: String,
    reviewed: ReviewedQueueRoster,
    direction: QueueOrderTarget,
    readbackDelaysMillis: List<Long> = listOf(0L),
    observeReadback: (suspend (ReviewedQueueRoster) -> ReviewedQueueRoster)? = null,
    local: LocalFolderOwner? = null,
    write: suspend (exact: String, beforeWrite: () -> Unit) -> Unit
): ClientOperationOutcome {
    val exact = ClientHashes.requireHash(hash)
    val expected = reviewed.move(exact, direction, local)
        ?: return ClientOperationOutcome.Refused(exact, tr("rpc.reviewed_queue_roster.this_transfer_cannot_move_that_way_in",
            "This transfer cannot move that way in the reviewed queue"))
    val boundary = currentCoroutineContext()[ClientOperationWriteBoundary]
        ?: return ClientOperationOutcome.Refused(exact, tr("rpc.reviewed_queue_roster.queue_moves_need_an_authorized_journal",
            "Queue moves need an authorized journal"))
    var dispatched = false
    return try {
        if (queueRoster() != reviewed)
            return ClientOperationOutcome.Refused(exact, tr("rpc.reviewed_queue_roster.the_queue_changed_review_it_again",
                "The queue changed. Review it again"))
        write(exact) {
            if (!dispatched) {
                boundary.beforeWrite()
                dispatched = true
            }
        }
        for (waitMillis in readbackDelaysMillis) {
            delay(waitMillis)
            val observed = if (observeReadback == null) queueRoster() else observeReadback(expected)
            if (observed == expected) return ClientOperationOutcome.Verified(exact, null)
            // An asynchronous acknowledgement may precede the move. Stop observing if any
            // concurrent change is visible, even if a later read might happen to look expected.
            if (observed != reviewed) break
        }
        ClientOperationOutcome.Pending(exact, null, tr("rpc.reviewed_queue_roster.the_complete_queue_did_not_match_the",
            "the complete queue did not match the reviewed order"))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        if (dispatched) ClientOperationOutcome.Uncertain(exact, tr("rpc.reviewed_queue_roster.queue_order_could_not_be_verified",
            "queue order could not be verified"))
        else ClientOperationOutcome.Refused(exact, tr("rpc.reviewed_queue_roster.could_not_verify_the_reviewed_queue",
            "Could not verify the reviewed queue"))
    }
}
