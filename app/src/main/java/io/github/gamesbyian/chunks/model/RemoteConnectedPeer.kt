package io.github.gamesbyian.chunks.model

/** One peer a remote client reports as connected to one transfer, read on request (F04.11). */
data class RemoteConnectedPeer(
    /** The canonical exact literal, or null when the client reported something that is not one address. */
    val address: String?,
    val port: Int?,
    /** The client name the peer reports about itself; unverified. */
    val client: String,
    val downBytesPerSecond: Long,
    val upBytesPerSecond: Long,
    /** True when the peer connected to the remote client; null when the client did not say. */
    val incoming: Boolean?
) {
    companion object { const val MAX_PEERS = 2_000 }
}
