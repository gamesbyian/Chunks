package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import java.io.IOException
import java.math.BigDecimal
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class BiglyBtQueueMove(val method: String, private val labelMessage: Message) {
    FRONT("queue-move-top", message("common.move_to_front", "Move to front")), EARLIER("queue-move-up", message("common.move_one_position_earlier",
        "Move one position earlier")),
    LATER("queue-move-down", message("common.move_one_position_later", "Move one position later")), BACK("queue-move-bottom", message("common.move_to_back", "Move to back"));
    val label: String get() = labelMessage.text
}

/** One complete XMWebUI queue. Native identifiers are confined to this exact authenticated review. */
@ConsistentCopyVisibility
internal data class BiglyBtQueueRoster private constructor(val rows: List<Row>, val seedCount: Int? = null) {
    data class Row(val hash: String, val id: Long, val name: String, private val stopped: Boolean,
        val metadataComplete: Boolean, private val directory: String?, private val metainfo: String?,
        private val addedAt: Long?, private val downloaded: Long?, private val uploaded: Long?) {
        val known: Boolean get() = metadataComplete && directory != null &&
            metainfo != null && addedAt != null && downloaded != null && uploaded != null
        val stoppedAndKnown: Boolean get() = stopped && known

        /** Explain missing proof without exposing paths, counters or native identifiers. */
        fun blockers(moving: Boolean = false): List<String> = buildList {
            if (!stopped && !moving) add(tr("rpc.bigly_bt_queue_roster.clean_stop_unconfirmed", "Clean stop unconfirmed"))
            if (!metadataComplete) add(tr("rpc.bigly_bt_queue_roster.metadata_incomplete", "Metadata incomplete"))
            if (directory == null || metainfo == null) add(tr("rpc.bigly_bt_queue_roster.missing_location_information",
                "Missing location information"))
            if (addedAt == null || downloaded == null || uploaded == null) add(tr("rpc.bigly_bt_queue_roster.missing_registration_time_or_counters",
                "Missing registration time or counters"))
        }

        fun reportName(): String = name.takeIf { text -> text.none {
            it.isISOControl() || it.isBidiFormattingOrLineSeparator()
        } } ?: tr("common.job_name_unavailable", "Job name unavailable")

        override fun toString() = "BiglyBT queue row (redacted)"
    }

    /** Every job is identified, so a move can be checked against all of them, running ones included. */
    val movable = rows.isNotEmpty() && rows.all(Row::known)
    val allStoppedAndKnown = movable && rows.all(Row::stoppedAndKnown)

    // List positions are for paging. Only the native rank is sent to comparison and review.
    private val downloads get() = rows.size - (seedCount ?: 0)
    fun rank(position: Int) = if (position > downloads) position - downloads else position
    fun positionLabel(position: Int) = when {
        seedCount == null -> position.toString()
        position > downloads -> tr("rpc.bigly_bt_queue_roster.seed", "Seed {rank}", rank(position))
        else -> tr("rpc.bigly_bt_queue_roster.download", "Download {position}", position)
    }

    fun selectedMatches(raw: JSONObject, row: Row): Boolean {
        val position = rows.indexOf(row) + 1
        if (position < 1) return false
        val (rank, observed) = readRow(raw, rows.size)
        if (rank != rank(position) || observed != row) return false
        return seedCount == null || isSeed(raw) == (position > downloads)
    }

    fun targetPosition(position: Int, move: BiglyBtQueueMove): Int? {
        if (!movable || position !in 1..rows.size) return null
        val group = if (position > downloads) downloads + 1..rows.size else 1..downloads
        val target = when (move) {
            BiglyBtQueueMove.FRONT -> group.first
            BiglyBtQueueMove.EARLIER -> position - 1
            BiglyBtQueueMove.LATER -> position + 1
            BiglyBtQueueMove.BACK -> group.last
        }
        return target.takeIf { it in group && it != position }
    }

    fun move(row: Row, move: BiglyBtQueueMove): BiglyBtQueueRoster? {
        val position = rows.indexOf(row) + 1
        val target = targetPosition(position, move) ?: return null
        val reordered = rows.toMutableList().apply { add(target - 1, removeAt(position - 1)) }
        return BiglyBtQueueRoster(reordered, seedCount)
    }

    override fun toString() = "BiglyBT complete queue (redacted)"

