package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack.bool_types

/** Session-wide peer permissions. These do not close listeners or govern tracker and mirror requests. */
data class LocalPeerTransports(
    val acceptTcp: Boolean = true,
    val acceptUtp: Boolean = true,
    val dialTcp: Boolean = true,
    val dialUtp: Boolean = true
) {
    internal val bits get() = (if (acceptTcp) 1 else 0) + (if (acceptUtp) 2 else 0) +
        (if (dialTcp) 4 else 0) + (if (dialUtp) 8 else 0)
    internal fun constrained(proxy: Boolean) =
        if (proxy) LocalPeerTransports(false, false, dialTcp, false) else this

    fun applyTo(pack: SettingsPack) {
        pack.setBoolean(bool_types.enable_incoming_tcp.swigValue(), acceptTcp)
        pack.setBoolean(bool_types.enable_incoming_utp.swigValue(), acceptUtp)
        pack.setBoolean(bool_types.enable_outgoing_tcp.swigValue(), dialTcp)
        pack.setBoolean(bool_types.enable_outgoing_utp.swigValue(), dialUtp)
    }

    companion object {
        internal fun saved(value: Int): LocalPeerTransports {
            require(value in 4..15)
            return LocalPeerTransports(value and 1 != 0, value and 2 != 0, value and 4 != 0, value and 8 != 0)
        }

        @JvmStatic fun read(pack: SettingsPack) = LocalPeerTransports(
            pack.getBoolean(bool_types.enable_incoming_tcp.swigValue()),
            pack.getBoolean(bool_types.enable_incoming_utp.swigValue()),
            pack.getBoolean(bool_types.enable_outgoing_tcp.swigValue()),
            pack.getBoolean(bool_types.enable_outgoing_utp.swigValue()))
    }
}

internal data class LocalTransportStatus(
    val startup: LocalPeerTransports,
    val proxied: Boolean,
    val effective: LocalPeerTransports
) {
    val verified get() = effective == startup.constrained(proxied)
}

enum class LocalPeerSocket(val label: String) {
    TCP("TCP"), UTP("uTP"), MIRROR("Web seed"), I2P("I2P"), PENDING("Connecting"), UNKNOWN("Transport unknown");

    companion object {
        // PeerInfo.ip() renders even a uTP endpoint via TcpEndpoint.
        @JvmStatic fun observe(peer: org.libtorrent4j.PeerInfo): LocalPeerSocket {
            val flags = peer.flags()
            if (flags and org.libtorrent4j.swig.peer_info.connecting.to_int() != 0 ||
                flags and org.libtorrent4j.swig.peer_info.handshake.to_int() != 0) return PENDING
            return when (peer.connectionType()) {
                org.libtorrent4j.PeerInfo.ConnectionType.WEB_SEED,
                org.libtorrent4j.PeerInfo.ConnectionType.HTTP_SEED -> MIRROR
                org.libtorrent4j.PeerInfo.ConnectionType.STANDARD_BITTORRENT -> when {
                    flags and org.libtorrent4j.swig.peer_info.i2p_socket.to_int() != 0 -> I2P
                    flags and org.libtorrent4j.swig.peer_info.utp_socket.to_int() != 0 -> UTP
                    else -> TCP
                }
                else -> UNKNOWN
            }
        }
    }
}

/** Native peer flags only. A completed protocol handshake does not authenticate the peer. */
enum class LocalPeerProtection(val label: String) {
    UNKNOWN("Peer encryption unknown"),
    UNREPORTED("No peer encryption reported"),
    HEADER("MSE handshake · plaintext payload"),
    STREAM("MSE · RC4 payload"),
    TLS("TLS socket reported");

    companion object {
        @JvmStatic fun observe(peer: org.libtorrent4j.PeerInfo): LocalPeerProtection {
            val socket = LocalPeerSocket.observe(peer)
            if (socket != LocalPeerSocket.TCP && socket != LocalPeerSocket.UTP) return UNKNOWN
            val flags = peer.flags()
            val tls = flags and org.libtorrent4j.swig.peer_info.ssl_socket.to_int() != 0
            val stream = flags and org.libtorrent4j.swig.peer_info.rc4_encrypted.to_int() != 0
            val header = flags and org.libtorrent4j.swig.peer_info.plaintext_encrypted.to_int() != 0
            return when {
                tls -> TLS
                stream && header -> UNKNOWN
                stream -> STREAM
                header -> HEADER
                else -> UNREPORTED
            }
        }
    }
}
