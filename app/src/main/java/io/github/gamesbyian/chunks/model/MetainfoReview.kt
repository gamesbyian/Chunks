package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.l10n.joinedWithAnd
import io.github.gamesbyian.chunks.l10n.tr

/** One exact definition whose tracker and web seed addresses the person may choose to share. */
internal interface AddressedShare {
    /** Null when the client gives no definition, so only a magnet can be made. */
    val filename: String?
    val isPrivate: Boolean
    val hasTrackers: Boolean
    /** Addresses by host only; null when there are none to share or the list cannot be reviewed. */
    val disclosure: String?
    fun matches(bytes: ByteArray): Boolean
    fun sensitiveMagnet(fresh: ByteArray): String?
}

internal fun addressDisclosure(addresses: TorrentMetainfoReader.ShareAddresses): String? {
    fun describe(items: List<String>, label: String): String {
        val hosts = items.map { java.net.URI(it).host }.distinct()
        return tr("model.metainfo_review.on",
            "{itemsCount} {label}{itemsCount, plural, one {} other {es}} on {hosts}",
            items.size, label, hosts.joinToString())
    }
    return joinedWithAnd(buildList {
        if (addresses.trackers.isNotEmpty()) add(describe(addresses.trackers, tr("model.metainfo_review.tracker_address", "tracker address")))
        if (addresses.seeds.isNotEmpty()) add(describe(addresses.seeds, tr("model.metainfo_review.web_seed_address", "web seed address")))
    }).ifEmpty { null }
}

/** [identity] is the magnet with its topics and name; the reviewed addresses follow it. */
internal fun addressedMagnet(identity: String, addresses: TorrentMetainfoReader.ShareAddresses): String? {
    fun encode(value: String) = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    return buildString {
        append(identity)
        addresses.trackers.forEach { append("&tr=").append(encode(it)) }
        addresses.seeds.forEach { append("&ws=").append(encode(it)) }
    }.takeIf { it.length <= 8192 }
}

/**
 * F08.13 metainfo review: what this transfer's .torrent definition holds, shown with tracker HOST NAMES only. A
 * tracker address's path and query (where private trackers put a personal passkey) are never shown, kept or logged.
 * The review is read once, on request; it shares, saves and changes nothing.
 */
sealed interface MetainfoReview {
    class Reviewed internal constructor(
        val preview: TorrentMetainfoPreview, bytes: ByteArray, override val disclosure: String?
    ) : MetainfoReview, AddressedShare {
        private val fingerprint = digest(bytes)
        private fun digest(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        override fun matches(bytes: ByteArray) = fingerprint.contentEquals(digest(bytes))
        override val filename get() = "chunks-${preview.infoHashV1.lowercase()}.torrent"
        override val isPrivate get() = preview.isPrivate
        override val hasTrackers get() = preview.trackerCount > 0
        override fun sensitiveMagnet(fresh: ByteArray): String? {
            if (disclosure == null || !matches(fresh)) return null
            val addresses = TorrentMetainfoReader.shareAddresses(fresh) ?: return null
            val identity = TorrentIdentityHandoff.prepare(preview.infoHashV1, preview.name) ?: return null
            return addressedMagnet(identity, addresses)
        }
    }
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
            val (preview, addresses) = try {
                TorrentMetainfoReader.previewWithShareAddresses(bytes)
            } catch (_: Exception) { return Unsupported }
            return if (preview.infoHashV1.equals(expectedInfoHash, ignoreCase = true))
                Reviewed(preview, bytes, addresses?.let(::addressDisclosure)) else IdentityMismatch
        }
    }
}

