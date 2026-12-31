package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemotePeerAddress
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.net.InetAddress
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Copy a completed server transfer's actual bytes onto the local device, with the
 * remote client as a direct BitTorrent peer (magnet `x.pe`, BEP 9).
 *
 * This is a real payload copy, unlike [TorrentIdentityHandoff] alone: the
 * local engine fetches the metadata and every piece from the server and
 * verifies each piece against the torrent's own hashes. The server transfer
 * is never changed or removed (Copy, not Move), and other public peers may
 * also contribute pieces. Building the plan only reads; the local device Add still
 * goes through its own review and explicit confirmation.
 *
 * libtorrent accepts `x.pe` only as an IP literal, so the host is resolved
 * here and the chosen address is shown to the user before anything happens.
 */
internal object ServerToLocalCopy {
    sealed interface Plan
    data class Ready(
        val magnet: String, val peer: String, val bytes: Long,
        /** Where [peer] came from, shown so the user can judge it. */
        val addressSource: RemotePeerAddress.Source = RemotePeerAddress.Source.ANNOUNCED
    ) : Plan
    /** [addressProblem]: the user may fix this one by entering the server's address. */
    data class Refused(val reason: String, val addressProblem: Boolean = false) : Plan

    fun plan(
        transfer: RemoteTransfer,
        source: RemotePeerSource,
        resolve: (String) -> List<InetAddress>
    ): Plan = plan(transfer, source, resolve, addressOverride = null)

    fun plan(
        transfer: RemoteTransfer,
        source: RemotePeerSource,
        resolve: (String) -> List<InetAddress>,
        /** User-entered server address, used instead of the reported ones. */
        addressOverride: String?,
        /** Every hash of a job its client lists by a shortened v2 hash. That short hash alone names no torrent. */
        registered: TorrentIdentity? = null
    ): Plan {
        val identity = if (registered != null) TorrentIdentityHandoff.prepare(registered, transfer.name)
            else TorrentIdentityHandoff.prepare(transfer.hash, transfer.name)
                ?: return Refused(tr("model.server_to_local_copy.only_transfers_with_a_v1_info_hash",
                    "Only transfers with a v1 info hash can be copied to the local device."))
        if (transfer.sizeBytes <= 0 || transfer.completedBytes != transfer.sizeBytes)
            return Refused(tr("model.server_to_local_copy.the_remote_client_has_of_this_transfer",
                "The remote client has {fractionComplete}% of this transfer. It can only send what it holds, so finish the download " +
                "on the remote client first.",
                (transfer.fractionComplete * 100).toInt()))
        if (source.isPrivate)
            return Refused(tr("model.server_to_local_copy.this_is_a_private_torrent_does_not",
                "This is a private torrent. {client} does not share private torrents' metadata this way, and their trackers' rules " +
                "may forbid it.",
                source.client))
        if (!source.isActive)
            return Refused(tr("model.server_to_local_copy.the_remote_client_is_not_running_this",
                "The remote client is not running this torrent right now, so it cannot send it. Start it on the remote client, then " +
                "try again."))
        if (source.listenPort !in 1L..65535L)
            return Refused(tr("model.server_to_local_copy.the_remote_client_did_not_report_a",
                "The remote client did not report a usable BitTorrent listening port."))
        return when (val at = RemotePeerAddress.resolve(source, resolve, addressOverride)) {
            is RemotePeerAddress.Refused -> Refused(at.reason, at.addressProblem)
            is RemotePeerAddress.At -> {
                val peer = (if (':' in at.literal) "[${at.literal}]" else at.literal) + ":" + source.listenPort
                Ready("$identity&x.pe=$peer", peer, transfer.sizeBytes, at.source)
            }
        }
    }
}
