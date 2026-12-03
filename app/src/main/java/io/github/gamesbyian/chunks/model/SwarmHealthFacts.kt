package io.github.gamesbyian.chunks.model

/**
 * F08.11 swarm facts as the owning engine reported them, kept as distinct kinds of evidence:
 * peers this engine is CONNECTED to now, totals a tracker REPORTED (scrape), peer addresses merely KNOWN (from any
 * discovery source: trackers, DHT or peer exchange; not connected), and availability. Null is unknown, never zero.
 */
data class SwarmHealthFacts(
    val source: String,
    /** Connected peers including connected seeds. */
    val connectedPeers: Int?,
    val connectedSeeds: Int?,
    val trackerReportedSeeds: Int?,
    val trackerReportedLeechers: Int?,
    val knownPeerAddresses: Int?,
    /** Distributed copies among connected peers ×1000; null when the engine does not compute it (e.g. seeding). */
    val availabilityThousandths: Int?
) {
    init {
        require(source.isNotBlank())
        listOf(connectedPeers, connectedSeeds, trackerReportedSeeds, trackerReportedLeechers, knownPeerAddresses,
            availabilityThousandths).forEach { require(it == null || it >= 0) }
        require(connectedSeeds == null || connectedPeers == null || connectedSeeds <= connectedPeers)
    }

    companion object {
        /** libtorrent reports -1 for "no scrape / not computed"; any negative is unknown. */
        fun known(value: Int): Int? = value.takeIf { it >= 0 }

        fun libtorrent(numPeers: Int, numSeeds: Int, numComplete: Int, numIncomplete: Int, listPeers: Int,
            distributedCopies: Float): SwarmHealthFacts {
            val peers = known(numPeers)
            return SwarmHealthFacts("Local engine", peers, known(numSeeds)?.let { if (peers != null) minOf(it, peers) else it },
                known(numComplete), known(numIncomplete), known(listPeers),
                distributedCopies.takeIf { it >= 0f && it.isFinite() }?.let { (it * 1000).toInt() })
        }
    }
}
