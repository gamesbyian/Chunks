package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.11 for a remote client, read once on request: how the peers connected now were found, the DHT nodes the whole client
 * knows, and the bytes whose piece hash the client confirmed. Null is not reported, never zero.
 */
internal data class PeerOrigins(
    /** Connected peers by how the client found them. Null when the client does not say. */
    val found: Map<Origin, Int>? = null,
    /** One peer can count under several origins, so the counts are not a total. */
    val overlapping: Boolean = false,
    /** The client's own DHT nodes, for all its transfers together. */
    val dhtNodes: Long? = null,
    val verifiedBytes: Long? = null,
    /** Received or found bytes in pieces that no hash check has confirmed. */
    val uncheckedBytes: Long? = null
) {
    enum class Origin(private val labelMessage: Message) {
        TRACKER(message("model.peer_origins.trackers", "trackers")), DHT(Message { "DHT" }), PEX(message("common.peer_exchange_2", "peer exchange")), LOCAL(message("model.peer_origins.local_discovery", "local discovery")),
        INCOMING(message("model.peer_origins.connected_in", "connected in")), CACHE(message("model.peer_origins.remembered_from_before", "remembered from before")), EXTENSION(message("model.peer_origins.sent_by_another_peers_extension_message",
            "sent by another peer's extension message"));
        val label: String get() = labelMessage.text
    }

    init {
        found?.values?.forEach { require(it in 0..MAX_PEERS) }
        listOf(dhtNodes, verifiedBytes, uncheckedBytes).forEach { require(it == null || it >= 0) }
    }

    val reportsAnything get() = found != null || dhtNodes != null || verifiedBytes != null

    companion object {
        const val MAX_PEERS = 10_000_000

        /** Whole pieces that passed their check, as bytes. The last piece can be shorter, so the total is the limit. */
        fun pieces(count: Long?, size: Long?, total: Long?): Long? {
            if (count == null || size == null || total == null || count < 0 || size !in 1..MAX_PIECE || total < 0) return null
            val wholePieces = total / size
            if (count <= wholePieces) return count * size
            return total.takeIf { total % size != 0L && count - wholePieces == 1L }
        }

        val transmissionKeys = mapOf("fromTracker" to Origin.TRACKER, "fromDht" to Origin.DHT, "fromPex" to Origin.PEX,
            "fromLpd" to Origin.LOCAL, "fromIncoming" to Origin.INCOMING, "fromCache" to Origin.CACHE, "fromLtep" to Origin.EXTENSION)
        val qBittorrentRows = mapOf("** [DHT] **" to Origin.DHT, "** [PeX] **" to Origin.PEX, "** [LSD] **" to Origin.LOCAL)

        private const val MAX_PIECE = 1L shl 30
    }
}

internal fun peerOriginLines(facts: PeerOrigins, clientLabel: String): List<String> = listOf(
    facts.found.let { found -> when {
        found == null -> tr("model.peer_origins.how_peers_were_found_does_not_report",
            "How peers were found: {clientLabel} does not report it for each peer.",
            clientLabel)
        found.values.all { it == 0 } -> tr("model.peer_origins.how_peers_were_found_no_connected_peer",
            "How peers were found: no connected peer now.")
        else -> tr("model.peer_origins.connected_peers_by_how_they_were_found",
            "Connected peers by how they were found: {entries}.{overlapping, select, yes { One peer can count more than once.} other " +
            "{}}",
            found.filterValues { it > 0 }
            .entries.joinToString(", ") { "${it.key.label} ${it.value}" }, facts.overlapping)
    } },
    tr("model.peer_origins.dht_nodes_known_to", "DHT nodes known to {clientLabel}: {dhtNodes}", clientLabel, (facts.dhtNodes?.let {
        if (it == 0L) tr("model.peer_origins.0_so_dht_is_off_or_has", "0, so DHT is off or has not started.") else tr("model.peer_origins.shared_by_all_its_transfers_nodes_are",
            "{value}, shared by all its transfers. Nodes are not peers with this content.",
            it)
    } ?: tr("common.not_reported_3", "not reported."))),
    tr("model.peer_origins.checked_against_the_torrents_hashes",
        "Checked against the torrent's hashes: {verifiedBytes}.{takeIf}",
        (facts.verifiedBytes?.let(Units::bytes) ?: tr("common.not_reported", "not reported")), (facts.uncheckedBytes?.takeIf { it > 0 }?.let { tr("model.peer_origins.another_is_not_checked_yet",
            " Another {value} is not checked yet.",
            Units.bytes(it)) } ?: "")))
