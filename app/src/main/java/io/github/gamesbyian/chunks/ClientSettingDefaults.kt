package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client

/**
 * What a new installation of each client reports, so one section can be put back to it (O134).
 * Read from new profiles of the named versions. Values that follow the computer, such as memory
 * and open files, are left out. This is a comparison only: each change keeps its own review.
 */
internal object ClientSettingDefaults {
    fun values(client: Client): Map<String, Long>? = text(client)?.split(' ')
        ?.associate { it.substringBeforeLast('=') to it.substringAfterLast('=').toLong() }

    private fun text(client: Client): String? = when (client) {
        Client.TRANSMISSION_BANDWIDTH -> "download-policy=0 upload-policy=0 alternate-download=50000 alternate-upload=50000"
        Client.TRANSMISSION_QUEUE -> "downloads=5 seeds=-1 stalled_minutes=30 exempt_slow=1"
        Client.TRANSMISSION_SEEDING -> "ratio-hundredths=-1 idle-minutes=-1"
        Client.TRANSMISSION_NETWORK -> "peers_global=200 peers_per_torrent=50"
        Client.TRANSMISSION_SCHEDULE -> "enabled=0 start=540 end=1020 days=127"
        Client.TRANSMISSION_DOWNLOADS -> "add_paused=0 partial_suffix=0"
        Client.TRANSMISSION_DISK -> "cache_size=4096"
        Client.TRANSMISSION_ADVANCED -> "utp-enabled=1 trash-original-torrent-files=0"

        Client.QBITTORRENT_BANDWIDTH -> "download-policy=0 upload-policy=0 alternate-download=10240 alternate-upload=10240"
        Client.QBITTORRENT_QUEUE -> "queueing=1 downloads=3 seeds=3 total=5 checking=1 exempt_slow=0 " +
            "slow_download=2 slow_upload=2 slow_seconds=60"
        Client.QBITTORRENT_SEEDING -> "ratio-hundredths=-1 seeding-minutes=-1 idle-minutes=-1"
        Client.QBITTORRENT_NETWORK -> "peers_global=500 peers_per_torrent=100 upload_slots_global=20 " +
            "upload_slots_per_torrent=4 attempts_per_second=30"
        Client.QBITTORRENT_SCHEDULE -> "enabled=0 start=480 end=1200 days=0"
        Client.QBITTORRENT_DOWNLOADS -> "add_paused=0 partial_suffix=0 preallocate=0 queue_new_first=0"
        Client.QBITTORRENT_DISK -> "async_io_threads=10 hashing_threads=1 file_pool=100 checking_memory=32768 disk_queue=1024"
        Client.QBITTORRENT_ADVANCED -> "bittorrent_protocol=0 utp_tcp_mixed_mode=0 anonymous_mode=0 " +
            "enable_multi_connections_from_same_ip=0 block_peers_on_privileged_ports=0 resolve_peer_countries=1 " +
            "peer_turnover=4 peer_turnover_cutoff=90 peer_turnover_interval=300 limit_utp_rate=1 limit_tcp_overhead=0 " +
            "limit_lan_peers=1 upload_slots_behavior=0 upload_choking_algorithm=1 enable_upload_suggestions=0 " +
            "send_buffer_watermark=500 send_buffer_low_watermark=10 send_buffer_watermark_factor=50 request_queue_size=500 " +
            "enable_piece_extent_affinity=0 enable_coalesce_read_write=0 disk_io_type=0 disk_io_read_mode=1 " +
            "disk_io_write_mode=1 save_resume_data_interval=60 announce_to_all_trackers=0 announce_to_all_tiers=1 " +
            "reannounce_when_address_changed=0 merge_trackers=0 max_concurrent_http_announces=50 " +
            "validate_https_tracker_certificate=1 stop_tracker_timeout=2 torrent_content_layout=0 " +
            "torrent_stop_condition=0 recheck_completed_torrents=0"

        Client.DELUGE_BANDWIDTH -> "download-policy=0 upload-policy=0"
        Client.DELUGE_QUEUE -> "downloads=3 seeds=5 total=8 exempt_slow=0"
        Client.DELUGE_SEEDING -> "ratio-hundredths=-1"
        Client.DELUGE_NETWORK -> "peers_global=200 peers_per_torrent=-1 upload_slots_global=4 " +
            "upload_slots_per_torrent=-1 attempts_per_second=20"
        Client.DELUGE_DOWNLOADS -> "add_paused=0 preallocate=0 queue_new_first=0"
        Client.DELUGE_ADVANCED -> "enc_level=2 natpmp=1 max_half_open_connections=50 rate_limit_ip_overhead=1 " +
            "ignore_limits_on_local_network=1 max_download_speed_per_torrent=-1 max_upload_speed_per_torrent=-1 " +
            "auto_managed=1 auto_manage_prefer_seeds=0 super_seeding=0"

        Client.RTORRENT_BANDWIDTH -> "download-policy=0 upload-policy=0"
        Client.RTORRENT_NETWORK -> "seed_peers=-1 seed_minimum=-1 peers_per_torrent=200 normal_minimum=100 " +
            "upload_slots_per_torrent=50 download_slots_per_torrent=50 min_upload_slots=0 min_download_slots=0 " +
            "global_upload_ceiling=0 global_download_ceiling=0"
        Client.RTORRENT_DOWNLOADS -> "preallocate=0"
        Client.RTORRENT_ADVANCED -> "network.send_buffer.size=0 network.receive_buffer.size=0 pieces.preload.type=0 " +
            "pieces.preload.min_size=262144 pieces.preload.min_rate=5120 pieces.sync.always_safe=0 pieces.sync.timeout=600 " +
            "pieces.sync.timeout_safe=900 network.http.ssl_verify_peer=1 network.http.ssl_verify_host=1 trackers.use_udp=1 " +
            "trackers.numwant=-1 network.http.dns_cache_timeout=60 pieces.hash.on_completion=1 session.on_completion=1 " +
            "network.xmlrpc.size_limit=524288"

        Client.ARIA2 -> "max-concurrent-downloads=5 max-overall-download-limit=0 max-overall-upload-limit=0 " +
            "max-download-limit=0 max-upload-limit=0 bt-max-peers=55 split=5 max-tries=5 retry-wait=0 connect-timeout=60 " +
            "timeout=60 bt-tracker-connect-timeout=60 bt-tracker-timeout=60 bt-stop-timeout=0 enable-http-keep-alive=1 " +
            "ftp-reuse-connection=1 max-connection-per-server=1 bt-request-peer-speed-limit=51200 bt-max-open-files=100 " +
            "lowest-speed-limit=0 max-file-not-found=0 stream-piece-selector=0 min-split-size=20971520 seed-ratio=100 " +
            "bt-require-crypto=0 bt-min-crypto-level=0 enable-peer-exchange=1 bt-enable-lpd=0 bt-prioritize-piece=0 " +
            "bt-tracker-interval=0 file-allocation=1"
        Client.BIGLYBT -> "download-queue-size=4 active-queue-size=4 speed-limit-down=0 speed-limit-up=0 " +
            "seedRatioLimit=0 start-added-torrents=1 rename-partial-files=0 encryption=0"
        // One transfer follows its client, and the Local Device has its own reset.
        else -> null
    }

    /** The versions the values were read from. */
    fun source(client: Client): String = when (client.wire.substringBefore('-')) {
        "transmission" -> "Transmission 4.0"
        "qbittorrent" -> "qBittorrent 4.6 and 5.1"
        "deluge" -> "Deluge 2.1"
        "rtorrent" -> "rTorrent 0.9.8"
        "aria2" -> "aria2 1.37"
        else -> "BiglyBT 4.2"
    }
}
