package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.LocalReachability
import org.libtorrent4j.PeerInfo
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.peer_info
import org.libtorrent4j.swig.settings_pack.bool_types
import org.libtorrent4j.swig.settings_pack.enc_level
import org.libtorrent4j.swig.settings_pack.enc_policy
import org.libtorrent4j.swig.settings_pack.int_types
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

enum class LocalHandshake(private val labelMessage: Message) {
    ALLOW(message("engine.local_peer_transports.allow_plaintext_or_mse", "Allow plaintext or MSE")),
    PREFER(message("engine.local_peer_transports.prefer_rc4_when_negotiating_mse", "Prefer RC4 when negotiating MSE")),
    REQUIRE(message("engine.local_peer_transports.require_mse_with_rc4_payloads", "Require MSE with RC4 payloads"));
    val label: String get() = labelMessage.text

    fun applyTo(pack: SettingsPack) {
        val policy = if (this == REQUIRE) enc_policy.pe_forced else enc_policy.pe_enabled
        val level = if (this == REQUIRE) enc_level.pe_rc4 else enc_level.pe_both
        pack.setInteger(int_types.in_enc_policy.swigValue(), policy.swigValue())
        pack.setInteger(int_types.out_enc_policy.swigValue(), policy.swigValue())
        pack.setInteger(int_types.allowed_enc_level.swigValue(), level.swigValue())
        pack.setBoolean(bool_types.prefer_rc4.swigValue(), this != ALLOW)
    }

    companion object {
        fun read(pack: SettingsPack): LocalHandshake {
            val incoming = pack.getInteger(int_types.in_enc_policy.swigValue())
            val outgoing = pack.getInteger(int_types.out_enc_policy.swigValue())
            val level = pack.getInteger(int_types.allowed_enc_level.swigValue())
            val prefer = pack.getBoolean(bool_types.prefer_rc4.swigValue())
            require(incoming == outgoing)
            if (incoming == enc_policy.pe_forced.swigValue() && level == enc_level.pe_rc4.swigValue() && prefer)
                return REQUIRE
            require(incoming == enc_policy.pe_enabled.swigValue() && level == enc_level.pe_both.swigValue())
            return if (prefer) PREFER else ALLOW
        }
    }
}

/** Session-wide peer permissions. These do not close listeners or govern tracker and mirror requests. */
data class LocalPeerTransports @JvmOverloads constructor(
    val acceptTcp: Boolean = true,
    val acceptUtp: Boolean = true,
    val dialTcp: Boolean = true,
    val dialUtp: Boolean = true,
    val handshake: LocalHandshake = LocalHandshake.ALLOW
) {
    internal val bits get() = (if (acceptTcp) 1 else 0) + (if (acceptUtp) 2 else 0) +
        (if (dialTcp) 4 else 0) + (if (dialUtp) 8 else 0)
    internal fun constrained(proxy: Boolean) =
        if (proxy) copy(acceptTcp = false, acceptUtp = false, dialUtp = false) else this

    fun applyTo(pack: SettingsPack) {
        handshake.applyTo(pack)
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
            pack.getBoolean(bool_types.enable_outgoing_utp.swigValue()), LocalHandshake.read(pack))
    }
}

internal data class LocalTransportStatus(
    val startup: LocalPeerTransports,
    val proxied: Boolean,
    val effective: LocalPeerTransports
) {
    val verified get() = effective == startup.constrained(proxied)
}

enum class LocalPeerSocket(private val labelMessage: Message) {
    TCP(Message { "TCP" }), UTP(Message { "uTP" }), MIRROR(message("engine.local_peer_transports.web_seed", "Web seed")), I2P(Message { "I2P" }), PENDING(message("engine.local_peer_transports.connecting", "Connecting")), UNKNOWN(message("engine.local_peer_transports.transport_unknown",
        "Transport unknown"));
    val label: String get() = labelMessage.text

