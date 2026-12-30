package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.ClientTrusts
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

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
        val addressSource: AddressSource = AddressSource.ANNOUNCED
    ) : Plan
    /** [addressProblem]: the user may fix this one by entering the server's address. */
    data class Refused(val reason: String, val addressProblem: Boolean = false) : Plan

    enum class AddressSource(val label: String) {
        ANNOUNCED("the address the client announces"),
        BOUND("the address the client is bound to"),
        WEB_HOST("the web server's address"),
        ENTERED("the address you entered")
    }

    /** A bare hostname or IP literal, no scheme, port, path or credentials. */
    fun validOverride(raw: String): String? {
        val trimmed = raw.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty() || trimmed.length > 253) return null
        val hostname = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?)*")
        val ipv6 = Regex("[0-9A-Fa-f:.]+")
        return trimmed.takeIf { hostname.matches(it) || (':' in it && ipv6.matches(it)) }
    }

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
                ?: return Refused("Only transfers with a v1 info hash can be copied to the local device.")
        if (transfer.sizeBytes <= 0 || transfer.completedBytes != transfer.sizeBytes)
            return Refused("The remote client has ${(transfer.fractionComplete * 100).toInt()}% of this transfer. " +
                "It can only send what it holds, so finish the download on the remote client first.")
        if (source.isPrivate)
            return Refused("This is a private torrent. ${source.client} does not share private torrents' metadata " +
                "this way, and their trackers' rules may forbid it.")
        if (!source.isActive)
            return Refused("The remote client is not running this torrent right now, so it cannot send it. " +
                "Start it on the remote client, then try again.")
        if (source.listenPort !in 1L..65535L)
            return Refused("The remote client did not report a usable BitTorrent listening port.")
        return when (val at = peerAddress(source, resolve, addressOverride)) {
            is PeerAddress.Refused -> Refused(at.reason, at.addressProblem)
            is PeerAddress.At -> {
                val peer = (if (':' in at.literal) "[${at.literal}]" else at.literal) + ":" + source.listenPort
                Ready("$identity&x.pe=$peer", peer, transfer.sizeBytes, at.source)
            }
        }
    }

    sealed interface PeerAddress {
        data class At(val address: InetAddress, val source: AddressSource) : PeerAddress {
            val literal: String get() = address.hostAddress.substringBefore('%')
        }
        data class Refused(val reason: String, val addressProblem: Boolean = false) : PeerAddress
    }

    /** The one exact address this client's peers reach it at. */
    fun peerAddress(source: RemotePeerSource, resolve: (String) -> List<InetAddress>, addressOverride: String?): PeerAddress {
        // A torrent connection does not go through a client's proxy, and even the lookup would name the server.
        if (ClientTrusts.routes.covers(source.rpcHost)) return PeerAddress.Refused(
            "Chunks reaches this client only through a proxy, and this would connect to it directly. " +
                "Remove the proxy from the client's connection to use it.")
        // Announced, then bound, then the web host: a seedbox's rTorrent often
        // listens on a different address from the one serving ruTorrent.
        val entered = addressOverride?.let { validOverride(it) ?: return PeerAddress.Refused(
            "Enter only the host's IP address or hostname, without https://, a port or a path.",
            addressProblem = true) }
        val (host, origin) = when {
            entered != null -> entered to AddressSource.ENTERED
            source.announcedAddress != null -> source.announcedAddress to AddressSource.ANNOUNCED
            source.boundAddress != null -> source.boundAddress to AddressSource.BOUND
            else -> source.rpcHost to AddressSource.WEB_HOST
        }
        // A loopback peer is only meaningful for the loopback development rig.
        val loopbackServer = source.rpcHost in setOf("localhost", "127.0.0.1", "::1")
        val resolved = try { resolve(host) } catch (_: Exception) { emptyList() }
        val address = resolved
            .filterNot { it.isAnyLocalAddress || it.isMulticastAddress || (it.isLoopbackAddress && !loopbackServer) }
            .let { all -> all.firstOrNull { it is Inet4Address } ?: all.firstOrNull { it is Inet6Address } }
            ?: return PeerAddress.Refused("Chunks could not find a usable network address for the host ($host). " +
                "If you know its address, enter it below.", addressProblem = true)
        return PeerAddress.At(address, origin)
    }
}
