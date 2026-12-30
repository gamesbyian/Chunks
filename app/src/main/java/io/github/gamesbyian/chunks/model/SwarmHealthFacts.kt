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
        require((connectedPeers ?: 0) >= 0 && (connectedSeeds ?: 0) >= 0 &&
            (trackerReportedSeeds ?: 0) >= 0 && (trackerReportedLeechers ?: 0) >= 0 &&
            (knownPeerAddresses ?: 0) >= 0 && (availabilityThousandths ?: 0) >= 0)
        require(connectedSeeds == null || connectedPeers == null || connectedSeeds <= connectedPeers)
    }

    val reportsAnything: Boolean
        get() = connectedPeers != null || connectedSeeds != null || trackerReportedSeeds != null ||
            trackerReportedLeechers != null || knownPeerAddresses != null || availabilityThousandths != null

    companion object {
        /** A remote's optional field: an integral count 0..10,000,000, else unknown. Never throws. */
        fun count(raw: Any?): Int? {
            val value = when (raw) {
                is Int -> raw.toLong()
                is Long -> raw
                is Number -> raw.toString().toLongOrNull() ?: return null
                else -> return null
            }
            return value.takeIf { it in 0..10_000_000 }?.toInt()
        }

        /** Distributed copies 0..100,000 as thousandths, else unknown (clients use -1 for "not computed"). */
        fun copies(raw: Any?): Int? {
            val value = (raw as? Number)?.toDouble() ?: return null
            return value.takeIf { it.isFinite() && it in 0.0..100_000.0 }?.let { (it * 1000).toInt() }
        }

        /** Null when the source reported none of the fields. */
        fun remote(source: String, connectedPeers: Int?, connectedSeeds: Int?, trackerSeeds: Int?,
            trackerLeechers: Int?, availabilityThousandths: Int?): SwarmHealthFacts? = SwarmHealthFacts(source,
            connectedPeers, connectedSeeds?.let { if (connectedPeers != null) minOf(it, connectedPeers) else it },
            trackerSeeds, trackerLeechers, null, availabilityThousandths).takeIf { it.reportsAnything }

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