    companion object {
        const val MAX_ROWS = 512
        val fields = listOf("queuePosition", "hashString", "id", "name", "status", "metadataPercentComplete",
            "downloadDir", "torrentFile", "addedDate", "downloadedEver", "uploadedEver", "error", "isForced",
            "totalSize", "sizeWhenDone", "leftUntilDone")
        private val hashPattern = Regex("[A-Fa-f0-9]{40}")

        /** Native ranks can repeat across seed and download queues. Never infer a move order across groups. */
        fun read(torrents: JSONArray, start: BiglyBtRpc.Snapshot? = null): BiglyBtQueueRoster {
            val count = torrents.length()
            if (count > MAX_ROWS) throw IOException(tr("rpc.bigly_bt_queue_roster.biglybt_queue_exceeds_the_review_limit",
                "BiglyBT queue exceeds the review limit"))
            val ordered = arrayOfNulls<Row>(count)
            val ids = HashSet<Long>()
            val hashes = HashSet<String>()
            var split = start != null
            val parsed = List(count) { index ->
                val raw = torrents.optJSONObject(index) ?: throw IOException(tr("rpc.bigly_bt_queue_roster.invalid_biglybt_queue_row",
                    "Invalid BiglyBT queue row"))
                val entry = readRow(raw, count)
                val (rank, row) = entry
                if (!ids.add(row.id) || !hashes.add(row.hash.lowercase(Locale.ROOT)))
                    throw IOException(tr("rpc.bigly_bt_queue_roster.ambiguous_biglybt_queue_roster", "Ambiguous BiglyBT queue roster"))
                if (ordered[rank - 1] != null) split = true
                ordered[rank - 1] = row
                entry
            }
            if (!split) return BiglyBtQueueRoster(ordered.map { requireNotNull(it) })

            val expected = start?.jobs?.associateBy { it.nativeId }
            if (expected != null) require(expected.size == count)
            val seeds = sortedMapOf<Int, Row>()
            val downloads = sortedMapOf<Int, Row>()
            for ((index, entry) in parsed.withIndex()) {
                val (rank, row) = entry
                val raw = torrents.getJSONObject(index)
                val seed = isSeed(raw)
                val group = if (seed) seeds else downloads
                if (group.put(rank, row) != null) throw IOException(tr("rpc.bigly_bt_queue_roster.ambiguous_biglybt_queue_roster",
                    "Ambiguous BiglyBT queue roster"))
                if (expected != null) {
                    val job = expected.getValue(row.id)
                    require(rank == job.splitPosition && row.hash == job.reportedHash && job.totalBytes == raw.exactFileInteger("totalSize") &&
                        job.wholeSeed == seed && row.stoppedAndKnown)
                }
            }
            require(seeds.isNotEmpty() && downloads.isNotEmpty() &&
                seeds.lastKey() == seeds.size && downloads.lastKey() == downloads.size)
            return BiglyBtQueueRoster(downloads.values + seeds.values, seeds.size)
        }

        private fun isSeed(raw: JSONObject): Boolean {
            val size = requireNotNull(raw.exactFileInteger("totalSize"))
            val left = requireNotNull(raw.exactFileInteger("leftUntilDone"))
            require(size > 0 && raw.exactFileInteger("sizeWhenDone") == size && left in 0L..size)
            return left == 0L
        }

        private fun readRow(row: JSONObject, rosterSize: Int): Pair<Int, Row> {
            val position = row.exactFileInteger("queuePosition")?.takeIf { it in 1..rosterSize.toLong() }?.toInt()
                ?: throw IOException(tr("rpc.bigly_bt_queue_roster.invalid_biglybt_queue_position", "Invalid BiglyBT queue position"))
            val hash = row.text("hashString", 40)?.takeIf(hashPattern::matches)
                ?: throw IOException(tr("rpc.bigly_bt_queue_roster.invalid_biglybt_queue_hash", "Invalid BiglyBT queue hash"))
            val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: throw IOException(tr("rpc.bigly_bt_queue_roster.invalid_biglybt_queue_id",
                "Invalid BiglyBT queue ID"))
            val name = row.text("name", 2048) ?: throw IOException(tr("rpc.bigly_bt_queue_roster.missing_biglybt_queue_name",
                "Missing BiglyBT queue name"))
            val status = row.exactFileInteger("status")?.takeIf { it in 0..6 }
                ?: throw IOException(tr("rpc.bigly_bt_queue_roster.invalid_biglybt_queue_state", "Invalid BiglyBT queue state"))
            val metadata = exactWireDecimal(row.opt("metadataPercentComplete"))?.takeIf {
                it.signum() >= 0 && it <= BigDecimal.ONE
            } ?: throw IOException(tr("common.invalid_biglybt_metadata_state", "Invalid BiglyBT metadata state"))
            // XMWebUI returns status.biglybt alongside status. A stopping job (65)
            // and an error can both look stopped in the normalized status.
            val stopped = status == 0L && row.exactFileInteger("status.biglybt") == 70L &&
                row.exactFileInteger("error") == 0L && row.opt("isForced") == false
            // Running counters can advance between reads. Keep their validity as
            // registration evidence, and retain the exact counts for a confirmed stop.
            fun counter(field: String): Long? {
                val value = row.exactFileInteger(field)?.takeIf { it >= 0 } ?: return null
                return if (stopped) value else 0L
            }
            return position to Row(hash, id, name, stopped, metadata.compareTo(BigDecimal.ONE) == 0,
                row.text("downloadDir", 4096), row.text("torrentFile", 4096),
                row.exactFileInteger("addedDate")?.takeIf { it > 0 },
                counter("downloadedEver"), counter("uploadedEver"))
        }

        private fun JSONObject.text(field: String, max: Int) =
            (opt(field) as? String)?.takeIf { it.isNotBlank() && it.length <= max && '\u0000' !in it }
    }
}
