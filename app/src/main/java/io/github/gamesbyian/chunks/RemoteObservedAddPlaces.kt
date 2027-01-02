package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.rTorrentAddDestinationProblem

/**
 * Read-only hints from the CURRENT authenticated server's fresh transfer list.
 * rTorrent exposes d.directory, not a general filesystem browsing API.
 * Hints are never treated as proof of a writable directory.
 *
 * A multi-file torrent commonly reports <parent>/<torrent name> as its
 * effective directory. Offer the parent rather than accidentally nesting
 * future torrents under that torrent's existing data.
 */
internal object RemoteObservedAddPlaces {
    private const val LIMIT = 8

    fun named(transfers: List<RemoteTransfer>): List<AddFolderSuggestions.Seen> = transfers.mapNotNull { transfer ->
        if (transfer.metadataPending == true) null
        else pathFor(transfer)?.let { AddFolderSuggestions.Seen(it, transfer.name) }
    }

    fun from(transfers: List<RemoteTransfer>): List<String> =
        transfers.mapNotNull(::pathFor).groupingBy { it }.eachCount().entries.sortedWith(
            compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }
        ).take(LIMIT).map { it.key }

    private fun pathFor(transfer: RemoteTransfer): String? {
        val directory = transfer.directory.trimEnd('/')
        val suffix = "/" + transfer.name
        val parent = if (transfer.name.isNotEmpty() &&
            directory.endsWith(suffix) && directory.length > suffix.length)
            directory.dropLast(suffix.length)
        else directory
        return parent.takeIf { rTorrentAddDestinationProblem(it) == null }
    }
}
