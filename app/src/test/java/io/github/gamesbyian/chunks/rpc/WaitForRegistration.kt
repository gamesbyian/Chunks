package io.github.gamesbyian.chunks.rpc

/** For a wait loop after an add: qBittorrent can register the transfer between two reads, which means read again. */
internal suspend fun TorrentClient.torrentIfSettled(hash: String): ClientTorrent? =
    try { torrent(hash) } catch (_: QBittorrentClient.RegistrationAppeared) { null }
