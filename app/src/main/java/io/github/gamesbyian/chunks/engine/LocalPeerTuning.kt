package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack.bool_types
import org.libtorrent4j.swig.settings_pack.int_types

/** Independent of allowed transports, route requirements and the connection count preset. */
data class LocalPeerTuning(
    val attempts: Int = 30,
    val connectSeconds: Int = 15,
    val idleSeconds: Int = 120,
    val balance: Boolean = true,
    val partialFirst: Boolean = false
) {
    init {
        require(attempts in 1..100 && connectSeconds in 5..60 && idleSeconds in 60..600)
    }

    fun applyTo(pack: SettingsPack) {
        pack.setInteger(int_types.connection_speed.swigValue(), attempts)
        pack.setInteger(int_types.peer_connect_timeout.swigValue(), connectSeconds)
        pack.setInteger(int_types.peer_timeout.swigValue(), idleSeconds)
        pack.setInteger(int_types.mixed_mode_algorithm.swigValue(), if (balance) PROPORTIONAL else PREFER_TCP)
        pack.setBoolean(bool_types.prioritize_partial_pieces.swigValue(), partialFirst)
    }

    companion object {
        // settings_pack::bandwidth_mixed_algo_t
        private const val PREFER_TCP = 0
        private const val PROPORTIONAL = 1

        fun read(pack: SettingsPack) = LocalPeerTuning(
            pack.getInteger(int_types.connection_speed.swigValue()),
            pack.getInteger(int_types.peer_connect_timeout.swigValue()),
            pack.getInteger(int_types.peer_timeout.swigValue()),
            when (pack.getInteger(int_types.mixed_mode_algorithm.swigValue())) {
                PREFER_TCP -> false
                PROPORTIONAL -> true
                else -> error("Unknown TCP balancing policy")
            },
            pack.getBoolean(bool_types.prioritize_partial_pieces.swigValue())
        )
    }
}
