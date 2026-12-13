package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack

/** Native scheduling limit per torrent. Zero would mean unlimited, never off. */
internal object LocalWebSeedLimit {
    const val DEFAULT = 3
    val range = 1..20
    private val key get() = settings_pack.int_types.max_web_seed_connections.swigValue()

    fun applyTo(pack: SettingsPack, limit: Int) {
        require(limit in range)
        pack.setInteger(key, limit)
    }

    fun read(pack: SettingsPack): Int = pack.getInteger(key)
}
