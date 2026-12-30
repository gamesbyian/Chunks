package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import java.io.IOException
import java.math.BigDecimal
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal enum class BiglyBtQueueMove(val method: String, val label: String) {
    FRONT("queue-move-top", "Move to front"), EARLIER("queue-move-up", "Move one position earlier"),
    LATER("queue-move-down", "Move one position later"), BACK("queue-move-bottom", "Move to back")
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
            if (!stopped && !moving) add("Clean stop unconfirmed")
            if (!metadataComplete) add("Metadata incomplete")
            if (directory == null || metainfo == null) add("Missing location information")
            if (addedAt == null || downloaded == null || uploaded == null) add("Missing registration time or counters")
        }

        fun reportName(): String = name.takeIf { text -> text.none {
            it.isISOControl() || it.isBidiFormattingOrLineSeparator()
        } } ?: "Job name unavailable"

        /** A running job's counters move between reads; a stopped one's must not. */
        internal fun withoutLiveCounters() = if (stopped) this else
            copy(downloaded = downloaded?.let { 0L }, uploaded = uploaded?.let { 0L })

        override fun toString() = "BiglyBT queue row (redacted)"
    }

    /** For client-wide settings that do not depend on what each job has transferred. */
    fun withoutLiveCounters() = BiglyBtQueueRoster(rows.map(Row::withoutLiveCounters), seedCount)

    val allStoppedAndKnown: Boolean get() = rows.isNotEmpty() && rows.all(Row::stoppedAndKnown)

    /** Every job is identified, so a move can be checked against all of them, running ones included. */
    val movable: Boolean get() = rows.isNotEmpty() && rows.all(Row::known)

    // List positions are for paging. Only the native rank is sent to comparison and review.
    private val downloads get() = rows.size - (seedCount ?: 0)
    fun rank(position: Int) = if (position > downloads) position - downloads else position
    fun positionLabel(position: Int) = when {
        seedCount == null -> position.toString()
        position > downloads -> "Seed ${rank(position)}"
        else -> "Download $position"
    }

    fun selectedMatches(raw: JSONObject, row: Row): Boolean {
        val position = rows.indexOf(row) + 1
        if (position < 1) return false
        val (rank, observed) = readRow(raw, rows.size)
        if (rank != rank(position) || observed.withoutLiveCounters() != row.withoutLiveCounters()) return false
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
            "downloadDir", "torrentFile", "addedDate", "downloadedEver", "uploadedEver", "error", "isForced")
        private val hashPattern = Regex("[A-Fa-f0-9]{40}")

        fun read(torrents: JSONArray): BiglyBtQueueRoster {
            if (torrents.length() > MAX_ROWS) throw IOException("BiglyBT queue exceeds the review limit")
            val ordered = arrayOfNulls<Row>(torrents.length())
            val ids = HashSet<Long>()
            val hashes = HashSet<String>()
            for (index in 0 until torrents.length()) {
                val raw = torrents.optJSONObject(index) ?: throw IOException("Invalid BiglyBT queue row")
                val (position, row) = readRow(raw, ordered.size)
                if (ordered[position - 1] != null || !ids.add(row.id) || !hashes.add(row.hash.lowercase(Locale.ROOT)))
                    throw IOException("Ambiguous BiglyBT queue roster")
                ordered[position - 1] = row
            }
            return BiglyBtQueueRoster(ordered.map { requireNotNull(it) })
        }

        /** Native ranks can repeat across seed and download queues. Never infer a move order across groups. */
        fun forQueues(torrents: JSONArray, start: BiglyBtRpc.Snapshot?): BiglyBtQueueRoster {
            val count = torrents.length()
            require(count <= MAX_ROWS)
            val positions = (0 until count).map { torrents.getJSONObject(it).exactFileInteger("queuePosition") }
            if (positions.distinct().size == count && start == null) return read(torrents)
            val expected = start?.jobs?.associateBy { it.nativeId }
            if (expected != null) require(expected.size == count)
            val ids = mutableSetOf<Long>()
            val hashes = mutableSetOf<String>()
            val seeds = sortedMapOf<Int, Row>()
            val downloads = sortedMapOf<Int, Row>()
            for (index in 0 until count) {
                val raw = torrents.getJSONObject(index)
                val (rank, row) = readRow(raw, count)
                require(ids.add(row.id) && hashes.add(row.hash.lowercase(Locale.ROOT)))
                val seed = isSeed(raw)
                val group = if (seed) seeds else downloads
                require(group.put(rank, row) == null)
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

        fun readRow(row: JSONObject, rosterSize: Int): Pair<Int, Row> {
            val position = row.exactFileInteger("queuePosition")?.takeIf { it in 1..rosterSize.toLong() }?.toInt()
                ?: throw IOException("Invalid BiglyBT queue position")
            val hash = row.text("hashString", 40)?.takeIf(hashPattern::matches)
                ?: throw IOException("Invalid BiglyBT queue hash")
            val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: throw IOException("Invalid BiglyBT queue ID")
            val name = row.text("name", 2048) ?: throw IOException("Missing BiglyBT queue name")
            val status = row.exactFileInteger("status")?.takeIf { it in 0..6 }
                ?: throw IOException("Invalid BiglyBT queue state")
            val metadata = exactWireDecimal(row.opt("metadataPercentComplete"))?.takeIf {
                it.signum() >= 0 && it <= BigDecimal.ONE
            } ?: throw IOException("Invalid BiglyBT metadata state")
            // XMWebUI returns status.biglybt alongside status. A stopping job (65)
            // and an error can both look stopped in the normalized status.
            val stopped = status == 0L && row.exactFileInteger("status.biglybt") == 70L &&
                row.exactFileInteger("error") == 0L && row.opt("isForced") == false
            return position to Row(hash, id, name, stopped, metadata.compareTo(BigDecimal.ONE) == 0,
                row.text("downloadDir", 4096), row.text("torrentFile", 4096),
                row.exactFileInteger("addedDate")?.takeIf { it > 0 },
                row.exactFileInteger("downloadedEver")?.takeIf { it >= 0 },
                row.exactFileInteger("uploadedEver")?.takeIf { it >= 0 })
        }

        private fun JSONObject.text(field: String, max: Int) =
            (opt(field) as? String)?.takeIf { it.isNotBlank() && it.length <= max && '\u0000' !in it }
    }
}
