package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.l10n.tr

/**
 * A read-only point-in-time rTorrent diagnostic. The requested d.state is
 * not evidence of peer connection or downloaded bytes.
 * Nullable fields distinguish missing capabilities from false/zero.
 * Never include tracker URLs, RPC fault bodies or torrent paths in messages.
 */
data class RemoteTransferActivity(
    val active: Boolean?,
    val open: Boolean?,
    val connectedPeers: Long?,
    val downloadBytesPerSecond: Long?
) {
    fun summary(): String = when {
        active == false -> tr("rpc.remote_transfer_activity.rtorrent_is_not_active_the_start_state",
            "rTorrent is not active. The Start state may be set, but the engine has not activated this torrent. Check remote client " +
            "errors, hashing, queue limits or storage.")
        open == false -> tr("rpc.remote_transfer_activity.rtorrent_has_not_opened_this_torrent_check",
            "rTorrent has not opened this torrent. Check storage path, filesystem permissions and disk space.")
        active == true && connectedPeers == 0L ->
            tr("rpc.remote_transfer_activity.engine_active_0_peers_connected_check_trackers",
                "Engine active, 0 peers connected. Check trackers, DHT/peer discovery and whether live seeds exist.")
        active == true && downloadBytesPerSecond == 0L ->
            tr("rpc.remote_transfer_activity.engine_active_no_download_traffic_at_this",
                "Engine active, no download traffic at this instant. Check peer availability and tracker status.")
        active == true && (downloadBytesPerSecond ?: 0L) > 0 ->
            tr("rpc.remote_transfer_activity.engine_active_and_reporting_download_traffic_file",
                "Engine active and reporting download traffic. File completion still needs observation.")
        active == true -> tr("rpc.remote_transfer_activity.engine_active_peer_and_traffic_details_are",
            "Engine active. Peer and traffic details are not all available.")
        else -> tr("rpc.remote_transfer_activity.this_remote_client_did_not_expose_enough",
            "This remote client did not expose enough activity diagnostics. Inspect its tracker/error view.")
    }
}
