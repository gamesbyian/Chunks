package io.github.gamesbyian.chunks

import java.net.InetAddress

/** Release cannot install a controlled proxy or substitute a source transport. */
internal fun defaultTorrentLinkTransport(): TorrentLinkTransport = PinnedTorrentLinkTransport()

internal fun defaultTorrentLinkResolver(): (String) -> List<InetAddress> =
    { InetAddress.getAllByName(it).toList() }
