package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.l10n.tr

/** Exact-job observations after Add. Placeholder bytes are never payload progress. */
data class RemoteAddProgress(
    val registered: Boolean,
    val metadataPending: Boolean? = null,
    val started: Boolean? = null,
    val traffic: RemoteTrafficSample? = null
) {
    val payloadSizeBytes: Long? get() = traffic?.expectedBytes?.takeIf { metadataPending == false }
    val payloadVerifiedBytes: Long? get() = traffic?.verifiedBytes?.takeIf { metadataPending == false }

    fun summary(): String = when {
        !registered -> tr("rpc.remote_add_progress.waiting_for_the_remote_client_to_register",
            "Waiting for the remote client to register this torrent. Do not submit it again.")
        started == false -> if (metadataPending == true) tr("rpc.remote_add_progress.stopped_magnet_metadata_is_still_pending",
            "Stopped. Magnet metadata is still pending.") else tr("common.stopped", "Stopped.")
        metadataPending == true -> if ((traffic?.peers ?: 0L) > 0L)
            tr("rpc.remote_add_progress.fetching_magnet_metadata_from_peers", "Fetching magnet metadata from peers.") else tr("rpc.remote_add_progress.fetching_magnet_metadata_waiting_for_peers",
                "Fetching magnet metadata. Waiting for peers.")
        metadataPending == null -> tr("rpc.remote_add_progress.torrent_registered_metadata_status_is_unavailable_on",
            "Torrent registered. Metadata status is unavailable on this remote client.")
        traffic?.expectedBytes != null && traffic.expectedBytes > 0L &&
            traffic.verifiedBytes == traffic.expectedBytes -> tr("rpc.remote_add_progress.download_complete_all_payload_pieces_verified_by",
                "Download complete. All payload pieces verified by rTorrent.")
        traffic?.active == false -> tr("rpc.remote_add_progress.metadata_resolved_waiting_for_rtorrent_to_activate",
            "Metadata resolved. Waiting for rTorrent to activate the download.")
        (traffic?.rateBytesPerSecond ?: 0L) > 0L && (traffic?.receivedBytes ?: 0L) > 0L ->
            tr("rpc.remote_add_progress.downloading_payload_from_peers", "Downloading payload from peers.")
        traffic?.peers == 0L -> tr("rpc.remote_add_progress.metadata_resolved_waiting_for_peers", "Metadata resolved. Waiting for peers.")
        else -> tr("rpc.remote_add_progress.metadata_resolved_waiting_for_payload_traffic",
            "Metadata resolved. Waiting for payload traffic.")
    }
}
