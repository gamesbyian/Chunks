package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O218: whether one rTorrent registration takes peer addresses from its other peers. rTorrent never allows it for a
 * private torrent, and neither does this editor. The load time and place bind the answer to this exact registration.
 */
internal data class RTorrentPeerExchange(
    val enabled: Boolean, val private: Boolean,
    private val name: String, private val directory: String, private val loaded: Long
) {
    override fun toString() = "rTorrent peer exchange (redacted)"
}

internal class RTorrentPeerExchangeEditor(private val remote: RTorrentRemote, private val job: RemoteTransfer) {
    private val family = object : ClientSettingFamily<RTorrentPeerExchange, Unit, Boolean> {
        override suspend fun read() = remote.peerExchange(job)
        override fun representable(reviewed: RTorrentPeerExchange, field: Unit, target: Boolean) =
            if (reviewed.private) tr("common.this_torrent_is_private_so_its_peers",
                "This torrent is private, so its peers may come only from its own tracker.") else null
        override suspend fun write(reviewed: RTorrentPeerExchange, field: Unit, target: Boolean) {
            remote.call("d.peer_exchange.set", listOf(job.hash, if (target) 1L else 0L))
        }
        override fun satisfies(observed: RTorrentPeerExchange, field: Unit, target: Boolean) = observed.enabled == target
        override fun unchangedExcept(reviewed: RTorrentPeerExchange, observed: RTorrentPeerExchange, field: Unit) =
            reviewed.copy(enabled = observed.enabled) == observed
    }
    private val edit = ClientSettingEdit(family,
        record = ClientSettingRecord(TransferActionKind.OPTION, job.hash) { remote.actionEnvironment })
    suspend fun read() = try { family.read() } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    suspend fun set(reviewed: RTorrentPeerExchange, enabled: Boolean) = edit.apply(reviewed, Unit, enabled)
}
