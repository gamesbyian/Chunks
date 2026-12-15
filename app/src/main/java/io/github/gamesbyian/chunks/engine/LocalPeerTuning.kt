package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack.bool_types
import org.libtorrent4j.swig.settings_pack.int_types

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
    val rotation: LocalSeedRotation = LocalSeedRotation.ROUND_ROBIN
) {
    init {
        require(attempts in 1..100 && connectSeconds in 5..60 && idleSeconds in 60..600)
    }

    fun applyTo(pack: SettingsPack) {
        pack.setInteger(int_types.choking_algorithm.swigValue(), if (rateBased) RATE else FIXED)
        pack.setInteger(int_types.seed_choking_algorithm.swigValue(), rotation.code)
        pack.setInteger(int_types.connection_speed.swigValue(), attempts)
        pack.setInteger(int_types.peer_connect_timeout.swigValue(), connectSeconds)
        pack.setInteger(int_types.peer_timeout.swigValue(), idleSeconds)
        pack.setInteger(int_types.mixed_mode_algorithm.swigValue(), if (balance) PROPORTIONAL else PREFER_TCP)
        pack.setBoolean(bool_types.prioritize_partial_pieces.swigValue(), partialFirst)
    }

    companion object {
        private const val FIXED = 0
        private const val RATE = 2

        fun rateBased(pack: SettingsPack) = when (pack.getInteger(int_types.choking_algorithm.swigValue())) {
            FIXED -> false
            RATE -> true
            else -> error("Unknown upload slot policy")
        }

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
            pack.getBoolean(bool_types.prioritize_partial_pieces.swigValue()),
            rateBased(pack),
            LocalSeedRotation.from(pack.getInteger(int_types.seed_choking_algorithm.swigValue()))
        )
    }
}
