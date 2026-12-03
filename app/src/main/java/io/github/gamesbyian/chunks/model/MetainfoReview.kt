package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader

/**
 * F08.13 metainfo review: what this transfer's .torrent definition holds, shown with tracker HOST NAMES only. A
 * tracker address's path and query (where private trackers put a personal passkey) are never shown, kept or logged.
 * The review is read once, on request; it shares, saves and changes nothing.
 */
sealed interface MetainfoReview {
    data class Reviewed(val preview: TorrentMetainfoPreview) : MetainfoReview
    /** The engine holds no complete metadata yet (a magnet still fetching), or the transfer is gone. */
    data object NotAvailable : MetainfoReview
    /** The definition exists but this reviewer does not parse it (e.g. BitTorrent v2/hybrid). */
    data object Unsupported : MetainfoReview
    /** The document's identity is not this transfer's: never shown as if it were. */
    data object IdentityMismatch : MetainfoReview

    companion object {
        const val MAX_HOSTS_SHOWN = 8

        fun of(bytes: ByteArray?, expectedInfoHash: String): MetainfoReview {
            if (bytes == null) return NotAvailable
            val preview = try { TorrentMetainfoReader.preview(bytes) } catch (_: Exception) { return Unsupported }
            return if (preview.infoHashV1.equals(expectedInfoHash, ignoreCase = true)) Reviewed(preview)
                else IdentityMismatch
        }
    }
}

fun metainfoReviewLines(review: MetainfoReview): List<String> = when (review) {
    MetainfoReview.NotAvailable -> listOf("No complete .torrent definition is held for this transfer yet. " +
        "A magnet shows one once its metadata arrives.")
    MetainfoReview.Unsupported -> listOf("This transfer's .torrent definition could not be reviewed here " +
        "(for example BitTorrent v2 or hybrid metadata). Nothing was shared or changed.")
    MetainfoReview.IdentityMismatch -> listOf("The definition read back did not match this transfer's info hash, " +
        "so it is not shown. Nothing was shared or changed.")
    is MetainfoReview.Reviewed -> buildList {
        val p = review.preview
        add("Name in the definition: ${p.name}")
        add("Info hash (v1): ${p.infoHashV1}")
        add("${p.fileCount} ${if (p.fileCount == 1) "file" else "files"}, ${Units.bytes(p.sizeBytes)} in total.")
        val pieces = p.sizeBytes / p.pieceLength + if (p.sizeBytes % p.pieceLength == 0L) 0 else 1
        add("Piece size ${Units.bytes(p.pieceLength)}, $pieces pieces.")
        add(if (p.isPrivate) "Private: yes. Clients find peers only through its trackers; DHT and peer exchange stay off for it."
            else "Private: no. Clients may also find peers through DHT and peer exchange.")
        if (p.trackerCount == 0) add("Trackers: none in the definition.")
        else {
            val shown = p.trackerHosts.take(MetainfoReview.MAX_HOSTS_SHOWN)
            val more = p.trackerHosts.size - shown.size
            add("Trackers: ${p.trackerCount} ${if (p.trackerCount == 1) "address" else "addresses"} on " +
                "${p.trackerHosts.size} ${if (p.trackerHosts.size == 1) "host" else "hosts"}: " +
                shown.joinToString(", ") + (if (more > 0) ", and $more more" else "") + ".")
        }
        add("Only host names are shown. A shared .torrent file holds the full tracker addresses, which for a " +
            "private tracker can include your personal passkey.")
        add("This review shared, saved and changed nothing.")
    }
}
