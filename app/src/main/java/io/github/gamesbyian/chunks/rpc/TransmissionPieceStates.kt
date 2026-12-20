package io.github.gamesbyian.chunks.rpc

import java.math.BigDecimal
import java.util.Base64
import org.json.JSONObject

/** The qualified RPC 17–19 bitfield and its independently reported byte total. */
internal object TransmissionPieceStates {
    const val VERSION = "4.0.5 (a6fe2a64aa)"
    val fields = listOf("hashString", "id", "addedDate", "downloadDir", "status", "metadataPercentComplete",
        "pieceCount", "pieceSize", "totalSize", "haveValid", "haveUnchecked", "pieces")

    data class Report(
        val status: Long, val id: Long, val addedAt: Long, val place: String, val pieceCount: Int,
        val pieceSize: Long, val totalSize: Long, val validBytes: Long, val bitfield: String
    ) {
        fun map(): ReportedPieceMap? {
            val requiredBytes = (pieceCount + 7) / 8
            if (bitfield.length != ((requiredBytes + 2) / 3) * 4) return null
            val bytes = try { Base64.getDecoder().decode(bitfield) } catch (_: IllegalArgumentException) { return null }
            if (bytes.size != requiredBytes || Base64.getEncoder().encodeToString(bytes) != bitfield) return null
            val unused = bytes.size * 8 - pieceCount
            if ((bytes.last().toInt() and ((1 shl unused) - 1)) != 0) return null
            var countedBytes = 0L
            val grouped = ReportedPieceMap.group(pieceCount) { index ->
                val present = (bytes[index / 8].toInt() and (0x80 shr (index % 8))) != 0
                if (!present) 0 else {
                    countedBytes += minOf(pieceSize, totalSize - index * pieceSize)
                    2
                }
            }
            return grouped.takeIf { countedBytes == validBytes }
        }
    }

    fun read(row: JSONObject): Report? {
        // Stopped, downloading or seeding. Keep status in the repeated observation.
        val status = row.exactFileInteger("status")?.takeIf { it == 0L || it == 4L || it == 6L } ?: return null
        if (row.exactFileInteger("haveUnchecked") != 0L ||
            exactWireDecimal(row.opt("metadataPercentComplete"))?.compareTo(BigDecimal.ONE) != 0) return null
        val id = row.exactFileInteger("id")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() } ?: return null
        val addedAt = row.exactFileInteger("addedDate")?.takeIf { it > 0 } ?: return null
        val place = (row.opt("downloadDir") as? String)?.takeIf { it.startsWith("/") } ?: return null
        val count = row.exactFileInteger("pieceCount")?.takeIf { it in 1..ReportedPieceMap.MAX_PIECES.toLong() } ?: return null
        val width = row.exactFileInteger("pieceSize")?.takeIf { it in 16_384L..16_777_216L } ?: return null
        val total = row.exactFileInteger("totalSize")?.takeIf { it in ((count - 1) * width + 1)..(count * width) }
            ?: return null
        val bytes = row.exactFileInteger("haveValid")?.takeIf { it in 0..total } ?: return null
        val bitmap = row.opt("pieces") as? String ?: return null
        if (status == 6L && bytes != total || status == 4L && bytes == total) return null
        return Report(status, id, addedAt, place, count.toInt(), width, total, bytes, bitmap)
    }
}
