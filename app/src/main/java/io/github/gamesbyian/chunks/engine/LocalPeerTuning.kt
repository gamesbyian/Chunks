package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack.bool_types
import org.libtorrent4j.swig.settings_pack.int_types
import io.github.gamesbyian.chunks.l10n.tr

/** settings_pack::seed_choking_algorithm_t, with explicit persistent values. */
enum class LocalSeedRotation(val code: Int) {
    ROUND_ROBIN(0), FASTEST_UPLOAD(1), ANTI_LEECH(2);

    companion object {
        fun from(code: Int) = entries.single { it.code == code }
    }
}

/** Independent of allowed transports, route requirements and the connection count preset. */
data class LocalPeerTuning(
    val attempts: Int = 30,
    val connectSeconds: Int = 15,
    val idleSeconds: Int = 120,
    val balance: Boolean = true,
    val partialFirst: Boolean = false,
    val rateBased: Boolean = false,
    val rotation: LocalSeedRotation = LocalSeedRotation.ROUND_ROBIN,
    val strictEndGame: Boolean = true,
    val groupPieces: Boolean = false,
    val queueSeconds: Int = 3,
    val wholeSeconds: Int = 20,
    val knownPeers: Int = 3000,
    val pausedPeers: Int = 1000,
    val incomingRequests: Int = 2000,
    val outgoingRequests: Int = 500,
    val pieceSeconds: Int = 20,
    val requestSeconds: Int = 60,
    val handshakeSeconds: Int = 10,
    val inactiveSeconds: Int = 600,
    val unchokeSeconds: Int = 15,
    val optimisticSeconds: Int = 30,
    val minimumKiB: Int = 10,
    val maximumKiB: Int = 500,
    val bufferFactor: Int = 50,
    val reconnectSeconds: Int = 60,
    val failureLimit: Int = 3,
    val portFirst: Int = 0,
    val portLast: Int = 0,
    val dscp: Int = 1,
    val dhtBytes: Int = 8000,
    val countOverhead: Boolean = true,
    // Applied through the native peer class filter, outside settings_pack.
    val limitLan: Boolean = false
) {
    init {
        require(validPorts(portFirst, portLast) && dscp in dscpRange && dhtBytes in dhtRange)
        require(reconnectSeconds in 1..reconnectRange.last && failureLimit in failureRange)
        require(minimumKiB in minimumKiBRange)
        require(maximumKiB in maximumKiBRange)
        require(bufferFactor in bufferFactorRange)
        require(minimumKiB <= maximumKiB)
        require(handshakeSeconds in handshakeSecondsRange)
        require(inactiveSeconds in inactiveSecondsRange)
        require(unchokeSeconds in unchokeSecondsRange)
        require(optimisticSeconds in optimisticSecondsRange)
        require(incomingRequests in incomingRequestsRange)
        require(outgoingRequests in outgoingRequestsRange)
        require(pieceSeconds in pieceSecondsRange)
        require(requestSeconds in requestSecondsRange)
        require(knownPeers in knownRange && pausedPeers in pausedRange && pausedPeers <= knownPeers)
        require(queueSeconds in queueRange && wholeSeconds in wholeRange)
        require(attempts in 1..100 && connectSeconds in 5..60 && idleSeconds in 60..600)
    }

    fun applyTo(pack: SettingsPack) {
        // session_impl::next_port() uses an inclusive end at start + num.
        pack.setInteger(int_types.outgoing_port.swigValue(), portFirst)
        pack.setInteger(int_types.num_outgoing_ports.swigValue(), portLast - portFirst)
        pack.setInteger(int_types.peer_dscp.swigValue(), dscp)
        pack.setInteger(int_types.dht_upload_rate_limit.swigValue(), dhtBytes)
        pack.setBoolean(bool_types.rate_limit_ip_overhead.swigValue(), countOverhead)
        pack.setInteger(int_types.min_reconnect_time.swigValue(), reconnectSeconds)
        pack.setInteger(int_types.max_failcount.swigValue(), failureLimit)
        pack.setInteger(int_types.handshake_timeout.swigValue(), handshakeSeconds)
        pack.setInteger(int_types.inactivity_timeout.swigValue(), inactiveSeconds)
        pack.setInteger(int_types.unchoke_interval.swigValue(), unchokeSeconds)
        pack.setInteger(int_types.optimistic_unchoke_interval.swigValue(), optimisticSeconds)
        pack.setInteger(int_types.send_buffer_low_watermark.swigValue(), minimumKiB * 1024)
        pack.setInteger(int_types.send_buffer_watermark.swigValue(), maximumKiB * 1024)
        pack.setInteger(int_types.send_buffer_watermark_factor.swigValue(), bufferFactor)
        pack.setInteger(int_types.max_allowed_in_request_queue.swigValue(), incomingRequests)
        pack.setInteger(int_types.max_out_request_queue.swigValue(), outgoingRequests)
        pack.setInteger(int_types.piece_timeout.swigValue(), pieceSeconds)
        pack.setInteger(int_types.request_timeout.swigValue(), requestSeconds)
        pack.setBoolean(bool_types.strict_end_game_mode.swigValue(), strictEndGame)
        pack.setBoolean(bool_types.piece_extent_affinity.swigValue(), groupPieces)
        pack.setInteger(int_types.max_peerlist_size.swigValue(), knownPeers)
        pack.setInteger(int_types.max_paused_peerlist_size.swigValue(), pausedPeers)
        pack.setInteger(int_types.request_queue_time.swigValue(), queueSeconds)
        pack.setInteger(int_types.whole_pieces_threshold.swigValue(), wholeSeconds)
        pack.setInteger(int_types.choking_algorithm.swigValue(), if (rateBased) RATE else FIXED)
        pack.setInteger(int_types.seed_choking_algorithm.swigValue(), rotation.code)
        pack.setInteger(int_types.connection_speed.swigValue(), attempts)
        pack.setInteger(int_types.peer_connect_timeout.swigValue(), connectSeconds)
        pack.setInteger(int_types.peer_timeout.swigValue(), idleSeconds)
        pack.setInteger(int_types.mixed_mode_algorithm.swigValue(), if (balance) PROPORTIONAL else PREFER_TCP)
        pack.setBoolean(bool_types.prioritize_partial_pieces.swigValue(), partialFirst)
    }

    companion object {
        val portRange = 0..65535
        fun validPorts(first: Int, last: Int) = first == 0 && last == 0 ||
            first in 1024..65520 && last in first + 15..65535
        val dscpRange = 0..63
        val dhtRange = 1024..1048576
        // Loopback fixtures can override the delay to one second. Keep normal edits conservative.
        val reconnectRange = 10..600
        val failureRange = 1..10
        val handshakeSecondsRange = 5..60
        val inactiveSecondsRange = 60..1800
        val unchokeSecondsRange = 10..120
        val optimisticSecondsRange = 10..180
        val minimumKiBRange = 4..256
        val maximumKiBRange = 16..2048
        val bufferFactorRange = 1..100
        private fun Int.exactKiB(): Int {
            require(this % 1024 == 0)
            return this / 1024
        }
        val incomingRequestsRange = 64..4000
        val outgoingRequestsRange = 16..1000
        val pieceSecondsRange = 5..120
        val requestSecondsRange = 10..180
        val queueRange = 1..10
        val knownRange = 500..10000
        val pausedRange = 50..3000
        val wholeRange = 0..60
        private const val FIXED = 0
        private const val RATE = 2

        fun rateBased(pack: SettingsPack) = when (pack.getInteger(int_types.choking_algorithm.swigValue())) {
            FIXED -> false
            RATE -> true
            else -> error(tr("engine.local_peer_tuning.unknown_upload_slot_policy", "Unknown upload slot policy"))
        }

        // settings_pack::bandwidth_mixed_algo_t
        private const val PREFER_TCP = 0
        private const val PROPORTIONAL = 1

        fun read(pack: SettingsPack): LocalPeerTuning {
            val portFirst = pack.getInteger(int_types.outgoing_port.swigValue())
            return LocalPeerTuning(
                attempts = pack.getInteger(int_types.connection_speed.swigValue()),
                connectSeconds = pack.getInteger(int_types.peer_connect_timeout.swigValue()),
                idleSeconds = pack.getInteger(int_types.peer_timeout.swigValue()),
                balance = when (pack.getInteger(int_types.mixed_mode_algorithm.swigValue())) {
                    PREFER_TCP -> false
                    PROPORTIONAL -> true
                    else -> error(tr("engine.local_peer_tuning.unknown_tcp_balancing_policy", "Unknown TCP balancing policy"))
                },
                partialFirst = pack.getBoolean(bool_types.prioritize_partial_pieces.swigValue()),
                rateBased = rateBased(pack),
                rotation = LocalSeedRotation.from(pack.getInteger(int_types.seed_choking_algorithm.swigValue())),
                strictEndGame = pack.getBoolean(bool_types.strict_end_game_mode.swigValue()),
                groupPieces = pack.getBoolean(bool_types.piece_extent_affinity.swigValue()),
                queueSeconds = pack.getInteger(int_types.request_queue_time.swigValue()),
                wholeSeconds = pack.getInteger(int_types.whole_pieces_threshold.swigValue()),
                knownPeers = pack.getInteger(int_types.max_peerlist_size.swigValue()),
                pausedPeers = pack.getInteger(int_types.max_paused_peerlist_size.swigValue()),
                incomingRequests = pack.getInteger(int_types.max_allowed_in_request_queue.swigValue()),
                outgoingRequests = pack.getInteger(int_types.max_out_request_queue.swigValue()),
                pieceSeconds = pack.getInteger(int_types.piece_timeout.swigValue()),
                requestSeconds = pack.getInteger(int_types.request_timeout.swigValue()),
                handshakeSeconds = pack.getInteger(int_types.handshake_timeout.swigValue()),
                inactiveSeconds = pack.getInteger(int_types.inactivity_timeout.swigValue()),
                unchokeSeconds = pack.getInteger(int_types.unchoke_interval.swigValue()),
                optimisticSeconds = pack.getInteger(int_types.optimistic_unchoke_interval.swigValue()),
                minimumKiB = pack.getInteger(int_types.send_buffer_low_watermark.swigValue()).exactKiB(),
                maximumKiB = pack.getInteger(int_types.send_buffer_watermark.swigValue()).exactKiB(),
                bufferFactor = pack.getInteger(int_types.send_buffer_watermark_factor.swigValue()),
                reconnectSeconds = pack.getInteger(int_types.min_reconnect_time.swigValue()),
                failureLimit = pack.getInteger(int_types.max_failcount.swigValue()),
                portFirst = portFirst,
                portLast = Math.addExact(portFirst, pack.getInteger(int_types.num_outgoing_ports.swigValue())),
                dscp = pack.getInteger(int_types.peer_dscp.swigValue()),
                dhtBytes = pack.getInteger(int_types.dht_upload_rate_limit.swigValue()),
                countOverhead = pack.getBoolean(bool_types.rate_limit_ip_overhead.swigValue())
            )
        }
    }
}
