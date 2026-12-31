package io.github.gamesbyian.chunks.model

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
    enum class Origin(val label: String) {
        TRACKER("trackers"), DHT("DHT"), PEX("peer exchange"), LOCAL("local discovery"),
        INCOMING("connected in"), CACHE("remembered from before"), EXTENSION("sent by another peer's extension message")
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
        found == null -> "How peers were found: $clientLabel does not report it for each peer."
        found.values.all { it == 0 } -> "How peers were found: no connected peer now."
        else -> "Connected peers by how they were found: " + found.filterValues { it > 0 }
            .entries.joinToString(", ") { "${it.key.label} ${it.value}" } + "." +
            if (facts.overlapping) " One peer can count more than once." else ""
    } },
    "DHT nodes known to $clientLabel: " + (facts.dhtNodes?.let {
        if (it == 0L) "0, so DHT is off or has not started." else "$it, shared by all its transfers. Nodes are not peers with this content."
    } ?: "not reported."),
    "Checked against the torrent's hashes: " + (facts.verifiedBytes?.let(Units::bytes) ?: "not reported") + "." +
        (facts.uncheckedBytes?.takeIf { it > 0 }?.let { " Another ${Units.bytes(it)} is not checked yet." } ?: ""))
