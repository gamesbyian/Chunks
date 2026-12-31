package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.l10n.tr

/**
 * No tracker URL, announce response, passkey, peer IP or fault body leaves
 * rTorrent. Counts are historical *session* observations, not current peer
 * reachability and not proof the torrent has usable seeders.
 */
data class RemoteTrackerHealth(
    val total: Int,
    val enabled: Int,
    val successfulAnnounces: Long,
    val failedAnnounces: Long,
    /** Maximum peers returned by one tracker at its latest announce. */
    val maxAnnouncedPeers: Long?
) {
    init {
        require(total in 0..256 && enabled in 0..total)
        require(successfulAnnounces >= 0L && failedAnnounces >= 0L)
        require(maxAnnouncedPeers == null || maxAnnouncedPeers >= 0L)
    }

    fun summary(): String = when {
        total == 0 ->
            tr("rpc.remote_tracker_health.no_trackers_are_configured_for_this_torrent",
                "No trackers are configured for this torrent. If rTorrent supports and enables DHT, discovery may still be possible.")
        enabled == 0 ->
            tr("rpc.remote_tracker_health.all_configured_trackers_are_disabled_tracker_based",
                "All {total} configured trackers are disabled; tracker-based discovery will not run until enabled.",
                total)
        successfulAnnounces == 0L && failedAnnounces > 0L ->
            tr("rpc.remote_tracker_health.tracker_announces_have_failed_without_a_recorded",
                "Tracker announces have failed without a recorded success in this session. Inspect the remote client's tracker errors " +
                "and network access.")
        successfulAnnounces == 0L ->
            tr("rpc.remote_tracker_health.no_successful_tracker_announce_recorded_in_this",
                "No successful tracker announce recorded in this session yet. Wait for scheduling or inspect tracker connectivity.")
        maxAnnouncedPeers == 0L ->
            tr("rpc.remote_tracker_health.at_least_one_tracker_announce_succeeded_but",
                "At least one tracker announce succeeded, but no peers were reported by the latest tracker counters. This may reflect " +
                "swarm availability or stale counters.")
        maxAnnouncedPeers != null && maxAnnouncedPeers > 0L ->
            tr("rpc.remote_tracker_health.a_tracker_previously_reported_peers_this_does",
                "A tracker previously reported peers; this does not prove that rTorrent connected to them or downloaded bytes.")
        else ->
            tr("rpc.remote_tracker_health.tracker_history_is_available_but_recent_peer",
                "Tracker history is available, but recent peer counts are unsupported. Check the remote client's peer list and " +
                "byte-progress observation.")
    }
}
