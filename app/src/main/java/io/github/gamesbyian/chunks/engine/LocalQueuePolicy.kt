package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack.bool_types
import org.libtorrent4j.swig.settings_pack.int_types

/** Native auto-management and file checking. Manual starts and the overall slot limit remain independent. */
data class LocalQueuePolicy(
    val preferSeeds: Boolean = false,
    val downloadBytes: Int = 2048,
    val uploadBytes: Int = 2048,
    val delaySeconds: Int = 60,
    val intervalSeconds: Int = 30,
    val checkingBlocks: Int = 256
) {
    init {
        require(checkingBlocks in blocks)
        require(downloadBytes in rates && uploadBytes in rates && delaySeconds in delays && intervalSeconds in intervals)
    }

    fun applyTo(pack: SettingsPack) {
        pack.setInteger(int_types.checking_mem_usage.swigValue(), checkingBlocks)
        pack.setBoolean(bool_types.auto_manage_prefer_seeds.swigValue(), preferSeeds)
        pack.setInteger(int_types.inactive_down_rate.swigValue(), downloadBytes)
        pack.setInteger(int_types.inactive_up_rate.swigValue(), uploadBytes)
        pack.setInteger(int_types.auto_manage_startup.swigValue(), delaySeconds)
        pack.setInteger(int_types.auto_manage_interval.swigValue(), intervalSeconds)
    }

    companion object {
        val blocks = 64..1024
        val rates = 0..1_048_576
        val delays = 5..600
        val intervals = 2..300

        fun read(pack: SettingsPack) = LocalQueuePolicy(
            pack.getBoolean(bool_types.auto_manage_prefer_seeds.swigValue()),
            pack.getInteger(int_types.inactive_down_rate.swigValue()),
            pack.getInteger(int_types.inactive_up_rate.swigValue()),
            pack.getInteger(int_types.auto_manage_startup.swigValue()),
            pack.getInteger(int_types.auto_manage_interval.swigValue()),
            pack.getInteger(int_types.checking_mem_usage.swigValue())
        )
    }
}
