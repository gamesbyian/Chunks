package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.07 for a remote client: the direction of the peers that client is connected to now for one exact transfer, as
 * the client itself reports it, read once on request. A peer that connected IN is TESTED evidence that the remote
 * client accepted a connection on its peer port, and the peer's address class says from where (see
 * [LocalReachability.addressKind]; no name is ever looked up). No incoming peer is UNKNOWN, never "blocked".
 * Peer addresses are classified and counted only; none is kept or shown.
 */
data class RemotePeerDirections(
    val connectedPeers: Int,
    val incomingFromPublic: Int,
    val incomingFromPrivate: Int,
    /** Incoming peers whose address could not be read. */
    val incomingUnclassified: Int,
    /** Peers whose direction the client did not report. */
    val directionUnreported: Int
) {
    init {
        listOf(connectedPeers, incomingFromPublic, incomingFromPrivate, incomingUnclassified, directionUnreported)
            .forEach { require(it >= 0) }
        require(incomingFromPublic.toLong() + incomingFromPrivate + incomingUnclassified + directionUnreported <= connectedPeers)
    }

    val incomingNow: Int get() = incomingFromPublic + incomingFromPrivate + incomingUnclassified

    /** Accumulates one connected peer at a time; [incoming] null means the client did not say. */
    class Builder {
        private var connected = 0
        private var public = 0
        private var private = 0
        private var unclassified = 0
        private var unreported = 0

        fun peer(incoming: Boolean?, address: String?) {
            require(++connected <= MAX_PEERS) { tr("model.remote_peer_directions.too_many_peers_in_one_reply",
                "Too many peers in one reply") }
            when (incoming) {
                null -> unreported++
                false -> Unit
                true -> when (address?.let(LocalReachability::addressKind) ?: LocalReachability.AddressKind.UNKNOWN) {
                    LocalReachability.AddressKind.PUBLIC -> public++
                    LocalReachability.AddressKind.PRIVATE -> private++
                    LocalReachability.AddressKind.UNKNOWN -> unclassified++
                }
            }
        }

        fun build() = RemotePeerDirections(connected, public, private, unclassified, unreported)
    }

    companion object {
        const val MAX_PEERS = 5_000
    }
}

/** Plain-language lines for one remote client: what was tested, from where, and what stays unknown. */
fun remotePeerDirectionLines(facts: RemotePeerDirections, clientLabel: String): List<String> = buildList {
    add(tr("model.remote_peer_directions.connected_now_peers_of_which_connected_in",
        "Connected now: {connectedPeers} peers, of which {incomingNow} connected in to {clientLabel}.",
        facts.connectedPeers, facts.incomingNow, clientLabel))
    when {
        facts.incomingFromPublic > 0 -> add(tr("model.remote_peer_directions.tested_of_them_connected_from_a_public",
            "Tested: {incomingFromPublic} of them connected from a public address, so {clientLabel} accepted a connection from the " +
            "internet for this transfer.",
            facts.incomingFromPublic, clientLabel))
        facts.incomingFromPrivate > 0 -> add(tr("model.remote_peer_directions.tested_of_them_connected_from_a_private",
            "Tested: {incomingFromPrivate} of them connected from a private or local address. That shows reachability from that " +
            "network only, not from the internet.",
            facts.incomingFromPrivate))
        facts.incomingUnclassified > 0 -> add(tr("model.remote_peer_directions.tested_of_them_connected_in_from_an",
            "Tested: {incomingUnclassified} of them connected in, from an address that could not be read, so where from is not known.",
            facts.incomingUnclassified))
        else -> add(tr("model.remote_peer_directions.unknown_no_peer_is_connected_in_right",
            "Unknown: no peer is connected in right now. {clientLabel} may be unreachable on its peer port, or no peer has tried. " +
            "Outgoing connections still work without it.",
            clientLabel))
    }
    if (facts.incomingFromPublic > 0 && facts.incomingUnclassified > 0)
        add(tr("common.incoming_peers_had_an_address_that_could",
            "{incomingUnclassified} incoming peers had an address that could not be read.",
            facts.incomingUnclassified))
    if (facts.directionUnreported > 0) add(tr("model.remote_peer_directions.peers_had_no_direction_reported_by_the",
        "{directionUnreported} peers had no direction reported by the client.",
        facts.directionUnreported))
    add(tr("model.remote_peer_directions.read_from_the_client_now_peer_addresses",
        "Read from the client now. Peer addresses are counted, not shown or kept. Chunks runs no external port test."))
}