    companion object {
        // PeerInfo.ip() renders even a uTP endpoint via TcpEndpoint.
        @JvmStatic fun observe(peer: PeerInfo): LocalPeerSocket = observe(peer, peer.flags())

        internal fun observe(peer: PeerInfo, flags: Int): LocalPeerSocket {
            if (flags and peer_info.connecting.to_int() != 0 ||
                flags and peer_info.handshake.to_int() != 0) return PENDING
            return when (peer.connectionType()) {
                PeerInfo.ConnectionType.WEB_SEED,
                PeerInfo.ConnectionType.HTTP_SEED -> MIRROR
                PeerInfo.ConnectionType.STANDARD_BITTORRENT -> when {
                    flags and peer_info.i2p_socket.to_int() != 0 -> I2P
                    flags and peer_info.utp_socket.to_int() != 0 -> UTP
                    else -> TCP
                }
                else -> UNKNOWN
            }
        }
    }
}

/** Native peer flags only. A completed protocol handshake does not authenticate the peer. */
enum class LocalPeerProtection(private val labelMessage: Message) {
    UNKNOWN(message("engine.local_peer_transports.peer_encryption_unknown", "Peer encryption unknown")),
    UNREPORTED(message("engine.local_peer_transports.no_peer_encryption_reported", "No peer encryption reported")),
    HEADER(message("engine.local_peer_transports.mse_handshake_plaintext_payload", "MSE handshake · plaintext payload")),
    STREAM(message("engine.local_peer_transports.mse_rc4_payload", "MSE · RC4 payload")),
    TLS(message("engine.local_peer_transports.tls_socket_reported", "TLS socket reported"));
    val label: String get() = labelMessage.text

    companion object {
        @JvmStatic fun observe(peer: PeerInfo): LocalPeerProtection {
            val flags = peer.flags()
            return observe(LocalPeerSocket.observe(peer, flags), flags)
        }

        internal fun observe(socket: LocalPeerSocket, flags: Int): LocalPeerProtection {
            if (socket != LocalPeerSocket.TCP && socket != LocalPeerSocket.UTP) return UNKNOWN
            val tls = flags and peer_info.ssl_socket.to_int() != 0
            val stream = flags and peer_info.rc4_encrypted.to_int() != 0
            val header = flags and peer_info.plaintext_encrypted.to_int() != 0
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

/** Count connected native peers once, retaining only transport totals and incoming address classes. */
internal class LocalReachabilityPeers(peers: List<PeerInfo>) {
    private class Totals {
        var incoming = 0
        var outgoing = 0
        var down = 0L
        var up = 0L
    }

    private val bySocket = arrayOfNulls<Totals>(LocalPeerSocket.entries.size)
    private val byOrigin = IntArray(LocalReachability.AddressKind.entries.size)

    var connected = 0
        private set

    init {
        val outgoingFlag = peer_info.outgoing_connection.to_int()
        for (peer in peers) {
            val flags = peer.flags()
            val socket = LocalPeerSocket.observe(peer, flags)
            if (socket != LocalPeerSocket.TCP && socket != LocalPeerSocket.UTP && socket != LocalPeerSocket.I2P)
                continue
            val totals = bySocket[socket.ordinal] ?: Totals().also { bySocket[socket.ordinal] = it }
            connected++
            if (flags and outgoingFlag == 0) {
                val origin = if (socket == LocalPeerSocket.I2P) LocalReachability.AddressKind.UNKNOWN
                    else LocalReachability.addressKind(peer.ip().orEmpty())
                byOrigin[origin.ordinal]++
                totals.incoming++
            } else {
                totals.outgoing++
            }
            totals.down += peer.downSpeed()
            totals.up += peer.upSpeed()
        }
    }

    fun incomingFrom(kind: LocalReachability.AddressKind): Int = byOrigin[kind.ordinal]

    fun traffic(): List<LocalReachability.Traffic> = LocalPeerSocket.entries.mapNotNull { socket ->
        bySocket[socket.ordinal]?.let { LocalReachability.Traffic(socket.label, it.incoming, it.outgoing, it.down, it.up) }
    }
}
