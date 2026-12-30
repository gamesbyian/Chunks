package io.github.gamesbyian.chunks.rpc

/** The exact rTorrent network methods, in multicall read order. */
internal enum class RTorrentNetworkMethod(val getter: String, val setter: String) {
    PEER_EXCHANGE("protocol.pex", "protocol.pex.set"),
    NORMAL_PEERS("throttle.max_peers.normal", "throttle.max_peers.normal.set"),
    PORT_RANGE("network.port_range", "network.port_range.set"),
    UPLOAD_SLOTS("throttle.max_uploads", "throttle.max_uploads.set"),
    DOWNLOAD_SLOTS("throttle.max_downloads", "throttle.max_downloads.set"),
    SEED_PEERS("throttle.max_peers.seed", "throttle.max_peers.seed.set"),
    SEED_MINIMUM("throttle.min_peers.seed", "throttle.min_peers.seed.set"),
    NORMAL_MINIMUM("throttle.min_peers.normal", "throttle.min_peers.normal.set"),
    MINIMUM_UPLOAD_SLOTS("throttle.min_uploads", "throttle.min_uploads.set"),
    MINIMUM_DOWNLOAD_SLOTS("throttle.min_downloads", "throttle.min_downloads.set"),
    GLOBAL_UPLOAD_CEILING("throttle.max_uploads.global", "throttle.max_uploads.global.set"),
    GLOBAL_DOWNLOAD_CEILING("throttle.max_downloads.global", "throttle.max_downloads.global.set"),
    UPLOAD_RATE("throttle.global_up.max_rate", "throttle.global_up.max_rate.set_kb"),
    DOWNLOAD_RATE("throttle.global_down.max_rate", "throttle.global_down.max_rate.set_kb"),
}
