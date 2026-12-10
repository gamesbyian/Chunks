package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.security.MessageDigest

/**
 * F08.13 metainfo review: what this transfer's .torrent definition holds, shown with tracker HOST NAMES only. A
 * tracker address's path and query (where private trackers put a personal passkey) are never shown, kept or logged.
 * The review is read once, on request; it shares, saves and changes nothing.
 */
sealed interface MetainfoReview {
    data class Reviewed(val preview: TorrentMetainfoPreview, val completeDefinitionSha256: String) : MetainfoReview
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
            return if (preview.infoHashV1.equals(expectedInfoHash, ignoreCase = true)) Reviewed(preview,
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) })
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
        add(webSeedReviewLine(p))
        add("Only host names are shown. A shared .torrent file holds the full tracker addresses, which for a " +
            "private tracker can include your personal passkey.")
        add("This review shared, saved and changed nothing.")
    }
}

/**
 * F08.13 share copy of one exact transfer's definition: only its `info` dictionary, so the info hash is unchanged
 * and no tracker address, passkey, comment or web seed is included. Built from a fresh engine read and checked again
 * before it is offered; anything that does not match this transfer is never shared.
 */
sealed interface MetainfoShareCopy {
    class Ready(val bytes: ByteArray, val preview: TorrentMetainfoPreview, val droppedKeys: List<String>,
        val namesSource: Boolean) : MetainfoShareCopy
    data object NotAvailable : MetainfoShareCopy
    data object Unsupported : MetainfoShareCopy
    data object IdentityMismatch : MetainfoShareCopy

    companion object {
        fun of(bytes: ByteArray?, expectedInfoHash: String): MetainfoShareCopy {
            when (val review = MetainfoReview.of(bytes, expectedInfoHash)) {
                MetainfoReview.NotAvailable -> return NotAvailable
                MetainfoReview.Unsupported -> return Unsupported
                MetainfoReview.IdentityMismatch -> return IdentityMismatch
                is MetainfoReview.Reviewed -> Unit
            }
            val copy = try { TorrentMetainfoReader.infoOnlyCopy(requireNotNull(bytes)) } catch (_: Exception) { return Unsupported }
            // Re-read the copy itself: the same identity, and no tracker left in it.
            val preview = try { TorrentMetainfoReader.preview(copy.bytes) } catch (_: Exception) { return Unsupported }
            if (!preview.infoHashV1.equals(expectedInfoHash, ignoreCase = true)) return IdentityMismatch
            if (preview.trackerCount != 0 || preview.trackerHosts.isNotEmpty() || preview.webSeedFieldsPresent) return Unsupported
            return Ready(copy.bytes, preview, copy.droppedKeys, copy.namesSource)
        }

        /** Plain ASCII, from the info hash: the owned export provider accepts no other characters. */
        fun filename(preview: TorrentMetainfoPreview): String = "chunks-${preview.infoHashV1.lowercase()}-no-trackers.torrent"
    }
}

internal fun webSeedReviewLine(preview: TorrentMetainfoPreview): String {
    if (!preview.webSeedFieldsPresent) return "Web Seeds: none in the definition."
    if (preview.webSeedCount == 0) return "Web Seed fields are present. Their address hosts could not be confirmed."
    val shown = preview.webSeedHosts.take(MetainfoReview.MAX_HOSTS_SHOWN)
    val hidden = preview.webSeedHosts.size - shown.size
    return "Web Seeds: ${preview.webSeedCount} recognized ${if (preview.webSeedCount == 1) "address" else "addresses"} on " +
        shown.joinToString(", ") + (if (hidden > 0) ", and $hidden more." else ".")
}

/** What the share copy holds and leaves out, said before and after it is prepared. */
fun metainfoShareCopyLines(copy: MetainfoShareCopy.Ready): List<String> = buildList {
    add("Prepared a read-only copy of this transfer's .torrent definition with the same info hash " +
        "(${copy.preview.infoHashV1}). The receiving app controls where it goes.")
    add("Left out: every tracker address, so no passkey" +
        (if (copy.droppedKeys.isEmpty()) "." else " (removed: ${copy.droppedKeys.joinToString(", ")})."))
    if (copy.preview.isPrivate) add("This is a private transfer. Someone who opens the copy finds peers only " +
        "through a tracker they add with their own access.")
    if (copy.namesSource) add("The definition's info section names a source, which may identify the tracker. " +
        "It cannot be removed without changing the info hash.")
    add("Nothing was added, started or changed.")
}