fun metainfoReviewLines(review: MetainfoReview): List<String> = when (review) {
    MetainfoReview.NotAvailable -> listOf(tr("model.metainfo_review.no_complete_torrent_definition_is_held_for",
        "No complete .torrent definition is held for this transfer yet. A magnet shows one once its metadata arrives."))
    MetainfoReview.Unsupported -> listOf(tr("model.metainfo_review.this_transfers_torrent_definition_could_not_be",
        "This transfer's .torrent definition could not be reviewed here (for example BitTorrent v2 or hybrid metadata). Nothing was " +
        "shared or changed."))
    MetainfoReview.IdentityMismatch -> listOf(tr("model.metainfo_review.the_definition_read_back_did_not_match",
        "The definition read back did not match this transfer's info hash, so it is not shown. Nothing was shared or changed."))
    is MetainfoReview.Reviewed -> buildList {
        val p = review.preview
        add(tr("model.metainfo_review.name_in_the_definition", "Name in the definition: {pName}", p.name))
        add(tr("model.metainfo_review.info_hash_v1", "Info hash (v1): {infoHashV1}", p.infoHashV1))
        add(tr("model.metainfo_review.file_in_total",
            "{fileCount} {fileCount, plural, one {file} other {files}}, {sizeBytes} in total.",
            p.fileCount, Units.bytes(p.sizeBytes)))
        val pieces = p.sizeBytes / p.pieceLength + if (p.sizeBytes % p.pieceLength == 0L) 0 else 1
        add(tr("model.metainfo_review.piece_size_pieces", "Piece size {pieceLength}, {pieces} pieces.", Units.bytes(p.pieceLength), pieces))
        add(if (p.isPrivate) tr("model.metainfo_review.private_yes_clients_find_peers_only_through",
            "Private: yes. Clients find peers only through its trackers; DHT and peer exchange stay off for it.")
            else tr("model.metainfo_review.private_no_clients_may_also_find_peers",
                "Private: no. Clients may also find peers through DHT and peer exchange."))
        if (p.trackerCount == 0) add(tr("model.metainfo_review.trackers_none_in_the_definition", "Trackers: none in the definition."))
        else {
            val shown = p.trackerHosts.take(MetainfoReview.MAX_HOSTS_SHOWN)
            val more = p.trackerHosts.size - shown.size
            add(tr("model.metainfo_review.trackers_address_on_host",
                "Trackers: {trackerCount} {trackerCount, plural, one {address} other {addresses}} on {trackerHostsCount} " +
                "{trackerHostsCount, plural, one {host} other {hosts}}: {shown}{detail}.",
                p.trackerCount, p.trackerHosts.size, shown.joinToString(", "), (if (more > 0) tr("model.metainfo_review.and_more", ", and {more} more", more) else "")))
        }
        add(tr("model.metainfo_review.only_host_names_are_shown_a_shared",
            "Only host names are shown. A shared .torrent file holds the full tracker addresses, which for a private tracker can " +
            "include your personal passkey."))
        add(tr("model.metainfo_review.this_review_shared_saved_and_changed_nothing", "This review shared, saved and changed nothing."))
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
            if (preview.trackerCount != 0 || preview.trackerHosts.isNotEmpty()) return Unsupported
            return Ready(copy.bytes, preview, copy.droppedKeys, copy.namesSource)
        }

        /** Plain ASCII, from the info hash: the owned export provider accepts no other characters. */
        fun filename(preview: TorrentMetainfoPreview): String = "chunks-${preview.infoHashV1.lowercase()}-no-trackers.torrent"
    }
}

/** What the share copy holds and leaves out, said before and after it is prepared. */
fun metainfoShareCopyLines(copy: MetainfoShareCopy.Ready): List<String> = buildList {
    add(tr("model.metainfo_review.prepared_a_read_only_copy_of_this",
        "Prepared a read-only copy of this transfer's .torrent definition with the same info hash ({infoHashV1}). The receiving app " +
        "controls where it goes.",
        copy.preview.infoHashV1))
    add(tr("model.metainfo_review.left_out_every_tracker_address_so_no",
        "Left out: every tracker address, so no passkey{detail}",
        (if (copy.droppedKeys.isEmpty()) "." else tr("model.metainfo_review.removed",
            " (removed: {droppedKeys}).",
            copy.droppedKeys.joinToString(", ")))))
    if (copy.preview.isPrivate) add(tr("model.metainfo_review.this_is_a_private_transfer_someone_who",
        "This is a private transfer. Someone who opens the copy finds peers only through a tracker they add with their own access."))
    if (copy.namesSource) add(tr("model.metainfo_review.the_definitions_info_section_names_a_source",
        "The definition's info section names a source, which may identify the tracker. It cannot be removed without changing the info " +
        "hash."))
    add(tr("model.metainfo_review.nothing_was_added_started_or_changed", "Nothing was added, started or changed."))
}
