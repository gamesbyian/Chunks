package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject

/** Deluge 2.1.2.dev0 and 2.2.0 distinguish peer availability from checked pieces. A seed can omit its piece report. */
internal object DelugePieceStates {
    const val VERSION = "2.2.0"
    val versions = setOf(VERSION, "2.1.2.dev0")
    val fields = listOf("hash", "state", "num_pieces", "piece_length", "total_size", "time_added", "download_location")

    data class Torrent(
        val state: String, val count: Int, val pieceBytes: Long, val total: Long, val addedAt: Long, val place: String
    ) {
        fun map(row: JSONObject): ReportedPieceMap? {
            val downloaded = row.exactFileInteger("total_done")?.takeIf { it in 0..total } ?: return null
            val pieces = row.optJSONArray("pieces") ?: return null
            if (pieces.length() != count) return null
            val observed = IntArray(count)
            var verifiedBytes = 0L
            for (index in 0 until count) {
                observed[index] = when (exactWireInteger(pieces.opt(index))) {
                    0L -> 0
                    1L -> 3
                    2L -> if (state == "Downloading") 1 else return null
                    3L -> {
                        verifiedBytes += minOf(pieceBytes, total - index * pieceBytes)
                        2
                    }
                    else -> return null
                }
            }
            if (verifiedBytes > downloaded || (state == "Paused" && verifiedBytes != downloaded)) return null
            return ReportedPieceMap.group(count, reportsAvailability = true) { observed[it] }
        }
    }

    fun read(row: JSONObject, hash: String): Torrent? {
        if (!(row.opt("hash") as? String).equals(hash, ignoreCase = true)) return null
        val state = (row.opt("state") as? String)?.takeIf { it == "Paused" || it == "Downloading" } ?: return null
        val count = row.exactFileInteger("num_pieces")?.takeIf { it in 1L..ReportedPieceMap.MAX_PIECES.toLong() } ?: return null
        val pieceBytes = row.exactFileInteger("piece_length")?.takeIf { it in 16_384L..16_777_216L } ?: return null
        val total = row.exactFileInteger("total_size")?.takeIf { it in ((count - 1) * pieceBytes + 1)..(count * pieceBytes) }
            ?: return null
        val addedAt = row.exactFileInteger("time_added")?.takeIf { it > 0 } ?: return null
        val place = (row.opt("download_location") as? String)?.takeIf { it.startsWith("/") && it.length <= 4096 } ?: return null
        return Torrent(state, count.toInt(), pieceBytes, total, addedAt, place)
    }
}
